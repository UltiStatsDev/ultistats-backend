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
  '/obs/scoreboard-model.mjs', '/obs/staff-preview.mjs',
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
    let denied = false, responded = 0;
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
      responded++;
      const snapshot = {...fixture, serverNow:instant(serverOffset), statsPresentation:presentation, presentationRevision:revision};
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
    await page.goto(origin + url);
    const initial = await frame();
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
    // A new revision of the same showing keeps the mounted panel and settled values.
    await panel.evaluate(node => { node.dataset.mountProbe = 'same'; });
    revision = 'same-generation-new-revision';
    serverOffset = 1000;
    const poll = page.waitForResponse(response => new URL(response.url()).pathname === path);
    await page.clock.runFor(112);
    await (await poll).finished();
    assert.ok(responded >= 2);
    assert.equal(await panel.getAttribute('data-mount-probe'), 'same');
    assertFills((await frame()).fills, 1);

    // Replacing the still-visible showing mounts a new generation with the same canonical data.
    presentation = stats(5, 3000, 'MANUAL');
    serverOffset = 3000;
    await page.clock.runFor(1000);
    await page.locator('.postmatch-panel:not([data-mount-probe])').waitFor({state:'attached'});
    assertFills((await frame()).fills, 0);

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

    if (mode === 'staff') {
      await page.emulateMedia({reducedMotion:'no-preference'});
      const staticUrl = origin + url + '&view=stats';
      await page.goto(staticUrl);
      assertFills((await frame()).fills, 1);
      assert.deepEqual((await frame()).numbers, exactNumbers);
      denied = true;
      await page.reload();
      await page.getByText('Ссылка недоступна').waitFor();
      assert.equal(await panel.count(), 0);
    }
    assert.deepEqual(errors, []);
    await context.close();
    console.log(`${mode}: server-clock motion, repeated snapshots, expiry, fresh manual show, and reduced motion`);
  }
} finally {
  await browser.close();
}
