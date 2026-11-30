// Chromium engineering regression. Real static modules and CSS, with synthetic API responses.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const helper = await readFile(process.env.OBS_HELPER);
const staticRoot = new URL('../../main/resources/static/', import.meta.url);
const origin = 'https://obs-motion-fixture.test';
const match = '10000000-0000-0000-0000-000000000001';
const other = '10000000-0000-0000-0000-000000000002';
const teamA = '20000000-0000-0000-0000-000000000001';
const teamB = '20000000-0000-0000-0000-000000000002';
const identity = {
  installationId: '30000000-0000-0000-0000-000000000001',
  accountId: '30000000-0000-0000-0000-000000000002',
  sessionId: '30000000-0000-0000-0000-000000000003',
};
const key = 'a'.repeat(43);
const time = '2026-11-30T11:30:00Z';
const timeout = (teamId = teamA) => ({ id: 'timeout', type: 'TIMEOUT', startedAt: time, teamId });
const announcement = { id: 'announcement', type: 'ANNOUNCEMENT', startedAt: time };
const halftime = { id: 'half', type: 'HALFTIME', startedAt: time };
const labels = { a: 'Таймаут «Кедр»', b: 'Таймаут «Длинное название Вектора»', announcement: 'Объявление', half: 'Халфтайм', finished: 'Матч завершён' };
const snapshot = (activePauses, extra = {}) => ({
  matchId: match, status: 'IN_PROGRESS', startedAt: '2026-11-30T11:29:00Z', endedAt: null, serverNow: time,
  profile: { shortNames: { [teamB]: 'Вектор' }, teamColors: { [teamB]: '#334488' }, swapped: true },
  teams: [
    { teamId: teamA, teamName: 'Кедр', score: 4, photoUrl: null },
    { teamId: teamB, teamName: 'Длинное название Вектора', score: 3, photoUrl: null },
  ],
  activePauses, ...extra,
});

const browser = await chromium.launch({ executablePath: '/usr/bin/chromium', headless: true });
const cases = [];
try {
  async function fixture(mode, initial, options = {}) {
    const context = await browser.newContext({ viewport: { width: 1000, height: 160 }, ...options });
    const page = await context.newPage();
    page.setDefaultTimeout(5000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    // Release one real poll on demand and freeze motion at sampleable points.
    await page.addInitScript(() => {
      const later = window.setTimeout;
      let poll;
      window.setTimeout = (callback, delay, ...args) => {
        if (delay !== 1000) return later(callback, delay, ...args);
        poll = () => callback(...args);
      };
      window.hasPoll = () => Boolean(poll);
      window.deliverPoll = () => {
        const callback = poll;
        poll = null;
        callback();
      };
      const animate = Element.prototype.animate;
      Element.prototype.animate = function (...args) {
        const animation = animate.apply(this, args);
        if (this.closest('.scoreboard-timing')) animation.pause();
        return animation;
      };
    });
    const staff = mode === 'preview';
    const scope = mode === 'auto' ? 'auto' : match;
    const api = `/api/v1/obs/${staff ? 'previews' : 'sources'}/scoreboard/${scope}`;
    let payload = initial;
    let code = 200;
    const requests = [];
    await context.route('**/*', async route => {
      const request = route.request();
      const url = new URL(request.url());
      assert.equal(url.origin, origin);
      assert.equal(url.hash, '');
      const path = url.pathname;
      if (path === api) {
        const headers = await request.allHeaders();
        assert.equal(headers.referer, undefined);
        assert.equal(headers.authorization, staff ? undefined : `Bearer ${key}`);
        if (staff) {
          assert.equal(headers['x-ultistats-installation-id'], identity.installationId);
          assert.equal(headers['x-ultistats-account-id'], identity.accountId);
          assert.equal(headers['x-ultistats-session-id'], identity.sessionId);
        }
        requests.push(path);
        return route.fulfill({ status: code, json: mode === 'auto' ? { snapshot: payload } : payload });
      }
      if (staff && path === '/api/v1/installation') return route.fulfill({ json: {
        contractVersion: '1.0.0', installationId: identity.installationId, entryMode: 'SECURE',
        publicOrigin: origin, secureOrigin: origin,
      } });
      if (staff && path === '/api/v1/auth/session') return route.fulfill({ json: {
        contractVersion: '1.0.0', installationId: identity.installationId, sessionId: identity.sessionId,
        serverNow: time, state: 'AUTHENTICATED', lastActivityAt: time, idleExpiresAt: '2099-01-01T00:00:00Z',
        reauthenticatedUntil: null, replacedSessionId: null,
        permissions: ['SPORTS_WRITE', 'STATISTICS_READ_ALL', 'TRANSFER', 'OBS_ADMIN', 'API_DOCS'],
        account: { id: identity.accountId, login: 'fixture', displayName: 'Fixture', role: 'ORGANIZER', status: 'ACTIVE',
          mustChangePassword: false, createdAt: time, updatedAt: time },
      } });
      if (staff && path === '/staff-auth-v1.mjs') return route.fulfill({ contentType: 'text/javascript', body: helper });
      assert.match(path, /^\/(obs-sources|obs-preview|obs|auth)\/[\w-]+\.(html|mjs|css)$/);
      const type = { html: 'text/html', mjs: 'text/javascript', css: 'text/css' }[path.split('.').at(-1)];
      return route.fulfill({ contentType: type, body: await readFile(new URL(path.slice(1), staticRoot)) });
    });
    const query = mode === 'auto' ? 'mode=auto' : `matchId=${match}`;
    await page.goto(`${origin}/${staff ? 'obs-preview' : 'obs-sources'}/scoreboard.html?${query}${staff ? '' : `#key=${key}`}`);
    const ready = () => page.waitForFunction(() => window.hasPoll());
    await ready();
    assert.equal(await page.locator('#status').textContent(), '');
    async function deliver(value, status = 200) {
      payload = value;
      code = status;
      await page.evaluate(() => window.deliverPoll());
      await ready();
    }
    const expectLabels = async expected => assert.deepEqual(await page.locator('.scoreboard-notice').allTextContents(), expected);
    const animationCount = () => page.locator('.scoreboard-timing').evaluate(node => node.getAnimations({ subtree: true }).length);
    const bounds = () => page.locator('.scoreboard-timing').evaluate(node => {
      const { left, right, width } = node.getBoundingClientRect();
      return { left, right, width };
    });
    const setTime = position => page.locator('.scoreboard-timing').evaluate((node, value) => {
      for (const animation of node.getAnimations({ subtree: true })) animation.currentTime = value;
    }, position);
    const finish = () => page.locator('.scoreboard-timing').evaluate(async node => {
      const active = node.getAnimations({ subtree: true });
      for (const animation of active) animation.finish();
      await Promise.all(active.map(animation => animation.finished));
    });
    async function close() {
      assert.deepEqual(errors, []);
      assert.ok(requests.length > 0);
      await context.close();
    }
    return { page, deliver, expectLabels, animationCount, bounds, setTime, finish, close };
  }
  const center = box => assert.ok(Math.abs((box.left + box.right) / 2 - 500) < 0.1);
  const screenshot = (page, name) => process.env.OBS_EVIDENCE
    ? page.screenshot({ path: join(process.env.OBS_EVIDENCE, name), omitBackground: true }) : Promise.resolve();
  const widthAnimation = page => page.locator('.scoreboard-timing').evaluate(node => node.getAnimations().map(animation => ({
    duration: animation.effect.getTiming().duration,
    easing: animation.effect.getTiming().easing,
  })));
  const exact = await fixture('exact', snapshot(undefined));
  await exact.expectLabels([]);
  assert.equal(await exact.animationCount(), 0);
  const base = await exact.bounds();
  assert.equal(base.width, 180);
  center(base);
  await exact.page.evaluate(() => {
    window.initialTiming = document.querySelector('.scoreboard-timing');
    window.initialClock = document.querySelector('.scoreboard-clock');
    window.initialBar = document.querySelector('.scoreboard-bar');
  });
  const checkStable = () => exact.page.evaluate(() =>
    [window.initialTiming, window.initialClock, window.initialBar].every(node => node.isConnected));
  await exact.deliver(snapshot([timeout()]));
  await exact.expectLabels([labels.a]);
  assert.deepEqual(await widthAnimation(exact.page), [{ duration: 350, easing: 'cubic-bezier(0.22, 0.75, 0.25, 1)' }]);
  assert.ok(await checkStable());
  await exact.setTime(120);
  const midway = await exact.bounds();
  center(midway);
  assert.ok(midway.width > base.width);
  const partialOpacity = Number(await exact.page.locator('.scoreboard-notice').evaluate(node => getComputedStyle(node).opacity));
  assert.ok(partialOpacity > 0 && partialOpacity < 1);
  await screenshot(exact.page, 'exact-reveal-120ms.png');
  await exact.deliver(snapshot([timeout()]));
  assert.equal((await exact.bounds()).width, midway.width);
  await exact.finish();
  const opened = await exact.bounds();
  assert.ok(opened.width > midway.width);
  center(opened);
  cases.push('EXACT legacy initial, 350 ms centered opening, delayed label fade, stable bar/clock/panel and duplicate');

  await exact.deliver(snapshot([timeout(), announcement]));
  await exact.setTime(110);
  const mixed = await exact.bounds();
  await exact.deliver(snapshot([timeout(teamB), announcement]));
  await exact.expectLabels([labels.b, labels.announcement]);
  assert.ok(Math.abs((await exact.bounds()).width - mixed.width) < 1);
  await exact.finish();
  assert.equal(await exact.page.locator('.scoreboard-team.left .scoreboard-name').textContent(), 'Вектор');
  assert.equal(await exact.page.locator('.scoreboard-score').textContent(), '3 : 4');
  assert.equal(await exact.page.locator('.scoreboard-clock').textContent(), '01:00');
  const displayed = await exact.page.locator('.scoreboard-notice').evaluateAll(nodes => nodes.every(node => node.scrollWidth <= node.clientWidth));
  assert.ok(displayed);
  await screenshot(exact.page, 'exact-two-statuses.png');
  const long = snapshot([announcement, timeout(teamB)]);
  long.teams[1].teamName = 'Длинное название '.repeat(11).trim();
  await exact.deliver(long);
  await exact.finish();
  await exact.expectLabels([labels.announcement, `Таймаут «${long.teams[1].teamName}»`]);
  assert.equal((await exact.bounds()).width, 1000);
  assert.ok(await exact.page.locator('.scoreboard-notice').first().evaluate(node => node.scrollWidth <= node.clientWidth));
  await exact.deliver(snapshot([halftime, announcement]));
  await exact.expectLabels([labels.half, labels.announcement]);
  await exact.finish();
  await exact.deliver(snapshot([]));
  await exact.setTime(50);
  assert.equal(await exact.page.locator('.scoreboard-notices').getAttribute('aria-hidden'), 'true');
  assert.ok(Number(await exact.page.locator('.scoreboard-notice').first().evaluate(node => getComputedStyle(node).opacity)) < 1);
  const closing = await exact.bounds();
  center(closing);
  await exact.deliver(snapshot([timeout()]));
  assert.ok(Math.abs((await exact.bounds()).width - closing.width) < 1);
  await exact.finish();
  await exact.expectLabels([labels.a]);
  await exact.deliver(snapshot([]));
  await exact.finish();
  await exact.expectLabels([]);
  assert.equal((await exact.bounds()).width, 180);
  cases.push('combined labels, team handoff, halftime handoff, exit and rapid reversal sampled without a width jump');

  await exact.deliver(snapshot([timeout()]));
  await exact.setTime(150);
  await exact.deliver(null, 503);
  assert.match(await exact.page.locator('#status').textContent(), /переподключение/);
  await exact.expectLabels([labels.a]);
  await exact.deliver(snapshot([announcement]));
  await exact.expectLabels([labels.announcement]);
  assert.equal(await exact.animationCount(), 0);
  await exact.deliver(snapshot([], { status: 'FINISHED', endedAt: '2026-11-30T11:29:45Z' }));
  await exact.finish();
  await exact.expectLabels([labels.finished]);
  assert.equal(await exact.page.locator('.scoreboard-clock').textContent(), '00:45');
  await exact.close();
  cases.push('recovery snaps confirmed labels and finished uses the canonical end time');

  const auto = await fixture('auto', snapshot([timeout()]));
  await auto.expectLabels([labels.a]);
  assert.equal(await auto.animationCount(), 0);
  await auto.deliver(snapshot([timeout(), announcement]));
  assert.ok(await auto.animationCount() > 0);
  await auto.deliver(snapshot([halftime], { matchId: other }));
  await auto.expectLabels([labels.half]);
  assert.equal(await auto.animationCount(), 0);
  center(await auto.bounds());
  await auto.deliver(null);
  assert.equal(await auto.page.locator('#scoreboard').isHidden(), true);
  await auto.expectLabels([]);
  await auto.deliver(snapshot([announcement]));
  await auto.expectLabels([labels.announcement]);
  assert.equal(await auto.animationCount(), 0);
  await auto.close();
  cases.push('AUTO active first frame, in-flight match switch, null and new first frame');

  const preview = await fixture('preview', snapshot([timeout(teamB)]), { reducedMotion: 'reduce' });
  await preview.expectLabels([labels.b]);
  assert.equal(await preview.animationCount(), 0);
  await preview.deliver(snapshot([halftime, announcement]));
  await preview.expectLabels([labels.half, labels.announcement]);
  assert.equal(await preview.animationCount(), 0);
  await preview.deliver(snapshot(undefined));
  await preview.expectLabels([]);
  assert.equal((await preview.bounds()).width, 180);
  assert.equal(await preview.animationCount(), 0);
  await preview.page.emulateMedia({ reducedMotion: 'no-preference' });
  await preview.deliver(snapshot([timeout(teamB)]));
  assert.ok(await preview.animationCount() > 0);
  await preview.page.emulateMedia({ reducedMotion: 'reduce' });
  await preview.page.waitForFunction(() => !document.querySelector('.scoreboard-timing').getAnimations({ subtree: true }).length);
  await preview.expectLabels([labels.b]);
  await preview.close();
  cases.push('staff preview with the real coordinator, reduced motion and a live preference change');
  for (const entry of cases) console.log(`PASS ${entry}`);
} finally {
  await browser.close();
}
