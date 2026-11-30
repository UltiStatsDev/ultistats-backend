import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://leaders.test';
const id = n => '00000000-0000-0000-0000-' + String(n).padStart(12,'0');
const match = id(1);
const key = 'a'.repeat(43);
const photoUrl = '/uploads/' + id(20) + '.png';
const photo = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a6iYAAAAASUVORK5CYII=', 'base64');
const longName = 'Александра Соловьёва-Рождественская '.repeat(4).trim();
const player = (n, name, stats = {}, photoUrl = null) => ({
  participantId:id(n), name, number:n, photoUrl, ratingTenths:75,
  components:{
    ordinaryAccuratePasses:0, ratedGoals:0, assists:0, blocks:0, blocksAsMarker:0,
    blocksAsFieldPlayer:0, interceptions:0, callahans:0, attackTenths:0, defenseTenths:0, ...stats,
  },
});
const accurate = player(10, longName, {
  ordinaryAccuratePasses:15, ordinaryPassAttempts:19, ratedGoals:3, assists:1, attackTenths:75,
}, photoUrl);
const zero = player(11, 'Кирилл Рощин', {ordinaryPassAttempts:0, ratedGoals:4, assists:1, attackTenths:75});
const legacy = player(12, 'Рада Сафонова', {ordinaryAccuratePasses:7, assists:2, attackTenths:37});
legacy.ratingTenths = 37;
const defender = player(13, 'Нина Крылова', {
  ordinaryPassAttempts:0, blocks:1, blocksAsMarker:2, blocksAsFieldPlayer:3, interceptions:4, callahans:0, defenseTenths:170,
});
defender.ratingTenths = 170;

const starts = Date.parse('2026-11-30T00:00:00Z');
const instant = offset => new Date(starts + offset).toISOString();
const snapshot = {
  matchId:match, serverNow:instant(0), status:'IN_PROGRESS', presentationRevision:'leaders-fixture',
  phase:{kind:'HIDDEN',startedAt:null},
  settings:{rosterPageSeconds:8,pointPageSeconds:8,leaderPageSeconds:8},
  palette:{background:'#1B3028',text:'#FCF8EA',caption:'#D1DBCB',teamAccents:{[id(2)]:'#A3CA84',[id(3)]:'#E3A97A'}},
  teams:[
    {teamId:id(2),name:'Север',roster:[accurate,zero,defender]},
    {teamId:id(3),name:'Юг',roster:[legacy]},
  ],
  leaderPresentation:{
    generation:id(30),startedAt:instant(0),expiresAt:instant(6000),pageSeconds:2,
    teams:[
      {teamId:id(2),state:'READY',attack:[accurate,zero],defense:[defender]},
      {teamId:id(3),state:'READY',attack:[legacy],defense:[]},
    ],
  },
};

const assets = [
  '/obs-sources/infographics.html', '/obs-preview/infographics.html',
  '/obs/infographics.mjs', '/obs/infographics-model.mjs', '/obs/infographics-postmatch.mjs',
  '/obs/infographics.css', '/obs/infographics-postmatch.css', '/obs/Manrope-Variable.woff2',
  '/obs/protected-source-client.mjs', '/obs/scoreboard-model.mjs', '/obs/staff-preview.mjs', '/obs/colors.mjs',
];
const previewHelper = `
export function createStaffSession() {
  const capture = {};
  let canRead = false;
  return {
    bootstrap: async permission => { canRead = permission === 'OBS_ADMIN'; },
    capture: () => capture,
    isCurrent: value => canRead && value === capture,
    subscribe: () => () => {},
    protectedFetch: (url, options) => fetch(url, {...options,headers:{'x-staff-fixture':'OBS_ADMIN'}}),
    dispose: () => { canRead = false; },
  };
}`;
const sourcePath = '/api/v1/obs/sources/infographics/';
const previewPath = '/api/v1/obs/previews/infographics/';
const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
const observed = new Set();
try {
  const context = await browser.newContext({viewport:{width:1920,height:1080},reducedMotion:'reduce'});
  await context.route('**/*', route => {
    const request = route.request();
    const {origin:requestOrigin,pathname} = new URL(request.url());
    if (requestOrigin !== origin) return route.abort();
    if (assets.includes(pathname)) {
      const contentType = pathname.endsWith('.woff2') ? 'font/woff2' : pathname.endsWith('.mjs') ? 'text/javascript'
        : pathname.endsWith('.css') ? 'text/css' : 'text/html';
      return route.fulfill({contentType,body:readFileSync(new URL('../../main/resources/static' + pathname,import.meta.url))});
    }
    if (pathname === '/auth/staff-session.mjs') return route.fulfill({contentType:'text/javascript',body:previewHelper});
    if (pathname === photoUrl) {
      assert.equal(request.headers().authorization, undefined);
      return route.fulfill({contentType:'image/png',body:photo});
    }
    if (!pathname.startsWith(sourcePath) && !pathname.startsWith(previewPath)) return route.abort();
    const headers = request.headers();
    const valid = pathname.startsWith(previewPath)
      ? headers['x-staff-fixture'] === 'OBS_ADMIN' && headers.authorization === undefined
      : headers.authorization === 'Bearer ' + key && headers['x-staff-fixture'] === undefined;
    if (!valid) return route.fulfill({status:403});
    observed.add(pathname);
    const payload = structuredClone(snapshot);
    if (pathname.startsWith(previewPath)) {
      payload.leaderPresentation.teams[1].attack[0].components.ordinaryPassAttempts = null;
    }
    if (pathname.endsWith('/auto')) {
      payload.leaderPresentation.teams[1].state = 'UNAVAILABLE';
      payload.leaderPresentation.teams[1].attack = [];
    }
    return route.fulfill({json:pathname.endsWith('/auto') ? {snapshot:payload} : payload});
  });
  const modes = [
    ['EXACT','/obs-sources/infographics.html?matchId=' + match + '#key=' + key,sourcePath + match],
    ['AUTO','/obs-sources/infographics.html?mode=auto#key=' + key,sourcePath + 'auto'],
    ['staff preview','/obs-preview/infographics.html?matchId=' + match,previewPath + match],
  ];
  for (const [mode,url,path] of modes) {
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.clock.install({time:starts});
    await page.goto(origin + url);
    const plate = page.locator('#infographics[data-graphic-kind=leaders]');
    await plate.waitFor();
    assert.equal(await plate.evaluate(node => getComputedStyle(node).backgroundColor), 'rgb(20, 30, 48)');
    assert.ok(observed.has(path));
    const labels = () => plate.locator('.leader-stat > span').allTextContents();
    const values = () => plate.locator('.leader-stat > strong').allTextContents();
    const names = () => plate.locator('.person .name').allTextContents();
    const right = mode === 'AUTO' ? [] : [legacy.name];
    assert.equal(await plate.locator('h2').textContent(), 'Лучшие в атаке');
    assert.deepEqual(await labels(), ['Пасы Точные / всего','Голевые пасы','Голы']);
    assert.deepEqual(await values(), ['15 / 19','—','1',right.length ? '2' : '—','3',right.length ? '0' : '—']);
    assert.deepEqual(await names(), [longName,...right]);
    assert.equal(await plate.evaluate(el => getComputedStyle(el).animationName), 'none');
    assert.equal(await plate.locator('.leader-detail').first().evaluate(el => getComputedStyle(el).animationName), 'none');
    assert.equal(await plate.getByText('Итог',{exact:true}).count(), 0);
    await plate.locator('.photo img').waitFor();
    assert.equal(await plate.locator('.photo img').evaluate(img => img.src.startsWith('blob:') && img.complete), true);
    if (right.length) assert.equal(await plate.locator('.photo > span:visible').textContent(), 'РС');

    const checkGeometry = async (width,height) => {
      await page.setViewportSize({width,height});
      const {rect,portrait,label,value,name,rows} = await plate.evaluate(el => {
        const bounds = node => node.getBoundingClientRect().toJSON();
        const font = node => Number.parseFloat(getComputedStyle(node).fontSize);
        const label = el.querySelector('.leader-stat > span');
        return {
          rect:bounds(el),portrait:bounds(el.querySelector('.photo')),label:font(label),
          value:font(el.querySelector('.leader-stat > strong')), name:bounds(el.querySelector('.name')),
          rows:[...el.querySelectorAll('.leader-stat')].map(bounds),
        };
      });
      assert.ok(rect.left > 0 && rect.right < width && rect.top > 0 && rect.bottom < height);
      assert.ok(name.top >= portrait.bottom && rows[0].top >= name.bottom && rows.at(-1).bottom <= rect.bottom);
      assert.ok(rows.every(row => row.left >= rect.left && row.right <= rect.right));
      if (width === 1920) {
        assert.equal(rect.width, 940);
        assert.equal(rect.height, 747);
        assert.equal(portrait.width, 216);
        assert.equal(portrait.height, 216);
        assert.equal(label, 30);
        assert.equal(value, 41);
      }
      return rect;
    };
    const full = await checkGeometry(1920,1080);
    if (mode === 'EXACT') {
      if (process.env.OBS_EVIDENCE) await plate.screenshot({path:process.env.OBS_EVIDENCE + '/attack-1920.png'});
      await checkGeometry(320,180);
      await checkGeometry(640,360);
      await checkGeometry(1280,480);
      await checkGeometry(1920,1080);
    }

    await page.clock.runFor(2200);
    assert.deepEqual(await names(), [zero.name,...right]);
    assert.deepEqual(await values(), ['0 / 0','—','1',right.length ? '2' : '—','4',right.length ? '0' : '—']);
    await page.clock.runFor(2000);
    assert.equal(await plate.locator('h2').textContent(), 'Лучшие в защите');
    assert.deepEqual(await labels(), ['Блоки','Перехваты','Кэллаханы']);
    assert.deepEqual(await values(), ['6','—','4','—','0','—']);
    assert.deepEqual(await names(), [defender.name]);
    const emptyState = mode === 'AUTO' ? 'Статистика недоступна' : 'Нет результативных действий';
    assert.equal(await plate.getByText(emptyState,{exact:true}).isVisible(), true);
    assert.equal(await plate.getByText('Итог',{exact:true}).count(), 0);
    assert.deepEqual(await checkGeometry(1920,1080), full);
    if (mode === 'EXACT' && process.env.OBS_EVIDENCE) {
      await plate.screenshot({path:process.env.OBS_EVIDENCE + '/defense-1920.png'});
      await checkGeometry(320,180);
      await plate.screenshot({path:process.env.OBS_EVIDENCE + '/defense-320.png'});
    }
    await page.clock.runFor(2000);
    assert.equal(await plate.isVisible(), false);
    assert.deepEqual(errors, []);
    await page.close();
    console.log(mode + ': canonical metrics, scheduled ties and expiry, legacy denominator, fallback, stable fit');
  }

  const denied = await context.newPage();
  await denied.goto(origin + '/obs-sources/infographics.html?matchId=' + match + '#key=' + 'x'.repeat(43));
  await denied.getByText('Ссылка недоступна').waitFor();
  assert.equal(await denied.locator('#infographics').isVisible(), false);
  console.log('Denied source renders no leader metrics');
} finally {
  await browser.close();
}
