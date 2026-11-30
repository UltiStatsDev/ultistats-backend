// Unmodified application routes, an owned synthetic match, and the real staff control.
import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
const {origin,match,urls,cookies,staff,evidence,playwright,launcher} = JSON.parse(readFileSync(0,'utf8'));
const {chromium} = await import(pathToFileURL(playwright).href);
const browser = await chromium.launch({executablePath:launcher,headless:true});
const commandPath = '/api/v1/obs/infographics/presentations';
const results = [];
const selector = '#infographics';
const control = '[data-show="ROSTER"]';

function sample() {
  window.rosterSamples = [];
  function frame() {
    const panel = document.querySelector('#infographics');
    if (panel && !panel.hidden && panel.dataset.rosterMotion) {
      const transform = getComputedStyle(panel).transform;
      window.rosterSamples.push({
        generation:panel.dataset.rosterGeneration, phase:panel.dataset.rosterMotion, now:performance.now(),
        offset:transform === 'none' ? 0 : new DOMMatrix(transform).m42,
        card:panel.querySelector('.person')?.dataset.participantId,
        hasAnimation:panel.getAnimations().length > 0,
      });
    }
  }
  // The technical run keeps several protected tabs open, including background tabs.
  setInterval(frame,16);
}

async function phase(page, generation, name) {
  try {
    await page.locator(`${selector}[data-roster-generation="${generation}"][data-roster-motion="${name}"]`).waitFor({timeout:8000});
  } catch (failure) {
    const view = await page.evaluate(() => ({
      source:location.pathname+location.search,
      status:document.querySelector('#status').textContent,
      motion:document.querySelector('#infographics').dataset.rosterMotion,
      frames:window.rosterSamples?.length,
    }));
    throw Error(JSON.stringify(view),{cause:failure});
  }
}
function samples(page, generation) {
  return page.evaluate(generation=>window.rosterSamples.filter(s=>s.generation===generation),generation);
}
async function show(admin) {
  const ack = admin.waitForResponse(r=>new URL(r.url()).pathname===commandPath && r.request().method()==='POST');
  await admin.locator(control).click();
  const response = await ack;
  assert.equal(response.status(),200);
  const exact = (await admin.locator('#links-mode').inputValue()) === 'exact';
  const readback = await admin.request.get(`${origin}/api/v1/obs/infographics/leaders/${exact ? match : 'auto'}`,{headers:staff});
  assert.equal(readback.status(),200);
  const data = await readback.json();
  const receipt = (exact ? data : data.snapshot).presentation.activePresentation;
  assert.equal(receipt.kind,'ROSTER');
  assert.equal(Date.parse(receipt.startedAt)-Date.parse(receipt.enterStartedAt),350);
  return receipt;
}
function range(frames, name) { return frames.filter(f=>f.phase===name); }

try {
  const normal = await browser.newContext({viewport:{width:1280,height:720}});
  const reduced = await browser.newContext({reducedMotion:'reduce'});
  const operator = await browser.newContext();
  for (const context of [normal,reduced,operator]) await context.addInitScript(sample);
  await operator.addCookies(Object.entries(cookies).map(([name,value])=>({name,value,url:origin,secure:true})));
  const exact = await normal.newPage(), auto = await normal.newPage(), accessible = await reduced.newPage();
  const admin = await operator.newPage(), preview = await operator.newPage();
  const errors = [];
  for (const page of [exact,auto,accessible,admin,preview]) page.on('pageerror',error=>errors.push(error.message));
  const received = (page,path) => page.waitForResponse(response=>new URL(response.url()).pathname===path && response.status()===200);
  const source = '/api/v1/obs/sources/infographics/';
  const previews = '/api/v1/obs/previews/infographics/';
  const watches = [received(exact,source+match),received(auto,source+'auto'),received(accessible,source+match),received(preview,previews+match)];
  await Promise.all([exact.goto(urls.exact), auto.goto(urls.auto), accessible.goto(urls.exact),
    admin.goto(origin+'/obs-admin.html'), preview.goto(`${origin}/obs-preview/infographics.html?matchId=${match}`), ...watches]);
  await admin.selectOption('#links-mode','exact');
  await admin.fill('#links-match',match);
  await admin.click('#links-open');

  const {generation} = await show(admin);
  await Promise.all([exact,preview,accessible].map(page=>phase(page,generation,'reading')));
  const initial = (await samples(exact,generation)).at(-1).card;
  await exact.waitForFunction(initial=>document.querySelector('#infographics .person').dataset.participantId!==initial,initial);
  await exact.screenshot({path:`${evidence}/roster-reading.png`});
  await Promise.all([exact,preview].map(page=>phase(page,generation,'exiting')));
  await exact.locator(selector).waitFor({state:'hidden'});
  for (const [surface,view] of [['EXACT',exact],['preview',preview]]) {
    const frames = await samples(view,generation);
    const entering = range(frames,'entering'), reading = range(frames,'reading'), exiting = range(frames,'exiting');
    const positions = phase => [phase.length,phase[0]?.offset,phase.at(-1)?.offset];
    const trace = JSON.stringify({surface,entry:positions(entering),reading:positions(reading),exit:positions(exiting)});
    assert.ok(entering.length>2 && entering[0].offset > entering.at(-1).offset,trace);
    assert.ok(reading.length && exiting.length>2 && exiting.at(-1).offset > exiting[0].offset,trace);
    assert.equal(new Set(exiting.map(f=>f.card)).size,1);
    assert.ok(Math.abs(exiting[0].now-reading[0].now-4000)<110);
    assert.ok(Math.abs(exiting.at(-1).now-exiting[0].now-350)<110);
  }
  assert.ok((await samples(accessible,generation)).every(f=>!f.hasAnimation && f.offset===0 && f.phase!=='exiting'));
  results.push('EXACT and captured preview complete two configured pages after entry and exit with the original last page. Reduced motion keeps reading without motion.');

  const interrupted = await show(admin);
  await exact.bringToFront();
  await exact.waitForFunction(generation=>window.rosterSamples.some(s=>s.generation===generation && s.phase==='entering'),
    interrupted.generation,{polling:10});
  const hideResponse = admin.waitForResponse(r=>new URL(r.url()).pathname===`${commandPath}/${interrupted.generation}` && r.request().method()==='DELETE');
  assert.equal(await admin.locator('#air-hide').isEnabled(),true);
  await admin.locator('#air-hide').dispatchEvent('click');
  assert.equal((await hideResponse).status(),204);
  const duplicate = await operator.request.delete(`${origin}${commandPath}/${interrupted.generation}`,{headers:staff});
  assert.equal(duplicate.status(),204);
  await exact.locator(selector).waitFor({state:'hidden'});
  const reversed = await samples(exact,interrupted.generation);
  const returnFrames = range(reversed,'exiting');
  const interruption = JSON.stringify({
    phases:[...new Set(reversed.map(f=>f.phase))],
    positions:returnFrames.map(f=>Math.round(f.offset)),
  });
  assert.ok(returnFrames.length>1 && returnFrames[0].offset>0 && returnFrames.at(-1).offset>returnFrames[0].offset,interruption);
  assert.equal(range(reversed,'reading').length,0);
  await exact.reload();
  await exact.waitForTimeout(1250);
  assert.equal((await samples(exact,interrupted.generation)).length,0);
  results.push('Operator stops during entry, duplicate stop keeps the exit, and a reloaded source does not replay the interrupted panel.');

  await admin.selectOption('#links-mode','auto');
  await Promise.all([received(preview,previews+'auto'),preview.goto(`${origin}/obs-preview/infographics.html?mode=auto`)]);
  const prior = await show(admin);
  await phase(auto,prior.generation,'reading');
  const replacement = await show(admin);
  assert.ok(Date.parse(replacement.enterStartedAt) > Date.now());
  await Promise.all([auto,preview].map(page=>phase(page,replacement.generation,'reading')));
  const oldFrames = range(await samples(auto,prior.generation),'exiting');
  const newFrames = range(await samples(auto,replacement.generation),'entering');
  assert.ok(oldFrames.length && newFrames.length && oldFrames.at(-1).now < newFrames[0].now);
  assert.equal((await samples(exact,replacement.generation)).length,0);
  await auto.reload();
  await phase(auto,replacement.generation,'reading');
  assert.equal(range(await samples(auto,replacement.generation),'entering').length,0);
  assert.deepEqual(errors,[]);
  results.push('AUTO and its preview serialize a replacement, EXACT remains isolated, and reconnection joins the current reading epoch.');
} finally {
  await browser.close();
}
writeFileSync(`${evidence}/roster-browser-results.json`,JSON.stringify({results},null,2));
console.log(results.join('\n'));
