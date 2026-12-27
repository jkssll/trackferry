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
  ['playlist/local:p', '.entries li'], ['playlists', '.list-grid li', '歌单1000'],
]) test(path + ' 长列表可以直接拖到底', async t => {
  await bottom(await open(t, path, 1000), selector, title ?? '虚构歌曲1000');
});

test('多选加歌单时可滚到最后一张', async t => {
  const page = await open(t, 'folders', 5000);
  await page.locator('.batch-toggle').click();
  await page.locator('.tracks li').first().click();
  await page.locator('.batch-bar .btn-primary').click();
  await page.locator('.pick-all').waitFor();
  await bottom(page, '.picks button', '歌单5000');
  const write = page.waitForRequest(r => r.url().endsWith('/playlist-writes/batch'));
  await page.locator('.picks button').last().click();
  assert.deepEqual((await write).postDataJSON(), { ids: ['local:5000'], songs: [{ track_id: 1 }] });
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
