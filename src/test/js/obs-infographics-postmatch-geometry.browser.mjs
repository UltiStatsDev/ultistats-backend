// Run with OBS_PLAYWRIGHT pointing to Playwright's entry module and, optionally,
// OBS_CHROMIUM pointing to a Chromium executable. The fixture makes no live requests.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';

const {chromium} = process.env.OBS_PLAYWRIGHT
  ? await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href)
  : await import('playwright');
const assets = new URL('../../main/resources/static/obs/', import.meta.url);
const fixture = `<!doctype html><meta charset="utf-8">
  <link rel="stylesheet" href="/infographics.css">
  <link rel="stylesheet" href="/infographics-postmatch.css">
  <style>
    #frame { position: relative; width: 1920px; height: 1080px; transform-origin: top left; }
    #focus-anchor { position: absolute; opacity: 0; }
  </style>
  <button id="focus-anchor">Fixture focus</button>
  <div id="frame"><main id="stage"><article id="infographics" data-graphic-kind="postmatch"></article></main></div>`;
const routes = new Map([
  ['/', ['text/html', fixture]],
  ...['infographics.css', 'infographics-postmatch.css', 'infographics-postmatch.mjs'].map(file => [
    `/${file}`, [file.endsWith('.mjs') ? 'text/javascript' : 'text/css', readFileSync(new URL(file, assets))],
  ]),
]);
const values = [0, 9, 10, 99, 100, null];
const browser = await chromium.launch({executablePath: process.env.OBS_CHROMIUM});

function close(actual, expected, description) {
  assert.ok(Math.abs(actual - expected) <= 0.05, `${description}: ${actual} ≠ ${expected}`);
}

try {
  const page = await browser.newPage({viewport: {width: 1920, height: 1080}, reducedMotion: 'reduce'});
  await page.route('**/*', route => {
    const response = routes.get(new URL(route.request().url()).pathname);
    return response ? route.fulfill({contentType: response[0], body: response[1]}) : route.abort();
  });
  await page.goto('http://postmatch.test/');

  const teamFixtures = [
    {teamId: '00000000-0000-0000-0000-000000000002', score: 0, accuracy: 0.25, possession: null,
      name: 'Сборная Северного берега имени первого межрегионального чемпионата',
      metrics: {accuratePasses: 12, inaccuratePasses: 3, blocks: 0, interceptions: 2, breaks: 0}},
    {teamId: '00000000-0000-0000-0000-000000000001', score: 128, accuracy: 0.75, possession: null, name: 'Юг',
      metrics: {accuratePasses: 27, inaccuratePasses: 1, blocks: 3, interceptions: 4, callahans: 1, breaks: 2}},
  ];
  const viewports = [
    {width: 1920, height: 1080, scale: 1},
    {width: 1920, height: 1080, scale: 0.4},
    {width: 640, height: 360, scale: 1},
    {width: 320, height: 180, scale: 1},
  ];
  const center = box => box.left + box.width / 2;
  await page.locator('#focus-anchor').focus();
  for (const {width, height, scale} of viewports) {
    await page.setViewportSize({width, height});
    const extreme = teamFixtures.map(team => ({...team, score: Number.MAX_SAFE_INTEGER}));
    for (const teams of [teamFixtures, [...teamFixtures].reverse(), extreme]) {
      const rendered = await page.evaluate(async ({teams, width, height, scale}) => {
        const {renderPostmatch, validatePostmatch} = await import('/infographics-postmatch.mjs');
        const node = (tag, text, className = '') => {
          const element = document.createElement(tag);
          element.textContent = text;
          element.className = className;
          return element;
        };
        const frame = document.querySelector('#frame');
        Object.assign(frame.style, {width: width + 'px', height: height + 'px', transform: 'scale(' + scale + ')'});
        const root = document.querySelector('#infographics');
        const model = validatePostmatch({statsAsOfEventAt: null, teams}, teams);
        root.replaceChildren(renderPostmatch(node, teams, model));
        const box = element => element.getBoundingClientRect().toJSON();
        const textBox = element => {
          const range = new Range();
          range.selectNodeContents(element);
          return box(range);
        };
        const title = root.querySelector('h2');
        return {
          title: {text: title.textContent, box: textBox(title)},
          frame: box(frame),
          focused: document.activeElement.id,
          scores: [...root.querySelectorAll('.postmatch-score')].map(score => score.textContent),
          sides: [...root.querySelectorAll('.postmatch-side')].map(side => {
            const heading = side.querySelector('h3');
            const score = side.querySelector('.postmatch-score');
            return {
              heading: {text: heading.textContent, box: box(heading), textBox: textBox(heading), title: heading.title},
              score: score && {text: score.textContent, box: textBox(score), color: getComputedStyle(score).color},
              rings: [...side.querySelectorAll('.postmatch-ring')].map(box),
              ringValue: side.querySelector('.postmatch-ring-value').textContent,
              sideBox: box(side),
            };
          }),
          noPossession: root.querySelector('.postmatch-no-possession').textContent,
        };
      }, {teams, width, height, scale});
      assert.equal(rendered.title.text, 'Итоговый счёт');
      const mid = center(rendered.frame);
      close(center(rendered.title.box), mid, 'finished score heading center');
      assert.deepEqual(rendered.scores, teams.map(team => String(team.score)));
      assert.equal(rendered.focused, 'focus-anchor');
      assert.equal(rendered.noPossession, 'Нет данных о владении.');
      assert.equal(rendered.sides.length, 2);
      for (const [index, side] of rendered.sides.entries()) {
        const {heading, score, rings, ringValue} = side;
        const team = teams[index];
        assert.equal(heading.text, team.name);
        assert.equal(heading.title, team.name);
        assert.equal(score.text, String(team.score));
        assert.equal(score.color, index === 0 ? 'rgb(83, 199, 237)' : 'rgb(212, 184, 255)');
        assert.equal(ringValue, team.accuracy * 100 + '.0 %');
        assert.equal(rings.length, 2);
        close(center(heading.box), (center(rings[0]) + center(rings[1])) / 2, 'team heading over its ring pair');
        if (heading.textBox.width <= heading.box.width) {
          close(center(heading.textBox), center(heading.box), 'visible team title centered');
        }
        close(rings[0].top, rings[1].top, 'rings share top');
        assert.ok(heading.box.bottom <= rings[0].top && score.box.bottom <= rings[0].top);
        if (index === 0) {
          assert.ok(score.box.left >= heading.box.right && score.box.right <= mid);
          assert.ok(mid - score.box.right < 0.05 * rendered.frame.width);
        } else {
          assert.ok(score.box.right <= heading.box.left && score.box.left >= mid);
          assert.ok(score.box.left - mid < 0.05 * rendered.frame.width);
        }
      }
      close((rendered.sides[0].sideBox.right + rendered.sides[1].sideBox.left) / 2, mid, 'team separation centered');
      if (teams === teamFixtures && process.env.OBS_POSTMATCH_EVIDENCE) {
        await page.screenshot({path: join(process.env.OBS_POSTMATCH_EVIDENCE, 'postmatch-' + width + '-' + scale + '.png')});
      }
    }
  }

  await page.setViewportSize({width: 1920, height: 1080});
  await page.locator('#frame').evaluate(frame => { frame.style.width = ''; frame.style.height = ''; });
  for (const scale of [1, 0.4]) {
    let columns;
    for (const offset of values.keys()) {
      const pairs = values.map((_, index) => [values[(index + offset) % values.length],
        values[(index + offset + 1) % values.length]]);
      const {frame, rows} = await page.evaluate(async ({scale, pairs}) => {
        const {renderPostmatch, validatePostmatch} = await import('/infographics-postmatch.mjs');
        const node = (tag, text, className = '') => {
          const element = document.createElement(tag);
          element.textContent = text;
          element.className = className;
          return element;
        };
        const teams = [{teamId: 'left', name: 'Север'}, {teamId: 'right', name: 'Юг'}];
        const keys = ['accuratePasses', 'inaccuratePasses', 'blocks', 'interceptions', 'callahans', 'breaks'];
        const stats = validatePostmatch({statsAsOfEventAt: null, teams: teams.map(({teamId}, side) => ({
          teamId, score: 0, accuracy: 0, possession: 0.5,
          metrics: Object.fromEntries(keys.map((key, i) => [key, pairs[i][side]])),
        }))}, teams);
        const frame = document.querySelector('#frame');
        frame.style.transform = `scale(${scale})`;
        document.querySelector('#infographics').replaceChildren(renderPostmatch(node, teams, stats));
        const box = element => element.getBoundingClientRect().toJSON();
        const textBox = element => {
          const range = new Range();
          range.selectNodeContents(element);
          return box(range);
        };
        return {frame: box(frame), rows: [...document.querySelectorAll('.postmatch-row')].map(row => ({
          tracks: [...row.querySelectorAll('.postmatch-track')].map(box),
          fills: [...row.querySelectorAll('.postmatch-fill')].map(box),
          counts: [...row.querySelectorAll('.postmatch-count')].map(element => ({
            box: box(element), text: element.textContent, textBox: textBox(element),
          })),
          label: textBox(row.querySelector('h3')),
          spoken: row.getAttribute('aria-label'),
        }))};
      }, {scale, pairs});

      close(frame.width, 1920 * scale, 'frame width');
      close(frame.height, 1080 * scale, 'frame height');
      assert.equal(rows.length, 6);
      for (const [index, {tracks: [left, right], fills, counts, label, spoken}] of rows.entries()) {
        const description = `scale ${scale}, row ${index + 1}, values ${pairs[index].join('/')}`;
        close(left.width, right.width, `${description}: equal tracks`);
        close(center(label), center(frame), `${description}: title center`);
        close(counts[0].box.width, counts[1].box.width, `${description}: equal value columns`);
        close((center(counts[0].box) + center(counts[1].box)) / 2, center(frame), `${description}: mirrored values`);
        close(fills[0].right, left.right, `${description}: left fill starts at inner edge`);
        close(fills[1].left, right.left, `${description}: right fill starts at inner edge`);
        const [l, r] = pairs[index];
        const expectedScale = l === null || r === null ? null : Math.max(1, l, r);
        const positions = [left.right, right.left, ...counts.map(count => center(count.box))];
        columns ??= positions;
        positions.forEach((position, side) => close(position, columns[side], `${description}: stable column ${side}`));
        counts.forEach((count, side) => {
          const value = pairs[index][side];
          assert.equal(count.text, value === null ? '—' : String(value));
          if (value === null) assert.ok(spoken.includes(`${side === 0 ? 'Север' : 'Юг'} нет данных`));
          close(center(count.textBox), center(count.box), `${description}: value ${side} is centered`);
          assert.ok(count.textBox.width <= count.box.width + 0.05, `${description}: value ${side} fits`);
          const ratio = expectedScale === null ? 0 : value / expectedScale;
          close(fills[side].width, ratio * [left, right][side].width, `${description}: fill ${side} width`);
        });
      }
    }
  }
} finally {
  await browser.close();
}

console.log('Postmatch headings, ring pairs and canonical scores stay aligned at 1920×1080, 40% scale, 640×360 and 320×180.');
console.log('Six postmatch rows keep mirrored track and value geometry at 1920×1080 and 40% scale.');
