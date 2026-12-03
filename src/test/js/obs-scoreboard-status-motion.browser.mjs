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
        if (this.closest('.scoreboard-timing, .scoreboard-score')) animation.pause();
        return animation;
      };
    });
    const staff = mode.startsWith('preview');
    const automatic = mode.endsWith('auto');
    const scope = automatic ? 'auto' : match;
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
        return route.fulfill({ status: code, json: automatic ? { snapshot: payload } : payload });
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
      if (path === '/uploads/fixture-team.svg') {
        const headers = await request.allHeaders();
        assert.equal(headers.authorization, undefined);
        assert.equal(headers.referer, undefined);
        return route.fulfill({
          contentType: 'image/svg+xml',
          body: '<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><circle cx="32" cy="32" r="30" fill="#4466bb"/></svg>',
        });
      }
      if (staff && path === '/staff-auth-v1.mjs') return route.fulfill({ contentType: 'text/javascript', body: helper });
      assert.match(path, /^\/(obs-sources|obs-preview|obs|auth)\/[\w-]+\.(html|mjs|css)$/);
      const type = { html: 'text/html', mjs: 'text/javascript', css: 'text/css' }[path.split('.').at(-1)];
      return route.fulfill({ contentType: type, body: await readFile(new URL(path.slice(1), staticRoot)) });
    });
    const query = automatic ? 'mode=auto' : `matchId=${match}`;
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
  assert.equal(await exact.page.locator('#status').textContent(), '');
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
  assert.equal(await auto.page.locator('#status').textContent(), 'Нет матча для трансляции');
  await auto.expectLabels([]);
  await auto.deliver(snapshot([announcement]));
  await auto.expectLabels([labels.announcement]);
  assert.equal(await auto.animationCount(), 0);
  await auto.close();
  cases.push('AUTO active first frame, in-flight match switch, null and new first frame');

  const preview = await fixture('preview', snapshot([timeout(teamB)]), { reducedMotion: 'reduce' });
  await preview.expectLabels([labels.b]);
  assert.equal(await preview.animationCount(), 0);
  await preview.deliver(null, 503);
  assert.equal(await preview.page.locator('#status').textContent(), 'Табло: переподключение…');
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
  const goal = (teamId, sequenceNumber) => ({
    id: `40000000-0000-0000-0000-${String(sequenceNumber).padStart(12, '0')}`, teamId, sequenceNumber,
  });
  const goalSnapshot = (a, b, revision, latestGoals = [], extra = {}) => {
    const value = snapshot([], {
      goalMotion: { revision, lastInvalidationRevision: 0, lastSequenceNumber: revision, latestGoals },
      ...extra,
    });
    value.teams[0].score = a;
    value.teams[1].score = b;
    value.profile.teamColors[teamA] = '#f87171';
    return value;
  };
  const text = ({ page }) => page.locator('.scoreboard-score').textContent();
  const motion = ({ page }) => page.locator('.scoreboard-score').evaluate(score =>
    score.getAnimations({ subtree: true }).map(({ effect }) => ({
      teamId: effect.target.closest('[data-team-id]')?.dataset.teamId,
      side: Array.from(score.querySelectorAll('[data-team-id]')).indexOf(effect.target.closest('[data-team-id]')),
      frames: effect.getKeyframes().map(frame => frame.transform),
      duration: effect.getTiming().duration,
      easing: effect.getTiming().easing,
    })));
  const checkGoal = async (fixture, teamId, side, color) => {
    const animations = await motion(fixture);
    assert.equal(animations.length, 2);
    assert.ok(animations.every(animation => animation.teamId === teamId && animation.side === side));
    assert.ok(animations.every(animation => animation.duration === 300 && animation.easing === 'cubic-bezier(0.22, 0.75, 0.25, 1)'));
    assert.deepEqual(animations.map(animation => animation.frames).sort(), [
      ['translateY(0px)', 'translateY(-105%)'], ['translateY(105%)', 'translateY(0px)'],
    ]);
    const painted = await fixture.page.locator('.scoreboard-score').evaluate(score => {
      const incoming = score.getAnimations({ subtree: true }).find(animation =>
        animation.effect.target.classList.contains('scoreboard-score-current'));
      const time = incoming.currentTime;
      incoming.currentTime = 0;
      const color = getComputedStyle(incoming.effect.target).color;
      incoming.currentTime = time;
      return color;
    });
    assert.equal(painted, color);
  };
  const scoreTime = ({ page }, sample) => page.locator('.scoreboard-score').evaluate((score, time) => {
    for (const animation of score.getAnimations({ subtree: true })) animation.currentTime = time;
  }, sample);
  const goalA = goal(teamA, 4);
  const goalB = goal(teamB, 5);
  const exactGoals = await fixture('exact', goalSnapshot(8, 8, 3, [goal(teamA, 3)]));
  assert.equal(await text(exactGoals), '8 : 8');
  assert.deepEqual(await motion(exactGoals), []);
  await exactGoals.page.evaluate(() => {
    window.goalClock = document.querySelector('.scoreboard-clock');
    window.goalTiming = document.querySelector('.scoreboard-timing');
  });
  const older = goalSnapshot(9, 8, 4, [goalA]);
  await exactGoals.deliver(older);
  await checkGoal(exactGoals, teamA, 1, 'rgb(248, 113, 113)');
  await scoreTime(exactGoals, 65);
  await exactGoals.deliver(older);
  assert.deepEqual(await exactGoals.page.locator('.scoreboard-score').evaluate(score =>
    score.getAnimations({ subtree: true }).map(animation => animation.currentTime)), [65, 65]);
  await screenshot(exactGoals.page, 'exact-goal-65ms.png');

  const twoSides = goalSnapshot(9, 9, 5, [goalA, goalB], { activePauses: [timeout()] });
  await exactGoals.deliver(twoSides);
  assert.equal((await motion(exactGoals)).length, 4);
  assert.equal(await exactGoals.animationCount(), 2);
  assert.ok(await exactGoals.page.evaluate(() => window.goalClock.isConnected && window.goalTiming.isConnected));
  assert.equal(await text(exactGoals), '9 : 9');
  await exactGoals.deliver(older);
  assert.equal(await text(exactGoals), '9 : 9');
  assert.equal((await motion(exactGoals)).length, 4);

  const secondGoalA = goal(teamA, 7);
  const newest = goalSnapshot(10, 9, 7, [goalB, secondGoalA], { activePauses: [timeout()] });
  newest.profile.swapped = false;
  await exactGoals.deliver(newest);
  assert.equal(await text(exactGoals), '10 : 9');
  const live = await motion(exactGoals);
  assert.equal(live.filter(animation => animation.teamId === teamA && animation.side === 0).length, 2);
  assert.equal(await exactGoals.page.locator('.scoreboard-score [data-team-id]').first().evaluate(el =>
    el.scrollWidth <= el.clientWidth), true);
  await exactGoals.page.locator('.scoreboard-score').evaluate(async score => {
    const active = score.getAnimations({ subtree: true });
    for (const animation of active) animation.finish();
    await Promise.all(active.map(animation => animation.finished));
  });
  assert.deepEqual(await motion(exactGoals), []);
  await exactGoals.deliver(goalSnapshot(9, 9, 8, [goalA, goalB], {
    goalMotion: { revision: 8, lastInvalidationRevision: 8, lastSequenceNumber: 6, latestGoals: [goalA, goalB] },
  }));
  assert.equal(await text(exactGoals), '9 : 9');
  assert.deepEqual(await motion(exactGoals), []);
  await exactGoals.deliver(goalSnapshot(10, 9, 9, [goalB, secondGoalA], {
    goalMotion: { revision: 9, lastInvalidationRevision: 8, lastSequenceNumber: 7, latestGoals: [goalB, secondGoalA] },
  }));
  assert.equal(await text(exactGoals), '9 : 10');
  assert.deepEqual(await motion(exactGoals), []);
  await exactGoals.close();
  cases.push('EXACT goal duration, direction and UUID accent, running clock/status, duplicate, stale, rapid, swap, 9 to 10 and undo/restore');

  const autoBaseline = goalSnapshot(4, 3, 1);
  const autoGoals = await fixture('auto', autoBaseline);
  await autoGoals.deliver(goalSnapshot(4, 4, 2, [goal(teamB, 2)]));
  await checkGoal(autoGoals, teamB, 0, 'rgb(51, 68, 136)');
  await autoGoals.deliver(null, 503);
  assert.equal(await autoGoals.page.locator('#status').textContent(), '');
  await autoGoals.deliver(autoBaseline); // Reaching the server again with a stale snapshot is not reconciliation.
  assert.equal(await text(autoGoals), '4 : 4');
  await autoGoals.deliver(goalSnapshot(5, 4, 3, [goal(teamB, 2), goal(teamA, 3)]));
  assert.equal(await text(autoGoals), '4 : 5');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.deliver(goalSnapshot(7, 6, 4, [goal(teamB, 4)], { matchId: other }));
  assert.equal(await text(autoGoals), '6 : 7');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.deliver(goalSnapshot(7, 7, 5, [goal(teamB, 4)], { matchId: other }));
  assert.equal(await text(autoGoals), '7 : 7');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.deliver(goalSnapshot(8, 7, 5, [goal(teamB, 4)], { matchId: other }));
  assert.equal(await text(autoGoals), '7 : 8');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.deliver(goalSnapshot(10, 7, 9, [goal(teamB, 4), goal(teamA, 9)], { matchId: other }));
  assert.equal(await text(autoGoals), '7 : 10');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.deliver(goalSnapshot(10, 8, 10, [], { matchId: other, goalMotion: undefined }));
  assert.equal(await text(autoGoals), '8 : 10');
  assert.deepEqual(await motion(autoGoals), []);
  await autoGoals.close();
  cases.push('AUTO right-team goal, stale recovery, match replacement, score-only, team-only result, coalesced and legacy updates');

  const previewGoals = await fixture('preview', goalSnapshot(0, 0, 0), { reducedMotion: 'reduce' });
  await previewGoals.deliver(goalSnapshot(1, 0, 2, [goal(teamA, 2)]));
  assert.equal(await text(previewGoals), '0 : 1');
  assert.deepEqual(await motion(previewGoals), []);
  await previewGoals.page.emulateMedia({ reducedMotion: 'no-preference' });
  await previewGoals.deliver(goalSnapshot(1, 1, 4, [goal(teamA, 2), goal(teamB, 4)]));
  await checkGoal(previewGoals, teamB, 0, 'rgb(51, 68, 136)');
  await previewGoals.page.emulateMedia({ reducedMotion: 'reduce' });
  await previewGoals.page.waitForFunction(() => !document.querySelector('.scoreboard-score').getAnimations({ subtree: true }).length);
  assert.equal(await text(previewGoals), '1 : 1');
  await previewGoals.close();
  cases.push('staff preview reduced motion and preference change within a transition');
  const palette = {
    background: '#1B3028', text: '#FCF8EA', caption: '#FF00FF',
    teamAccents: { [teamA]: '#A3CA84', [teamB]: '#E3A97A' },
  };
  const sharedSnapshot = (a, revision, latestGoals = [], extra = {}) => {
    const value = goalSnapshot(a, 3, revision, latestGoals, { palette, ...extra });
    value.teams[0].photoUrl = '/uploads/fixture-team.svg';
    value.profile.shortNames[teamA] = 'Кедр с длинным названием в эфирном табло'.repeat(2);
    return value;
  };
  const computed = page => page.evaluate(() => {
    const pixel = document.createElement('canvas').getContext('2d');
    const rgb = color => {
      pixel.clearRect(0, 0, 1, 1);
      pixel.fillStyle = color;
      pixel.fillRect(0, 0, 1, 1);
      return [...pixel.getImageData(0, 0, 1, 1).data].slice(0, 3);
    };
    const roles = selector => {
      const style = getComputedStyle(document.querySelector(selector));
      return [rgb(style.backgroundColor), rgb(style.color)];
    };
    const plates = [...document.querySelectorAll('.scoreboard-team')].map(plate => {
      const { backgroundColor, boxShadow, color } = getComputedStyle(plate);
      const name = plate.querySelector('.scoreboard-name');
      const badge = plate.querySelector('.scoreboard-logo');
      return {
        teamId: plate.dataset.teamId,
        wash: rgb(backgroundColor), color: rgb(color),
        stripe: boxShadow === 'none' ? null : rgb(boxShadow.match(/rgba?\([^)]+\)/)[0]),
        name: name.textContent, ellipsis: name.scrollWidth > name.clientWidth && getComputedStyle(name).textOverflow,
        photo: Boolean(badge.querySelector('img')?.src.startsWith('blob:')),
        initials: badge.querySelector('.scoreboard-initials').hidden ? null : badge.textContent,
      };
    });
    return {
      plates, center: roles('.scoreboard-middle'), clock: roles('.scoreboard-clock'), photo: roles('.scoreboard-logo'),
      timing: roles('.scoreboard-timing'), score: document.querySelector('.scoreboard-score').textContent,
      noticeColor: rgb(getComputedStyle(document.querySelector('.scoreboard-notice')).color),
      width: document.querySelector('.scoreboard-bar').getBoundingClientRect().width,
    };
  });
  const expectedRoles = [[27, 48, 40], [252, 248, 234]];
  const original = sharedSnapshot(4, 1, [], { activePauses: [timeout()] });
  const scoring = sharedSnapshot(5, 2, [goal(teamA, 2)], { activePauses: [timeout(), announcement] });
  for (const mode of ['exact', 'auto', 'preview', 'preview-auto']) {
    const shared = await fixture(mode, original, { viewport: { width: 1920, height: 1080 } });
    await shared.page.locator('.scoreboard-team.right img').waitFor();
    const active = await computed(shared.page);
    assert.deepEqual(active.plates, [
      { teamId: teamB, wash: [71, 75, 58], color: expectedRoles[1], stripe: [227, 169, 122],
        name: 'Вектор', ellipsis: false, photo: false, initials: 'В' },
      { teamId: teamA, wash: [57, 82, 60], color: expectedRoles[1], stripe: [163, 202, 132],
        name: original.profile.shortNames[teamA], ellipsis: 'ellipsis', photo: true, initials: null },
    ]);
    for (const role of ['center', 'clock', 'timing', 'photo']) assert.deepEqual(active[role], expectedRoles);
    assert.deepEqual(active.noticeColor, expectedRoles[1]);
    assert.equal(active.score, '3 : 4');
    assert.equal(active.width, 1920);
    await shared.expectLabels([labels.a]);
    if (mode === 'exact') {
      await screenshot(shared.page, 'shared-scoreboard-1920.png');
      const swapped = structuredClone(original);
      swapped.profile.swapped = false;
      await shared.deliver(swapped);
      assert.deepEqual((await computed(shared.page)).plates, active.plates.toReversed());
      assert.equal(await text(shared), '4 : 3');

      await shared.deliver(scoring);
      await checkGoal(shared, teamA, 1, 'rgb(163, 202, 132)');
      await scoreTime(shared, 65);
      await shared.setTime(120);
      await shared.page.evaluate(() => {
        const root = document.querySelector('#scoreboard');
        window.liveAnimations = root.getAnimations({ subtree: true });
        window.liveTimes = window.liveAnimations.map(animation => animation.currentTime);
        window.liveNodes = ['.scoreboard-bar', '.scoreboard-clock', '.scoreboard-timing', '.scoreboard-team.right img']
          .map(selector => root.querySelector(selector));
      });

      const changed = { ...palette, background: '#193029', text: '#FEFDFB', teamAccents: { ...palette.teamAccents, [teamA]: '#00FF00' } };
      await shared.deliver({ ...scoring, palette: changed });
      await checkGoal(shared, teamA, 1, 'rgb(0, 255, 0)');
      const stable = () => shared.page.evaluate(() => {
        const actual = document.querySelector('#scoreboard').getAnimations({ subtree: true });
        return window.liveNodes.every(node => node.isConnected) && actual.length === window.liveAnimations.length &&
          actual.every(animation => window.liveAnimations.includes(animation) &&
            animation.currentTime === window.liveTimes[window.liveAnimations.indexOf(animation)]);
      });
      assert.ok(await stable());
      assert.deepEqual((await computed(shared.page)).center, [[25, 48, 41], [254, 253, 251]]);

      await shared.deliver({ ...scoring, palette: { ...changed, teamAccents: { [teamA]: '#00FF00' } } });
      assert.ok(await stable());
      await checkGoal(shared, teamA, 1, 'rgb(248, 113, 113)');
      const legacy = await computed(shared.page);
      assert.deepEqual(legacy.center, [[23, 32, 46], [255, 255, 255]]);
      assert.deepEqual(legacy.plates.map(plate => [plate.wash, plate.stripe]), [
        [[51, 68, 136], null], [[248, 113, 113], null],
      ]);
      await shared.deliver({ ...scoring, palette: undefined });
      assert.deepEqual(await computed(shared.page), legacy);
      assert.ok(await stable());
      await shared.deliver(scoring);
      assert.ok(await stable());
      await checkGoal(shared, teamA, 1, 'rgb(163, 202, 132)');
    }

    await shared.deliver({ ...(mode === 'exact' ? scoring : original), palette: undefined });
    const legacy = await computed(shared.page);
    assert.deepEqual(legacy.center, [[23, 32, 46], [255, 255, 255]]);
    assert.ok(legacy.plates.every(plate => plate.stripe === null));
    assert.deepEqual(legacy.plates.map(plate => plate.wash), [[51, 68, 136], [248, 113, 113]]);
    assert.equal(legacy.score, mode === 'exact' ? '3 : 5' : '3 : 4');
    assert.equal(await shared.page.locator('.scoreboard-clock').textContent(), '01:00');
    if (mode === 'exact') {
      await shared.page.locator('#scoreboard').evaluate(async root => {
        const animations = root.getAnimations({ subtree: true });
        for (const animation of animations) animation.finish();
        await Promise.all(animations.map(animation => animation.finished));
      });
      await screenshot(shared.page, 'legacy-scoreboard-1920.png');
    }
    await shared.close();
    cases.push(`${mode} palette, exact wash and stripe at 1920 × 1080, team photo/name/score, shared roles and legacy restoration`);
  }

  for (const entry of cases) console.log(`PASS ${entry}`);
} finally {
  await browser.close();
}
