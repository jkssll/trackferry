import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const song = { id: 1, title: '清晨', artist: '林间', duration_ms: 60000, format: 'mp3' };
let browser;
before(async () => { browser = await launchBrowser(); });
after(() => browser?.close());

async function phone(t, path = 'library/tracks') {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true,
    serviceWorkers: 'block', reducedMotion: 'reduce' });
  t.after(() => page.close());
  page.setDefaultTimeout(4000);
  await page.route('**/*', (route) => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) {
      return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    }
    if (pathname === '/api/session') return route.fulfill({ json: {
      authenticated: true, user: { id: 1, name: '示例', role: 'member' }, server_id: 'demo',
      experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false },
      can: { settings: false }, build: { version: 'test', commit: 'test' },
    } });
    if (pathname === '/api/library/tracks') return route.fulfill({ json: { items: [song], total: 1, page: 1, pages: 1 } });
    return route.fulfill({ json: {} });
  });
  await page.goto('http://localhost/#/' + path);
  return page;
}

// 测命中对象，布局宽度算不到 transform 和扩展热区的伪元素。
async function assertTarget(button) {
  assert.ok(await button.evaluate((el) => {
    const r = el.getBoundingClientRect();
    const x = r.left + r.width / 2, y = r.top + r.height / 2;
    return [[-21, 0], [21, 0], [0, -21], [0, 21]].every(([dx, dy]) => el.contains(document.elementFromPoint(x + dx, y + dy)));
  }), await button.getAttribute('aria-label'));
}

test('触屏上点封面、收藏和更多的边缘不会落空或误触邻键', async (t) => {
  const page = await phone(t);
  const row = page.locator('.tracks li').first();
  for (const button of [row.locator('.track-lead button'), row.locator('button[aria-pressed]'), row.locator('button[aria-haspopup]')]) {
    await assertTarget(button);
  }
  await page.locator('.batch-toggle').tap();
  await row.locator('.track-lead').tap();
  assert.equal(await row.getAttribute('aria-checked'), 'true');
});

test('收藏失败有可见的提示，重试成功清掉提示', async (t) => {
  const page = await phone(t);
  let failed = true;
  await page.route('**/tracks/1/favorite', (route) => failed ? route.abort() : route.fulfill({ json: { favorite: true } }));
  const heart = page.locator('.tracks button[aria-pressed]');
  await heart.tap();
  await page.getByRole('alert').waitFor();
  assert.equal(await heart.getAttribute('aria-pressed'), 'false');
  failed = false;
  await heart.tap();
  await page.locator('.tracks button[aria-pressed=true]').waitFor();
  await page.getByRole('alert').waitFor({ state: 'hidden' });
});

test('换词后曲库断线，旧结果不再留在新词下，切到在线页不显示曲库错误', async (t) => {
  const page = await phone(t, 'search');
  await page.route('**/library/search?*', (route) => new URL(route.request().url()).searchParams.get('q') === song.title
    ? route.fulfill({ json: { tracks: [song] } }) : route.abort());
  const input = page.locator('.search-box input');
  await input.fill(song.title);
  const hit = page.locator('.hits button.hit');
  await hit.waitFor();
  await assertTarget(page.locator('.kind-chips button').first());
  await input.fill('午后');
  await page.getByRole('alert').waitFor();
  assert.equal(await hit.count(), 0);
  await page.getByRole('tab').last().tap();
  await page.getByRole('alert').waitFor({ state: 'hidden' });
});

test('搜不到长词时仍能在屏内点到在线查找', async (t) => {
  const page = await phone(t, 'search');
  await page.route('**/library/search?*', (route) => route.fulfill({ json: { tracks: [] } }));
  await page.locator('.search-box input').fill('MorningWind'.repeat(8));
  const next = page.locator('.search-none button');
  await next.waitFor();
  assert.ok(await next.evaluate((el) => el.getBoundingClientRect().right <= innerWidth));
  await next.tap();
  assert.equal(await page.getByRole('tab').last().getAttribute('aria-selected'), 'true');
});

test('歌曲菜单关闭后焦点回到原来的更多按钮', async (t) => {
  const page = await phone(t);
  const more = page.locator('.tracks button[aria-haspopup]').first();
  await more.press('Enter');
  await page.getByRole('dialog').waitFor();
  await page.keyboard.press('Escape');
  await page.getByRole('dialog').waitFor({ state: 'hidden' });
  assert.ok(await more.evaluate((el) => el === document.activeElement));
});

test('长歌手名不撑开歌曲菜单，收藏错误留在可操作的弹窗内', async (t) => {
  const page = await phone(t, 'search');
  const track = { ...song, artist: 'LakeSide'.repeat(12) };
  await page.route('**/library/search?*', (route) => route.fulfill({ json: { tracks: [track] } }));
  await page.route('**/favorite', (route) => route.abort());
  await page.locator('.search-box input').fill(song.title);
  await page.locator('.hit-more').tap();
  const dialog = page.getByRole('dialog');
  const heart = dialog.locator('button[aria-pressed]').first();
  await heart.waitFor();
  assert.ok(await dialog.locator('.sheet-body').evaluate((el) => el.scrollWidth <= el.clientWidth));
  await heart.tap();
  await dialog.getByRole('alert').waitFor();
  assert.equal(await page.getByRole('alert').count(), 1);
});
