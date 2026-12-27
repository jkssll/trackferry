// 在 web 下构建后运行 node --test tests/largeFolders.browser.mjs。只使用虚构数据。
import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
let browser;
before(async () => { browser = await launchBrowser(); });
after(() => browser.close());

async function open(t, path, count, folders = 0) {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  page.setDefaultTimeout(6000);
  const tracks = Array.from({ length: count }, (_, i) => ({
    id: i + 1, title: '虚构歌曲' + (i + 1), artist: '虚构歌手', album: '虚构专辑', format: 'flac', duration_ms: 180000,
  }));
  const root = { id: 'r', name: '虚构目录', direct_tracks: count, total_tracks: count + folders, child_count: folders };
  const children = Array.from({ length: folders }, (_, i) => ({
    id: 'c' + i, parent_id: 'r', name: '示例' + i, direct_tracks: 1, total_tracks: 1, child_count: 0,
  }));
  await page.route('**/*', route => {
    const { origin, pathname, searchParams } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false }, can: { settings: false }, build: { version: 'test', commit: 'test' } });
      case '/api/library/folders/tree': return send({ enabled: true, available: true, root_id: 'r', nodes: [root, ...children] });
      case '/api/library/folders/r': return send({ folder: root, breadcrumbs: [root], children, tracks: searchParams.get('sort') === 'added' ? tracks.slice().reverse() : tracks, list_id: 'libfolder:r', listening: {} });
      case '/api/library/artist': return send({ tracks });
      case '/api/library/albums/p': return send({ album: { id: 'p', name: '虚构专辑', artist: '虚构歌手', tracks: count }, tracks });
      case '/api/library/favorites': return send({ tracks, total: count });
      case '/api/library/playlists': return send({ playlists: tracks.map(s => ({ name: '歌单' + Math.max(2, s.id), guid: 'local:' + s.id, trackCount: 1, local: true })) });
      case '/api/library/playlists/local:p': return send({ guid: 'local:p', name: '虚构歌单', local: true, total: count, tracks: [],
        entries: tracks.map(track => ({ ...track, ref: 'lib:' + track.id, state: 'library', track })) });
      default: return route.abort();
    }
  });
  await page.goto('http://localhost/#/library/' + path);
  return page;
}

// 整份数据已在手里。拉滚动条到最后，应能直接看到末项，且没有留下前面几千行。
async function bottom(page, selector, title) {
  const rows = page.locator(selector);
  await rows.first().waitFor();
  await rows.first().evaluate(row => {
    const scroll = row.closest('.sheet-body') ?? document.scrollingElement;
    scroll.scrollTop = scroll.scrollHeight;
  });
  await page.waitForFunction(([s, name]) => [...document.querySelectorAll(s)].some(el => el.textContent.includes(name) && el.getBoundingClientRect().top < innerHeight), [selector, title]);
  assert.ok(await rows.count() < 150, selector);
}

test('五万首的首尾能一起选，过滤后仍按原目录播放', async t => {
  const page = await open(t, 'folders', 50000);
  await page.locator('.batch-toggle').click();
  await page.locator('.tracks li').first().click();
  await bottom(page, '.tracks li', '虚构歌曲50000');
  const last = page.locator('.tracks li').last();
  assert.equal(await last.locator('.track-no').innerText(), '50000');
  await last.click();
  assert.match(await page.locator('.batch-bar strong').innerText(), /2/);
  await page.keyboard.press('Escape');
  await page.locator('.filter input').fill('歌曲49999');
  const sent = page.waitForRequest(r => r.url().endsWith('/play-sessions') && r.method() === 'POST');
  await page.getByRole('button', { name: /^播放虚构歌曲49999，/ }).click();
  const body = (await sent).postDataJSON();
  assert.equal(body.track_id, 49999);
  assert.deepEqual(body.source, { type: 'folder', id: 'r', sort: 'source', recursive: false });
});

test('五千个子目录，换列数和列表模式后能到末尾', async t => {
  const page = await open(t, 'folders', 0, 5000);
  await bottom(page, '.folder-card', '示例4999');
  await page.setViewportSize({ width: 390, height: 720 });
  await page.getByRole('button', { name: '紧凑列表视图' }).click();
  await bottom(page, '.folder-card', '示例4999');
});

for (const [path, selector, title] of [
  ['album/p', '.tracks li'], ['artist/p', '.tracks li'], ['favorites', '.tracks li'],
  ['playlist/local:p', '.entries li'],
]) test(path + ' 长列表可以直接拖到底', async t => {
  await bottom(await open(t, path, 1000), selector, title ?? '虚构歌曲1000');
});

test('长目录中段滚动连续，返回保留位置，按收录时间重排后末首可见', async t => {
  const page = await open(t, 'folders', 5000);
  await page.locator('.tracks li').first().waitFor();
  const meta = await page.locator('.folder-hero-meta').innerText();
  assert.match(meta, /5,000/);
  assert.match(meta, /250 小时/);
  const anchor = await page.evaluate(async () => {
    const list = document.querySelector('.tracks');
    scrollTo(0, list.offsetHeight / 2);
    let previous = 0;
    for (let i = 0; i < 20; i++) {
      await new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r)));
      const numbers = [...list.querySelectorAll('.track-no')].map(el => Number(el.textContent));
      if (numbers.some((n, j) => n !== numbers[0] + j) || previous && numbers[0] > previous + 1) throw Error('滚动中漏行');
      previous = numbers.at(-1);
      if (i < 19) scrollBy(0, innerHeight / 2);
    }
    const row = document.elementFromPoint(innerWidth / 2, innerHeight / 2)?.closest('li');
    return { top: scrollY, number: Number(row?.querySelector('.track-no')?.textContent) };
  });
  assert.ok(anchor.number > 2500 && anchor.number < 3000, JSON.stringify(anchor));
  await page.locator('.tracks li').filter({ hasText: '虚构歌曲' + anchor.number }).locator('a').first().click();
  await page.locator('.artist-head').waitFor();
  await page.goBack();
  await page.waitForFunction(({ top, number }) => Math.abs(scrollY - top) < 2 &&
    [...document.querySelectorAll('.track-no')].some(el => Number(el.textContent) === number), anchor);
  await page.getByRole('combobox', { name: '曲目排序' }).click();
  await page.getByRole('option', { name: '最近收录' }).click();
  await page.getByText('虚构歌曲5000', { exact: true }).first().waitFor();
  await bottom(page, '.tracks li', '虚构歌曲1');
  assert.equal(await page.locator('.track-name b').last().innerText(), '虚构歌曲1');
});

test('1：超过 100 首的列表点红心、放到队尾、移出歌单后滚出再滚回不丢状态与提示', async t => {
  const page = await open(t, 'folders', 200);
  await page.route('**/api/library/tracks/1/favorite', route =>
    route.fulfill({ json: { favorite: true } }),
  );
  const firstHeart = page.locator('.tracks li').first().locator('button.heart');
  await firstHeart.waitFor();
  assert.equal(await firstHeart.getAttribute('aria-pressed'), 'false');
  await firstHeart.click();
  await page.waitForFunction(() =>
    document.querySelector('.tracks li button.heart')?.getAttribute('aria-pressed') === 'true',
  );
  await bottom(page, '.tracks li', '虚构歌曲200');
  await page.evaluate(() => scrollTo(0, 0));
  await page.waitForFunction(() =>
    document.querySelector('.tracks li .track-no')?.textContent === '1',
  );
  assert.equal(
    await page.locator('.tracks li').first().locator('button.heart').getAttribute('aria-pressed'),
    'true',
  );

  // 文件夹内先起播一首，再点第 1 首「更多 → 放到队尾」并滚到底卸载该行，提示不能丢失
  await page.locator('.tracks li').nth(1).locator('.track-more').click();
  await page.locator('dialog.sheet[open]').getByRole('button', { name: '放到队尾' }).click();
  await page.locator('.tracks li').first().locator('.track-more').click();
  await page.locator('dialog.sheet[open]').getByRole('button', { name: '放到队尾' }).click();
  await page.locator('.play-state.ok').waitFor();
  await bottom(page, '.tracks li', '虚构歌曲200');
  assert.match(await page.locator('.play-state.ok').innerText(), /已排到.*队尾/);

  // 歌单内点击「从这个歌单移除」后立刻滚到底卸载该行，移除中与结果提示不能消失
  let finishRemove;
  const plPage = await open(t, 'playlist/local:p', 200);
  await plPage.route('**/api/lists/local%3Ap/items', route =>
    new Promise(resolve => { finishRemove = () => resolve(route.fulfill({ json: { changed: true } })); }),
  );
  await plPage.locator('.entries li').first().locator('.track-more').click();
  await plPage.locator('dialog.sheet[open]').getByRole('button', { name: /从这个歌单移除/ }).click();
  await plPage.locator('.play-state.busy').waitFor();
  await bottom(plPage, '.entries li', '虚构歌曲200');
  assert.equal(await plPage.locator('.play-state.busy').count(), 1);
  finishRemove();
  await plPage.locator('.play-state.ok').waitFor();
  assert.match(await plPage.locator('.play-state.ok').innerText(), /已从「虚构歌单」里移除《虚构歌曲1》/);
});

test('2：行高不一致（窄屏子目录折行、大字号专辑页有无合作歌手）滚动不突跳，歌单网格按分批追加', async t => {
  // 2a：窄屏子目录卡片部分副标题折成两行，滚动时总高不能突跳，也不能截断副标题
  const folderPage = await browser.newPage({ viewport: { width: 320, height: 760 }, serviceWorkers: 'block', reducedMotion: 'reduce' });
  const fErrors = [];
  folderPage.on('pageerror', e => fErrors.push(e.message));
  t.after(async () => { await folderPage.close(); assert.deepEqual(fErrors, []); });
  folderPage.setDefaultTimeout(6000);
  const root = { id: 'r', name: '虚构目录', direct_tracks: 0, total_tracks: 500, child_count: 160 };
  const children = Array.from({ length: 160 }, (_, i) => ({
    id: 'c' + i, parent_id: 'r', name: '子目录' + i,
    direct_tracks: 1, total_tracks: i < 60 ? 5 : 123456,
    child_count: i < 60 ? 0 : 12345,
    random_excluded: i >= 60,
  }));
  await folderPage.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false }, can: { settings: false }, build: { version: 'test', commit: 'test' } });
      case '/api/library/folders/tree': return send({ enabled: true, available: true, root_id: 'r', nodes: [root, ...children] });
      case '/api/library/folders/r': return send({ folder: root, breadcrumbs: [root], children, tracks: [], list_id: 'libfolder:r', listening: {} });
      default: return route.abort();
    }
  });
  await folderPage.goto('http://localhost/#/library/folders');
  await folderPage.locator('.folder-card').first().waitFor();
  const fDiag = await folderPage.evaluate(() => {
    const cards = [...document.querySelectorAll('.folder-card')];
    return { count: cards.length, h0: document.querySelector('.folder-grid')?.offsetHeight, c0: cards[0]?.getBoundingClientRect().height };
  });
  await folderPage.evaluate(() => scrollTo(0, document.scrollingElement.scrollHeight * 0.65));
  await folderPage.waitForTimeout(200);
  const fDiag1 = await folderPage.evaluate(() => {
    const cards = [...document.querySelectorAll('.folder-card')];
    return { count: cards.length, h1: document.querySelector('.folder-grid')?.offsetHeight, c0: cards[0]?.getBoundingClientRect().height, small0: cards[0]?.querySelector('small')?.getBoundingClientRect().height };
  });
  // 确认确实构造出了折行高度差，且滚动后列表总高不会按行高差放大突跳
  assert.ok(fDiag1.c0 > fDiag.c0 + 8, `窄屏测试未触发折行高度差: ${JSON.stringify({ fDiag, fDiag1 })}`);
  assert.ok(Math.abs(fDiag1.h1 - fDiag.h0) < 400, `窄屏子目录总高突跳: ${fDiag.h0} -> ${fDiag1.h1} (${JSON.stringify({ fDiag, fDiag1 })})`);
  // 副标题文字不应被截断成省略号
  const clipped = await folderPage.locator('.folder-card-meta small').first().evaluate(el => getComputedStyle(el).textOverflow);
  assert.notEqual(clipped, 'ellipsis');

  // 2b：大字号专辑页，前 60 首无合作歌手、后 100 首有合作歌手，滚动不突跳
  const albumPage = await browser.newPage({ viewport: { width: 900, height: 800 }, serviceWorkers: 'block', reducedMotion: 'reduce' });
  const aErrors = [];
  albumPage.on('pageerror', e => aErrors.push(e.message));
  t.after(async () => { await albumPage.close(); assert.deepEqual(aErrors, []); });
  albumPage.setDefaultTimeout(6000);
  const albumTracks = Array.from({ length: 160 }, (_, i) => ({
    id: i + 1, title: '专辑曲' + (i + 1),
    artist: i < 60 ? '主唱甲' : '主唱甲 / 合作乙',
    album: '虚构大专辑', format: 'flac', duration_ms: 180000,
  }));
  await albumPage.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false }, can: { settings: false }, build: { version: 'test', commit: 'test' } });
      case '/api/library/albums/p': return send({ album: { id: 'p', name: '虚构大专辑', artist: '主唱甲', tracks: 160 }, tracks: albumTracks });
      default: return route.abort();
    }
  });
  await albumPage.addInitScript(() => {
    const s = document.createElement('style');
    s.textContent = 'html, body { font-size: 26px !important; } .track-name b { font-size: 26px !important; } .track-name small { font-size: 20px !important; }';
    document.addEventListener('DOMContentLoaded', () => document.head.appendChild(s));
  });
  await albumPage.goto('http://localhost/#/library/album/p');
  await albumPage.locator('.tracks li').first().waitFor();
  const aDiag0 = await albumPage.evaluate(() => ({
    h0: document.querySelector('.tracks')?.offsetHeight,
    r0: document.querySelector('.tracks li')?.getBoundingClientRect().height,
  }));
  await albumPage.evaluate(() => scrollTo(0, document.scrollingElement.scrollHeight * 0.65));
  await albumPage.waitForTimeout(200);
  const aDiag1 = await albumPage.evaluate(() => {
    const list = document.querySelector('.tracks');
    const items = list?.querySelectorAll('li') ?? [];
    const padTop = parseFloat(list?.style.paddingTop || '0');
    const padBot = parseFloat(list?.style.paddingBottom || '0');
    return {
      h1: list?.offsetHeight,
      r0: items[0]?.getBoundingClientRect().height,
      count: items.length,
      padStride: (padTop + padBot) / Math.max(1, 160 - items.length),
    };
  });
  assert.ok(aDiag1.r0 > aDiag0.r0 + 8, `大字号测试未触发行高差: ${JSON.stringify({ aDiag0, aDiag1 })}`);
  // 未渲染区的步距必须锁定在初始 stride，不能因首行换成高行而被重算放大
  assert.ok(Math.abs(aDiag1.padStride - aDiag0.r0) < 2, `大字号专辑未渲染行距被重算: ${aDiag0.r0} -> ${aDiag1.padStride}`);

  // 2c：歌单网格退回分批追加后的等价检查（混排本地与外部歌单，不走虚拟化）
  const plPage = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' });
  const pErrors = [];
  plPage.on('pageerror', e => pErrors.push(e.message));
  t.after(async () => { await plPage.close(); assert.deepEqual(pErrors, []); });
  plPage.setDefaultTimeout(6000);
  const playlists = Array.from({ length: 180 }, (_, i) => ({
    name: '歌单' + (i + 1), guid: (i < 60 ? 'local:' : 'feiniu~') + (i + 1),
    trackCount: 10, local: i < 60, ...(i >= 60 ? { from: '飞牛音乐' } : {}),
  }));
  await plPage.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false }, can: { settings: false }, build: { version: 'test', commit: 'test' } });
      case '/api/library/playlists': return send({ playlists });
      case '/api/lists/netease': return send({ lists: [], linked: false });
      case '/api/lists/covers': return send({ ids: [] });
      default: return route.abort();
    }
  });
  await plPage.goto('http://localhost/#/library/playlists');
  await plPage.locator('.list-grid li').first().waitFor();
  assert.equal(await plPage.locator('.list-grid li').count(), 60);
  assert.equal(await plPage.locator('.list-grid').evaluate(el => el.style.paddingTop), '');
});

test('3：手机 MV 页面内横屏旋转（data-turned 且 mv.css 生效）打开超过 100 首播放队列仍能滚到末尾', async t => {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block', reducedMotion: 'reduce' });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  page.setDefaultTimeout(6000);
  const songs = Array.from({ length: 200 }, (_, i) => ({
    id: i + 1, at: i + 1, title: '队列歌曲' + (i + 1), artist: '虚构歌手', duration_ms: 180000,
  }));
  const speaker = { device_id: 'd1', name: '书房音箱', alias: '', in_account: true, mode: 'takeover', online: true };
  await page.addInitScript(({ now }) => {
    localStorage.setItem('trackferry.speaker', 'd1');
    localStorage.setItem('trackferry.play-output', 'd1');
    window.EventSource = class extends EventTarget {
      readyState = 1;
      constructor() {
        super();
        setTimeout(() => this.dispatchEvent(new MessageEvent('hello', {
          data: JSON.stringify({
            now_ms: now,
            flows: [{ id: 'f1', device_id: 'd1', song: { title: '正在播', artist: '虚构歌手' }, player: { phase: 'playing', position_ms: 5000, duration_ms: 180000 } }],
            pulses: {},
          }),
        })), 20);
      }
      close() {}
    };
  }, { now: Date.now() });
  await page.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'demo',
        experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true }, build: { version: 'test', commit: 'test' } });
      case '/api/xiaomi': return send({ account: { linked: true, relink_required: false } });
      case '/api/devices': return send({ devices: [speaker], takeover_supported: true });
      case '/api/tv/outputs': return send({ devices: [], now_ms: Date.now() });
      case '/api/devices/d1/queue': return send({ total: 201, mode: 'loop', list: '长队列', wishes: [], songs, left: false });
      case '/api/sources': return send({ sources: [] });
      case '/api/observer': return send({ devices: [] });
      case '/api/takeover/runs': return send({ runs: [], stream_ready: true });
      case '/api/commands': return send({ commands: [] });
      default: return send({});
    }
  });
  await page.goto('http://localhost/#/');
  await page.getByRole('button', { name: /播放列表/ }).first().click();
  await page.locator('.q-songs li').first().waitFor();
  await page.evaluate(() => { document.documentElement.dataset.turned = ''; });
  // 确认 mv.css 的旋转样式已真正生效（rotate(90deg) 的矩阵首列为 0, 1）
  const transform = await page.locator('dialog.sheet[open]').evaluate(el => getComputedStyle(el).transform);
  assert.match(transform, /^matrix\(0,\s*1,\s*-1,\s*0,/, `mv.css 旋转样式未生效: ${transform}`);
  await page.locator('.sheet-body').evaluate(el => { el.scrollTop = el.scrollHeight; });
  await page.waitForFunction(() =>
    [...document.querySelectorAll('.q-songs li')].some(el => el.textContent.includes('队列歌曲200')),
  );
  // 确认确实处于虚拟滚动且滚到了底部，同时校验 aria-setsize / aria-posinset
  assert.ok(await page.locator('.q-songs li').count() < 150);
  const lastAria = await page.locator('.q-songs li').last().evaluate(el => ({
    size: el.getAttribute('aria-setsize'), pos: el.getAttribute('aria-posinset'),
  }));
  assert.deepEqual(lastAria, { size: '200', pos: '200' });
});

test('4：超过 100 首的榜单滚到底部，非前三名不能被错标为 Top 3 高亮样式', async t => {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  page.setDefaultTimeout(6000);
  const entries = Array.from({ length: 200 }, (_, i) => ({
    ref: 'c:' + (i + 1), title: '榜单歌' + (i + 1), artist: '虚构歌手', state: 'online', duration_ms: 180000,
  }));
  await page.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/'))
      return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    const send = json => route.fulfill({ json });
    switch (decodeURIComponent(pathname)) {
      case '/api/session': return send({ authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false }, can: { settings: false }, build: { version: 'test', commit: 'test' } });
      case '/api/lists/chart:netease:hot': return send({
        list: { guid: 'chart:netease:hot', name: '虚构热歌榜', trackCount: 200, local: false },
        entries, tracks: [],
        summary: { total: 200, library: 0, online: 200, by_name: 0, missing: 0 },
        random_excluded: false,
      });
      default: return route.abort();
    }
  });
  await page.goto('http://localhost/#/library/playlist/chart%3Anetease%3Ahot');
  await page.locator('.entries li').first().waitFor();
  const topColor = await page.locator('.entries li .entry-rank').first().evaluate(el => getComputedStyle(el).color);
  const normalColor = await page.locator('.entries li .entry-rank').nth(3).evaluate(el => getComputedStyle(el).color);
  assert.notEqual(topColor, normalColor);
  await bottom(page, '.entries li', '榜单歌200');
  const firstVisibleRankColor = await page.locator('.entries li .entry-rank').first().evaluate(el => ({
    rank: Number(el.textContent),
    color: getComputedStyle(el).color,
  }));
  assert.ok(firstVisibleRankColor.rank > 3);
  assert.equal(firstVisibleRankColor.color, normalColor);
});

test('6：键盘焦点行被卸载后焦点不掉回页首，且大列表补 aria-setsize/posinset、小列表保持原样', async t => {
  const page = await open(t, 'folders', 200);
  await page.locator('.batch-toggle').click();
  const firstRow = page.locator('.tracks li').first();
  await firstRow.waitFor();
  assert.equal(await firstRow.getAttribute('aria-setsize'), '200');
  assert.equal(await firstRow.getAttribute('aria-posinset'), '1');
  await firstRow.focus();
  await bottom(page, '.tracks li', '虚构歌曲200');
  const activeTag = await page.evaluate(() => ({
    isBody: document.activeElement === document.body,
    inList: !!document.activeElement?.closest('.tracks'),
  }));
  assert.equal(activeTag.isBody, false);
  assert.equal(activeTag.inList, true);
  // 再按 Tab 应落到当前可见窗口里的行，而非跳回页首
  await page.keyboard.press('Tab');
  const focusedPos = await page.evaluate(() => Number(document.activeElement?.getAttribute('aria-posinset') ?? 0));
  assert.ok(focusedPos > 100, `按 Tab 后焦点应留在底部窗口，实际 posinset=${focusedPos}`);

  // 100 行以内不加 aria-setsize / aria-posinset / tabIndex
  const small = await open(t, 'folders', 20);
  await small.locator('.tracks li').first().waitFor();
  const smallAttrs = await small.locator('.tracks').evaluate(el => ({
    tabIndex: el.getAttribute('tabindex'),
    setsize: el.firstElementChild?.getAttribute('aria-setsize'),
    posinset: el.firstElementChild?.getAttribute('aria-posinset'),
  }));
  assert.deepEqual(smallAttrs, { tabIndex: null, setsize: null, posinset: null });
});

test('7：行内弹窗开着时缩窄窗口或转屏，所在行不被卸载、弹窗与输入内容不丢失', async t => {
  const page = await open(t, 'artist/p', 500);
  await page.setViewportSize({ width: 1400, height: 800 });
  await page.locator('.tracks li').first().waitFor();
  // 确认双列并滚到中段，打开该屏某行的「更多 → 加入歌单 → 新建本地歌单」
  const cols = await page.locator('.tracks').evaluate(el => getComputedStyle(el).gridTemplateColumns.split(' ').length);
  assert.ok(cols >= 2, `需要双列才能测缩窄变单列，实际列数=${cols}`);
  await page.evaluate(() => scrollTo(0, document.scrollingElement.scrollHeight * 0.45));
  await page.waitForFunction(() => [...document.querySelectorAll('.tracks li')].some(el => el.textContent.includes('虚构歌曲220')));
  await page.locator('.tracks li').filter({ hasText: '虚构歌曲220' }).first().locator('.track-more').click();
  await page.locator('dialog.sheet[open]').getByRole('button', { name: '加入歌单' }).click();
  await page.locator('dialog.sheet[open]').getByRole('button', { name: /新建本地歌单/ }).click();
  const input = page.getByLabel('新歌单的名字');
  await input.fill('还没存的歌单');
  // 拉窄窗口（双列变单列）并模拟转屏尺寸变化
  await page.setViewportSize({ width: 420, height: 760 });
  await page.waitForTimeout(250);
  assert.equal(await input.isVisible(), true);
  assert.equal(await input.inputValue(), '还没存的歌单');
  // 关闭弹窗后列表仍可按新宽度正常滚到底部
  await page.locator('dialog.sheet[open]').getByRole('button', { name: '关闭' }).click();
  await bottom(page, '.tracks li', '虚构歌曲500');
});
