// Actual protected HTTP over isolated PostgreSQL and loopback HTTPS.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { createHash, randomUUID } from 'node:crypto';

const { origin, urls, pg, match, other, team_a, team_b, evidence, spki, cookies, staff } = JSON.parse(readFileSync(0, 'utf8'));
const { chromium } = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const sql = text => execFileSync('docker', ['exec', '-i', pg, 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1', '-U', 'obs_fixture', '-d', 'obs_fixture'], { input: text, encoding: 'utf8' });
const browser = await chromium.launch({ executablePath: '/usr/bin/chromium', headless: true, args: [`--ignore-certificate-errors-spki-list=${spki}`] });
const observations = [];
const errors = [];

try {
  const viewer = await browser.newContext({ viewport: { width: 1000, height: 160 } });
  const preview = await browser.newContext({ viewport: { width: 1000, height: 160 } });
  await preview.addCookies(Object.entries(cookies).map(([name, value]) => ({ name, value, url: origin, secure: true })));
  const surfaces = await Promise.all([
    ['EXACT', viewer, urls.exact], ['AUTO', viewer, urls.auto],
    ['staff EXACT', preview, `${origin}/obs-preview/scoreboard.html?matchId=${match}`],
    ['staff AUTO', preview, `${origin}/obs-preview/scoreboard.html?mode=auto`],
  ].map(async ([name, context, url]) => {
    const page = await context.newPage();
    page.on('pageerror', error => errors.push(name + ': ' + error.message));
    await page.goto(url);
    return { name, page };
  }));

  const read = async (expected, expectedLabels, expectedLeft) => {
    await Promise.all(surfaces.map(async ({ name, page }) => {
      await page.waitForFunction(({ labels, left }) =>
        JSON.stringify([...document.querySelectorAll('.scoreboard-notice')].map(node => node.textContent)) === JSON.stringify(labels) &&
        document.querySelector('.scoreboard-team.left')?.dataset.teamId === left,
      { labels: expectedLabels, left: expectedLeft });
      observations.push({ surface: name, stage: expected, labels: expectedLabels, left: expectedLeft,
        clock: await page.locator('.scoreboard-clock').textContent() });
    }));
  };
  const event = async (type, teamId) => {
    const response = await preview.request.post(`${origin}/api/v1/matches/${match}/events`, {
      headers: staff,
      data: { eventId: randomUUID(), type, teamId, occurredAt: new Date().toISOString() },
    });
    assert.equal(response.status(), 201, `${type}: ${await response.text()}`);
    const committed = await response.json();
    assert.equal(committed.teamId, teamId);
    return committed.id;
  };
  await read('active match before timeout', [], team_a);

  const manualStart = await event('TIMEOUT_START', team_b);
  await read('manual selection of right-side team committed through API', ['Таймаут «Сосна»'], team_a);
  const renderer = 'obs/scoreboard-renderer.mjs';
  const served = await surfaces[0].page.request.get(`${origin}/${renderer}`);
  assert.equal(served.status(), 200);
  const rendererSha = createHash('sha256').update(await served.body()).digest('hex');
  assert.equal(rendererSha, createHash('sha256').update(readFileSync(`src/main/resources/static/${renderer}`)).digest('hex'));

  const profile = { swapped: true, shortNames: { [team_b]: 'С' }, teamColors: {} };
  sql(`INSERT INTO obs_scoreboard_profiles(match_id,payload) VALUES ('${match}', '${JSON.stringify(profile)}');`);
  await read('swapped sides and short name override', ['Таймаут «Сосна»'], team_b);
  for (const { page } of surfaces) {
    assert.equal(await page.locator('.scoreboard-team.left .scoreboard-name').textContent(), 'С');
    assert.equal(await page.locator('.scoreboard-score').textContent(), '0 : 0');
  }
  sql(`INSERT INTO match_announcements(match_id,id,started_second,started_nano) SELECT
    '${match}','${randomUUID()}',floor(epoch)::bigint,((epoch-floor(epoch))*1000000000)::int
    FROM (SELECT extract(epoch FROM clock_timestamp()) AS epoch) AS start;`);
  await read('overlapping announcement', ['Таймаут «Сосна»', 'Объявление'], team_b);
  await surfaces[0].page.screenshot({ path: `${evidence}/timeout-and-announcement.png`, omitBackground: true });
  await event('TIMEOUT_END', team_b);
  await read('confirmed close keeps only announcement', ['Объявление'], team_b);

  const primaryStart = await event('TIMEOUT_START', team_a);
  await read('subsequent timeout uses its own start row', ['Объявление', 'Таймаут «Кедр»'], team_b);
  sql(`UPDATE events SET team_id=NULL WHERE id='${primaryStart}';`);
  await read('historical committed start with missing team', ['Объявление', 'Таймаут'], team_b);
  sql(`UPDATE events SET deleted_at=now() WHERE id='${primaryStart}';`);
  await read('deleted start and older closed start stay hidden', ['Объявление'], team_b);
  assert.equal(sql(`SELECT team_id FROM events WHERE id='${manualStart}'`).trim(), team_b);

  sql(`UPDATE matches SET ended_at=started_at+interval '90 seconds' WHERE id='${match}';`);
  await read('finished match suppresses stale pauses', ['Матч завершён'], team_b);
  for (const { page } of surfaces) {
    await page.waitForFunction(() => document.querySelector('.scoreboard-clock')?.textContent === '01:30');
  }
  const runningClocks = observations.filter(row => row.stage === 'manual selection of right-side team committed through API');
  assert.ok(runningClocks.every(row => row.clock !== '00:00'), 'active match clock remains anchored');
  sql(`UPDATE matches SET started_at=now() WHERE id='${other}';`);
  await Promise.all(surfaces.filter(({ name }) => name.endsWith('AUTO')).map(({ page }) =>
    page.waitForFunction(id => document.querySelector('.scoreboard-team.left')?.dataset.teamId === id &&
      !document.querySelector('.scoreboard-notice'), team_a)));
  assert.deepEqual(errors, []);
  writeFileSync(`${evidence}/timeout-browser-results.json`, JSON.stringify({ observations, rendererSha }, null, 2));
  console.log(`PASS ${observations.length} real Chromium surface/state observations; both AUTO surfaces switch match`);
} finally {
  await browser.close();
}
