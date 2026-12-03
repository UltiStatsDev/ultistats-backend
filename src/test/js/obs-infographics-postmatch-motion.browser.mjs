import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://postmatch-motion.test';
const id = n => '00000000-0000-0000-0000-' + String(n).padStart(12, '0');
const match = id(1);
const key = 'a'.repeat(43);
const start = Date.parse('2026-12-01T00:00:00Z');
const instant = offset => new Date(start + offset).toISOString();
const teams = [
  {teamId:id(2), name:'Север', roster:[]},
  {teamId:id(3), name:'Юг', roster:[]},
];
const stats = (generation, offset, origin, pageSeconds = 2) => ({
  generation:id(generation), kind:'STATS', matchId:match, origin,
  startedAt:instant(offset), expiresAt:instant(offset + pageSeconds * 1000), pageSeconds,
});
const fixture = {
  matchId:match, status:'FINISHED', presentationRevision:'result',
  phase:{kind:'HIDDEN', startedAt:null},
  settings:{rosterPageSeconds:8, pointPageSeconds:8, leaderPageSeconds:8},
  teams,
  palette:{background:'#1B3028',text:'#FCF8EA',caption:'#D1DBCB',teamAccents:{[id(2)]:'#A3CA84',[id(3)]:'#E3A97A'}},
  postmatch:{
    statsAsOfEventAt:null,
    teams:teams.map(({teamId}, i) => ({
      teamId, score:i ? 128 : 0, accuracy:i ? null : 1/3, possession:i ? 0.25 : 0.75,
      possessionTimeMs:i ? 250 : 750,
      metrics:{accuratePasses:i ? 5 : 10, inaccuratePasses:0, blocks:i ? null : 1,
        interceptions:0, callahans:null, breaks:0},
    })),
  },
};
const source = '/api/v1/obs/sources/infographics/';
const preview = '/api/v1/obs/previews/infographics/';
const modes = [
  ['EXACT', '/obs-sources/infographics.html?matchId=' + match + '#key=' + key, source + match],
  ['AUTO', '/obs-sources/infographics.html?mode=auto#key=' + key, source + 'auto'],
  ['staff', '/obs-preview/infographics.html?matchId=' + match, preview + match],
];
const assets = new Set([
  '/obs-sources/infographics.html', '/obs-preview/infographics.html',
  '/obs/infographics.mjs', '/obs/infographics-model.mjs', '/obs/infographics-postmatch.mjs',
  '/obs/infographics.css', '/obs/infographics-postmatch.css', '/obs/protected-source-client.mjs',
  '/obs/scoreboard-model.mjs', '/obs/staff-preview.mjs', '/obs/colors.mjs',
]);
const previewHelper = `
export function createStaffSession() {
  const capture = {};
  let valid = false;
  return {
    bootstrap: async permission => { valid = permission === 'OBS_ADMIN'; },
    capture: () => capture,
    isCurrent: token => valid && token === capture,
    subscribe: () => () => {},
    protectedFetch: (url, options) => fetch(url, {...options, headers:{'x-staff-fixture':'OBS_ADMIN'}}),
    dispose: () => { valid = false; },
  };
}`;
const finalFills = [100/3, 75, null, 25, 100, 50, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
const exactNumbers = ['0', '128', '33.3 %', '75.0 %', '—', '25.0 %', '10', '5', '0', '0', '1', '—'];
function assertFills(actual, progress, epsilon = 1e-8) {
  assert.equal(actual.length, finalFills.length);
  finalFills.forEach((target, i) => {
    if (target === null) assert.equal(actual[i], null);
    else assert.ok(Math.abs(actual[i] - target * progress) < epsilon,
      `fill ${i} was ${actual[i]}, expected ${target * progress}`);
  });
}

const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
try {
  for (const [mode, url, path] of modes) {
    const context = await browser.newContext({viewport:{width:320, height:180}});
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    let serverOffset = 0, presentation = stats(4, 0, 'AUTO', 3), revision = fixture.presentationRevision;
    let denied = false, responded = 0, rosterExit, unavailable = false;
    let palette = fixture.palette, snapshotTeams = teams, postmatch = fixture.postmatch;
    await context.route('**/*', async route => {
      const request = route.request();
      const {origin:requestOrigin, pathname} = new URL(request.url());
      if (requestOrigin !== origin) return route.abort();
      if (assets.has(pathname)) {
        const contentType = pathname.endsWith('.mjs') ? 'text/javascript'
          : pathname.endsWith('.css') ? 'text/css' : 'text/html';
        return route.fulfill({contentType,body:readFileSync(new URL('../../main/resources/static' + pathname, import.meta.url))});
      }
      if (pathname === '/auth/staff-session.mjs') {
        return route.fulfill({contentType:'text/javascript', body:previewHelper});
      }
      if (pathname !== path) return route.abort();
      const headers = request.headers();
      const authorized = mode === 'staff'
        ? headers['x-staff-fixture'] === 'OBS_ADMIN' && headers.authorization === undefined
        : headers.authorization === 'Bearer ' + key && headers['x-staff-fixture'] === undefined;
      if (!authorized || denied) return route.fulfill({status:403});
      if (unavailable) return route.fulfill({status:503});
      responded++;
      const snapshot = {...fixture, teams:snapshotTeams, postmatch, palette,
        serverNow:instant(serverOffset), statsPresentation:presentation, presentationRevision:revision, rosterExit};
      return route.fulfill({json:mode === 'AUTO' ? {snapshot} : snapshot});
    });
    await page.clock.install({time:start - 100});
    await page.clock.pauseAt(start);
    const panel = page.locator('.postmatch-panel');
    const frame = () => panel.evaluate(element => {
      const select = selector => [...element.querySelectorAll(selector)];
      const values = ['.postmatch-score', '.postmatch-ring-value', '.postmatch-count']
        .flatMap(selector => select(selector).map(value => value.querySelector('[aria-hidden="true"]')?.textContent ?? value.textContent));
      return {
        numbers:values.slice(0,12),
        fills:[
          ...select('.postmatch-ring').map(ring => {
            const match = ring.style.background.match(/([.\d]+)%/);
            return match ? Number(match[1]) : null;
          }),
          ...select('.postmatch-fill').map(bar => parseFloat(bar.style.width)),
        ],
      };
    });
    const paint = () => panel.evaluate(element => {
      const colors = (selector, property) => [...element.querySelectorAll(selector)].map(part => getComputedStyle(part)[property]);
      return {
        background:getComputedStyle(element.parentElement).backgroundColor,
        surface:getComputedStyle(element.querySelector('.postmatch-ring'), '::before').backgroundColor,
        text:getComputedStyle(element).color,
        captions:colors('figcaption', 'color'),
        scores:colors('.postmatch-score', 'color'),
        bars:colors('.postmatch-fill', 'backgroundColor').slice(0, 2),
        track:colors('.postmatch-track', 'backgroundColor')[0],
        divider:getComputedStyle(element.querySelector('.postmatch-summary'), '::before').backgroundColor,
        ring:getComputedStyle(element.querySelector('.postmatch-ring')).backgroundImage,
      };
    });
    await page.goto(origin + url);
    const initial = await frame();
    const initialPaint = await paint();
    assert.equal(initialPaint.background, 'rgb(27, 48, 40)');
    assert.equal(initialPaint.surface, initialPaint.background);
    assert.equal(initialPaint.text, 'rgb(252, 248, 234)');
    assert.deepEqual(initialPaint.captions, Array(4).fill('rgb(209, 219, 203)'));
    assert.deepEqual(initialPaint.scores, ['rgb(163, 202, 132)', 'rgb(227, 169, 122)']);
    assert.deepEqual(initialPaint.bars, initialPaint.scores);
    assert.match(initialPaint.ring, /rgb\(163, 202, 132\)/);
    assert.match(initialPaint.ring, /color\(srgb /);
    assert.match(initialPaint.track, /^color\(srgb /);
    assert.notEqual(initialPaint.track, initialPaint.divider);
    assert.ok(responded);
    assertFills(initial.fills, 0);
    assert.equal(initial.numbers[0], '0');
    assert.match(initial.numbers[1], /^[!?%@#&]{3}$/);
    assert.equal(initial.numbers[4], '—');
    const accessible = await panel.ariaSnapshot();
    assert.match(accessible, /128/);
    assert.match(accessible, /33\.3 %/);
    assert.match(accessible, /Точные пасы · Север 10, Юг 5/);
    assert.doesNotMatch(accessible, /[!?@#&]/);
    const boxes = () => panel.evaluate(element =>
      [...element.querySelectorAll('.postmatch-row, .postmatch-ring, .postmatch-team h3')].map(item => item.getBoundingClientRect().toJSON()));
    const initialBoxes = await boxes();

    await page.clock.runFor(336);
    const beforeCountEnd = await frame();
    assert.notEqual(beforeCountEnd.numbers[1], '128');
    assert.ok(beforeCountEnd.fills[4] > 0 && beforeCountEnd.fills[4] < 40);
    await page.clock.runFor(16);
    assert.deepEqual((await frame()).numbers, exactNumbers);
    assert.deepEqual(await boxes(), initialBoxes);
    await page.clock.runFor(144);
    const nearMiddle = await frame();
    assert.ok(nearMiddle.fills[4] > 48 && nearMiddle.fills[4] < 50);
    await page.clock.runFor(496);
    const beforeFillEnd = await frame();
    assert.ok(beforeFillEnd.fills[4] > 99 && beforeFillEnd.fills[4] < 100);
    // Recoloring the same showing keeps the mounted panel and settled values.
    await panel.evaluate(node => { node.dataset.mountProbe = 'same'; });
    palette = {...fixture.palette, teamAccents:{[id(2)]:'#123456',[id(3)]:'#ABCDEF'}};
    revision = 'same-generation-new-revision';
    serverOffset = 1000;
    const poll = page.waitForResponse(response => new URL(response.url()).pathname === path);
    await page.clock.runFor(112);
    await (await poll).finished();
    assert.ok(responded >= 2);
    assert.equal(await panel.getAttribute('data-mount-probe'), 'same');
    assertFills((await frame()).fills, 1);
    assert.deepEqual((await paint()).bars, ['rgb(18, 52, 86)', 'rgb(171, 205, 239)']);

    // Replacing the still-visible showing mounts a new generation with the same canonical data.
    presentation = stats(5, 3000, 'MANUAL');
    palette = undefined;
    serverOffset = 3000;
    await page.clock.runFor(1000);
    await page.locator('.postmatch-panel:not([data-mount-probe])').waitFor({state:'attached'});
    assertFills((await frame()).fills, 0);
    const legacyPaint = await paint();
    assert.equal(legacyPaint.background, 'rgb(20, 30, 48)');
    assert.deepEqual(legacyPaint.scores, ['rgb(83, 199, 237)', 'rgb(212, 184, 255)']);
    assert.deepEqual(legacyPaint.bars, legacyPaint.scores);

    serverOffset = 3500;
    await page.reload();
    assertFills((await frame()).fills, 0.5, 0.00001);
    assert.deepEqual((await frame()).numbers, exactNumbers);
    await page.clock.runFor(512);
    assertFills((await frame()).fills, 1);
    await page.clock.runFor(1000);
    assert.equal(await panel.count(), 0);
    serverOffset = 5100;
    await page.reload();
    await page.waitForLoadState('networkidle');
    assert.equal(await panel.count(), 0);

    // A second manual showing with identical stats has its own motion, then reduced motion settles it.
    presentation = stats(6, 6000, 'MANUAL');
    serverOffset = 6000;
    await page.reload();
    assertFills((await frame()).fills, 0);
    await page.emulateMedia({reducedMotion:'reduce'});
    await page.clock.runFor(32);
    assertFills((await frame()).fills, 1);
    assert.deepEqual((await frame()).numbers, exactNumbers);

    await page.emulateMedia({reducedMotion:'no-preference'});
    const overlay = page.locator('#infographics');
    const timed = (generation, entry, origin = 'MANUAL') => ({
      ...stats(generation, entry + 350, origin), enterStartedAt:instant(entry),
    });
    const animation = () => overlay.evaluate(element => {
      const moving = element.getAnimations().find(animation =>
        animation.effect.getKeyframes().some(frame => frame.transform));
      return moving && {id:moving.id, timing:moving.effect.getTiming(), frames:moving.effect.getKeyframes()};
    });
    const curve = 'cubic-bezier(0.22, 0.75, 0.25, 1)';

    presentation = timed(7, 7100, 'AUTO');
    serverOffset = 7000;
    await page.reload({waitUntil:'networkidle'});
    assert.equal(await panel.count(), 0);
    await page.clock.runFor(112);
    await panel.waitFor({state:'attached',timeout:1500});
    const entry = await animation();
    assert.equal(entry.timing.duration, 350);
    assert.equal(entry.timing.easing, curve);
    assert.match(entry.frames[0].transform, /^translateY\(calc\(/);
    assert.equal(entry.frames[1].transform, 'translateY(0px)');
    const entered = await frame();
    assert.match(entered.numbers[1], /^[!?%@#&]{3}$/);
    assert.ok(entered.fills[4] < 1);

    serverOffset = 7460;
    await page.reload();
    assert.equal(await animation(), undefined);
    assert.deepEqual((await frame()).numbers, exactNumbers);
    assert.ok((await frame()).fills[4] < 50);
    await page.clock.runFor(1985);
    assert.equal(await animation(), undefined);
    assertFills((await frame()).fills, 1);
    await page.clock.runFor(20);
    const naturalExit = await animation();
    assert.ok(naturalExit.timing.duration <= 350 && naturalExit.timing.duration > 320);
    assert.equal(naturalExit.timing.easing, curve);
    assertFills((await frame()).fills, 1);
    await page.clock.runFor(350);
    assert.equal(await panel.count(), 0);

    presentation = timed(8, 10000);
    serverOffset = 10000;
    await page.reload();
    const position = await overlay.evaluate(element => {
      const entry = element.getAnimations().find(animation =>
        animation.effect.getKeyframes().some(frame => frame.transform));
      entry.pause();
      entry.currentTime = 120;
      return getComputedStyle(element).transform;
    });
    assert.ok(Number(position.slice(0,-1).split(', ').at(-1)) > 0, position);
    presentation = null;
    serverOffset = 10120;
    rosterExit = {generation:id(8), kind:'STATS', startsAt:instant(10120), endsAt:instant(10470)};
    const stopResponse = page.waitForResponse(response => new URL(response.url()).pathname === path);
    await page.clock.runFor(178);
    await (await stopResponse).finished();
    await page.locator('#infographics[data-stats-motion="exiting"]').waitFor();
    assert.equal((await animation()).frames[0].transform, position);
    await overlay.evaluate(element => { element.getAnimations()[0].id = 'original-exit'; });
    const repeatResponse = page.waitForResponse(response => new URL(response.url()).pathname === path);
    serverOffset = 10356;
    palette = fixture.palette;
    await page.clock.runFor(175);
    await (await repeatResponse).finished();
    assert.equal((await animation()).id, 'original-exit');
    assert.deepEqual((await paint()).bars, initialPaint.bars);
    await page.clock.runFor(118);
    assert.equal(await panel.count(), 0);

    serverOffset = 10450;
    await page.reload();
    assert.equal(await panel.count(), 0);
    rosterExit = undefined;
    presentation = timed(9, 11000);
    serverOffset = 11000;
    await page.emulateMedia({reducedMotion:'reduce'});
    await page.reload();
    await panel.waitFor();
    assert.equal(await animation(), undefined);
    assertFills((await frame()).fills, 1);
    await page.emulateMedia({reducedMotion:'no-preference'});
    unavailable = true;
    await page.clock.runFor(180);
    await panel.waitFor({state:'detached'});
    assert.equal(await page.locator('#status').textContent(),mode === 'staff' ? 'Инфографика: переподключение…' : '');
    unavailable = false;
    serverOffset = 11500;
    await page.clock.runFor(1000);
    await panel.waitFor();
    assert.equal(await animation(), undefined);

    if (mode === 'staff') {
      await page.emulateMedia({reducedMotion:'no-preference'});
      const staticUrl = origin + url + '&view=stats';
      await page.goto(staticUrl);
      assertFills((await frame()).fills, 1);
      assert.deepEqual((await frame()).numbers, exactNumbers);
      assert.equal(await overlay.evaluate(element => element.getAnimations().length), 0);
      snapshotTeams = [...teams].reverse();
      postmatch = {...fixture.postmatch, teams:[...fixture.postmatch.teams].reverse()};
      await page.reload();
      assert.deepEqual((await frame()).numbers.slice(0, 2), ['128', '0']);
      assert.deepEqual((await paint()).scores, [...initialPaint.scores].reverse());
      assert.deepEqual((await paint()).bars, [...initialPaint.bars].reverse());
      denied = true;
      await page.reload();
      await page.getByText('Ссылка недоступна').waitFor();
      assert.equal(await panel.count(), 0);
    }
    assert.deepEqual(errors, []);
    await context.close();
    console.log(`${mode}: entry/reading/exit, repeated stop, replay, reconnect, reduced motion, and legacy snapshots`);
  }
} finally {
  await browser.close();
}
