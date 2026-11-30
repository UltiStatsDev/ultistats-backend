import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://leader-motion.test';
const id = n => '00000000-0000-0000-0000-' + String(n).padStart(12, '0');
const epoch = Date.parse('2026-12-01T00:00:00Z');
const iso = ms => new Date(epoch+ms).toISOString();
const key = 'a'.repeat(43);
const staticRoot = process.env.OBS_STATIC_ROOT
  ? pathToFileURL(process.env.OBS_STATIC_ROOT + '/')
  : new URL('../../main/resources/static/', import.meta.url);
const match = id(1), path = '/api/v1/obs/sources/infographics/auto';
const url = origin + '/obs-sources/infographics.html?mode=auto#key=' + key;
const teams = [{teamId:id(2),name:'Север',roster:[]},{teamId:id(3),name:'Юг',roster:[]}];
const leader = (number, name) => ({participantId:id(500+number),number,name,ratingTenths:15,
  components:{ordinaryAccuratePasses:1,ordinaryPassAttempts:2,ratedGoals:0,assists:0,
    blocks:1,blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0}});
const ratings = teams.map(({teamId}, i) => ({teamId,state:'READY',
  attack:i ? [leader(3,'Юрий')] : [leader(1,'Анна'),leader(2,'Борис')], defense:i ? [] : [leader(4,'Вера')]}));
const cycle = (category, entry, pages) => ({category,enterStartedAt:iso(entry),
  startedAt:iso(entry+350),expiresAt:iso(entry+350+pages*2000),exitEndsAt:iso(entry+700+pages*2000)});
function showing(generation, entry) {
  const attack = cycle('attack',entry,2), defense = cycle('defense',entry+4700,1);
  return {generation:id(generation),startedAt:attack.startedAt,expiresAt:defense.expiresAt,pageSeconds:2,
    categoryCycles:[attack,defense],teams:ratings};
}

const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
try {
  const context = await browser.newContext({viewport:{width:960,height:540}});
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  let server = 0, presentation = showing(10,100), outgoing, matchId = match, available = true, reads = 0;
  await context.route('**/*', async route => {
    const request = route.request();
    const {origin: host,pathname} = new URL(request.url());
    if (host !== origin) return route.abort();
    if (pathname === '/obs-sources/infographics.html' || /^\/obs\/[a-z-]+\.(css|mjs)$/.test(pathname)) {
      const type = pathname.endsWith('.mjs') ? 'text/javascript' : pathname.endsWith('.css') ? 'text/css' : 'text/html';
      return route.fulfill({contentType:type,body:readFileSync(new URL(pathname.slice(1),staticRoot))});
    }
    if (pathname !== path) return route.abort();
    assert.equal(request.headers().authorization,'Bearer ' + key);
    reads++;
    if (!available) return route.fulfill({status:503});
    return route.fulfill({json:{snapshot:{matchId,serverNow:iso(server),presentationRevision:'revision',
      status:'IN_PROGRESS',phase:{kind:'HIDDEN',startedAt:null},teams,
      settings:{rosterPageSeconds:8,pointPageSeconds:8,leaderPageSeconds:2},
      leaderPresentation:presentation,rosterExit:outgoing}}});
  });

  await page.clock.install({time:epoch - 100});
  await page.clock.pauseAt(epoch);
  const plate = page.locator('#infographics');
  const motion = (phase, category) =>
    page.locator(`#infographics[data-leader-motion="${phase}"][data-category="${category}"]`);
  const animation = () => plate.evaluate(element => {
    const running = element.getAnimations().find(item => item.effect.getKeyframes().some(frame => frame.transform));
    return running && {id:running.id,timing:running.effect.getTiming(),frames:running.effect.getKeyframes()};
  });
  const pollAfter = async ms => {
    const response = page.waitForResponse(response => new URL(response.url()).pathname === path, {timeout:3000});
    await page.clock.runFor(ms);
    await response;
  };
  await page.goto(url,{waitUntil:'networkidle'});
  assert.equal(await plate.isHidden(),true);
  await page.clock.runFor(105);
  await motion('entering','attack').waitFor({state:'attached',timeout:2000});
  const entry = await animation();
  assert.equal(entry.timing.duration,350);
  assert.equal(entry.timing.easing,'cubic-bezier(0.22, 0.75, 0.25, 1)');
  await plate.evaluate(element => { element.getAnimations()[0].currentTime = 0; });
  const bottomStart = await plate.boundingBox();
  assert.ok(bottomStart.y >= 540,bottomStart.y);
  await page.clock.runFor(350);
  await motion('reading','attack').waitFor();
  const center = await plate.boundingBox();
  assert.ok(Math.abs(center.y + center.height/2 - 270) < 1);
  assert.match(await plate.innerText(),/Анна.*Юрий/s);
  await page.clock.runFor(2000);
  assert.match(await plate.innerText(),/Борис.*Юрий/s);
  await page.clock.runFor(2000);
  await motion('exiting','attack').waitFor({state:'attached'});
  assert.equal(await motion('entering','defense').count(),0);
  await page.clock.runFor(350);
  await motion('entering','defense').waitFor({state:'attached'});
  assert.match(await plate.innerText(),/Вера/);
  assert.equal((await animation()).timing.duration,350);

  server = 5200;
  await page.reload({waitUntil:'networkidle'});
  await motion('reading','defense').waitFor();
  assert.equal(await animation(),undefined);
  assert.match(await plate.innerText(),/Вера/);
  await page.clock.runFor(2000);
  await motion('exiting','defense').waitFor({state:'attached'});
  await page.clock.runFor(350);
  assert.equal(await plate.isHidden(),true);
  await page.clock.runFor(200);
  const idleReads = reads;
  await page.clock.runFor(450);
  assert.equal(reads,idleReads);

  server = 10000;
  presentation = showing(11,10000);
  await page.reload({waitUntil:'networkidle'});
  await motion('entering','attack').waitFor({state:'attached'});
  const interruptedAt = await plate.evaluate(element => {
    const enter = element.getAnimations()[0];
    enter.pause();
    enter.currentTime = 90;
    return getComputedStyle(element).transform;
  });
  presentation = null;
  outgoing = {generation:id(11),kind:'LEADERS',category:'attack',startsAt:iso(10130),endsAt:iso(10480)};
  server = 10130;
  await pollAfter(180);
  await motion('exiting','attack').waitFor({state:'attached'});
  assert.equal((await animation()).frames[0].transform,interruptedAt);
  await plate.evaluate(element => { element.getAnimations()[0].id = 'original-exit'; });
  await pollAfter(175);
  assert.equal((await animation()).id,'original-exit');
  server = 10390;
  await page.reload({waitUntil:'networkidle'});
  assert.equal(await plate.isHidden(),true);
  await page.clock.runFor(5000);
  assert.equal(await plate.isHidden(),true);

  outgoing = undefined;
  server = 20000;
  presentation = showing(12,20000);
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.reload({waitUntil:'networkidle'});
  await motion('entering','attack').waitFor();
  assert.equal(await animation(),undefined);
  assert.match(await plate.innerText(),/Анна/);
  available = false;
  await pollAfter(180);
  await page.getByText('Инфографика: переподключение…').waitFor();
  assert.equal(await plate.isHidden(),true);
  available = true;
  server = 20550;
  await pollAfter(1000);
  await motion('reading','attack').waitFor();
  matchId = id(99);
  presentation = null;
  await pollAfter(180);
  await page.waitForFunction(() => document.getElementById('infographics').hidden);
  assert.deepEqual(errors,[]);
  console.log('Leader browser lifecycle passed: category timing, mounted reversal, reconnect, AUTO match switch and reduced motion');
} finally {
  await browser.close();
}
