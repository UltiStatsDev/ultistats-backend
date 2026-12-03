// Intercepted HTTPS responses with synthetic data. Use the served OBS entry modules and CSS.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {join, resolve} from 'node:path';
import {pathToFileURL} from 'node:url';
import {defaults} from '../../main/resources/static/obs/feed.mjs';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://event-log-311.invalid';
const staticRoot = resolve('src/main/resources/static');
const match = '10000000-0000-4000-8000-000000000001';
const other = '10000000-0000-4000-8000-000000000002';
const time = ms => new Date(Date.UTC(2026,0,1) + ms).toISOString();
const id = n => `00000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
const event = n => ({
  id:id(n), sequenceNumber:n, type:['GOAL','INTERCEPTION','BLOCK_FIELD','CALLAHAN'][n % 4],
  occurredAt:time(0), fromParticipantId:id(501), toParticipantId:id(502),
});
const fixture = (config = {}, matchId = match) => ({
  matchId, logRevision:1, serverNow:time(0), events:[event(1)], retractions:[], temporarySlots:[],
  config:{...defaults, maxRows:12, ttlSeconds:60, ...config},
  teams:[{teamId:match,teamName:'Кедр',score:0},{teamId:other,teamName:'Север',score:0}],
  participants:[
    {participantId:id(501),teamId:match,kind:'PLAYER',firstName:'Иван',lastName:'Ширин',number:7},
    {participantId:id(502),teamId:other,kind:'PLAYER',firstName:'Сергей',lastName:'Корнеев',number:12},
  ],
});
const browser = await chromium.launch({executablePath:'/usr/bin/chromium',args:['--disable-background-networking']});
const selector = '.feed-row:not(.leaving)';
try {
  console.log('Chromium:', browser.version());
  async function source(kind, initial, reducedMotion='no-preference') {
    const page = await browser.newPage({viewport:{width:960,height:540},reducedMotion});
    await page.addInitScript(() => {
      const animate = Element.prototype.animate;
      Element.prototype.animate = function (...args) {
        const animation = animate.apply(this,args);
        animation.pause();
        animation.currentTime = 0;
        return animation;
      };
    });
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const staff = kind.startsWith('staff');
    const auto = kind.endsWith('auto');
    const path = `/api/v1/obs/${staff ? 'previews' : 'sources'}/event-log/${auto ? 'auto' : match}`;
    let next = initial;
    await page.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url());
      if (url.origin !== origin) return route.abort();
      if (url.pathname === path) {
        assert.equal(request.method(),'GET');
        assert.equal(request.headers().authorization, staff ? undefined : `Bearer ${'a'.repeat(43)}`);
        if (next === false) return route.fulfill({status:503});
        return route.fulfill({json:auto ? {snapshot:next} : next});
      }
      if (url.pathname.startsWith('/api/')) {
        errors.push(`unexpected API request: ${url.pathname}`);
        return route.abort();
      }
      if (url.pathname === '/auth/staff-session.mjs') {
        // Synthetic captured staff helper. The actual staff-preview adapter and page still run.
        return route.fulfill({contentType:'text/javascript',body:`
          export function createStaffSession() {
            return {async bootstrap(permission){if(permission!=='OBS_ADMIN') throw Error()},
              capture(){return 1},isCurrent(value){return value===1}, subscribe(){return ()=>{}},
              protectedFetch(path,init){return fetch(path,init)},dispose(){}};
          }`});
      }
      const contentType = url.pathname.endsWith('.mjs') ? 'text/javascript' :
        url.pathname.endsWith('.css') ? 'text/css' : 'text/html';
      try {return await route.fulfill({body:await readFile(join(staticRoot,url.pathname)),contentType});}
      catch {return route.fulfill({status:404});}
    });
    const query = auto ? 'mode=auto' : `matchId=${match}`;
    const fragment = staff ? '' : `#key=${'a'.repeat(43)}`;
    await page.goto(`${origin}/${staff ? 'obs-preview' : 'obs-sources'}/event-log.html?${query}${fragment}`);
    await page.waitForFunction(() => document.querySelector('#feed').dataset.corner);
    assert.equal(await page.locator(selector).count(),0);
    const response = () => page.waitForResponse(r => new URL(r.url()).pathname===path,{timeout:5500});
    return {page, errors, async disconnect() {
      next = false;
      assert.equal((await response()).status(),503);
      // The next request confirms the first failure was handled and a retry was scheduled.
      assert.equal((await response()).status(),503);
      assert.equal(await page.locator('#status').textContent(),staff ? 'Журнал: переподключение…' : '');
    }, async update(snapshot, expected) {
      next = snapshot;
      await response();
      if (expected) {
        await page.waitForFunction(({selector, expected}) =>
          JSON.stringify([...document.querySelectorAll(selector)].map(node=>node.dataset.eventId))===JSON.stringify(expected),
          {selector,expected},{timeout:5500});
      }
    }};
  }

  const inspect = (page,n,kind='original') => page.locator(`.feed-row[data-event-id="${id(n)}"][data-kind="${kind}"]`);
  const measure = target => target.evaluate(node=>{
    const {x,y,width,height} = node.getBoundingClientRect();
    const style = getComputedStyle(node);
    return {x,y,width,height,opacity:Number(style.opacity)};
  });
  const timing = target => target.evaluate(node=>node.getAnimations().map(animation=>{
    const {duration,easing} = animation.effect.getTiming();
    return {duration,easing,property:Object.keys(animation.effect.getKeyframes()[0]).find(key=>['transform','opacity'].includes(key))};
  }));
  const seek = (page,ms) => page.evaluate(ms=>{
    for (const animation of document.getAnimations()) animation.currentTime=ms;
  },ms);
  const finish = async page=>{
    // A completed fade can start a separate gap-closing animation.
    for (let n=0;n<2;n++) {
      await page.evaluate(()=>document.getAnimations().forEach(animation=>animation.finish()));
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
    }
  };
  const enter = {duration:350,easing:'cubic-bezier(0.22, 0.75, 0.25, 1)',property:'transform'};
  const fade = {duration:300,easing:'linear',property:'opacity'};
  const exact = await source('exact',fixture());
  const page = exact.page;
  const original = fixture();
  const advance = (last, ms, patch={})=>({
    ...original, events:Array.from({length:last},(_,i)=>event(i+1)),serverNow:time(ms),logRevision:last, ...patch,
  });
  const cards = (...ns)=>ns.map(id);
  await exact.update(advance(6,1000),cards(6,5,4,3,2));
  assert.deepEqual(await timing(inspect(page,6)),[enter]);
  assert.ok((await measure(inspect(page,6))).x>=960,'entry starts to the right of the canvas');
  await finish(page);
  const fifth = await measure(inspect(page,2));
  assert.deepEqual([fifth.y,fifth.height,fifth.opacity],[256,50,1]);
  const mask = await page.locator('#feed').evaluate(node=>getComputedStyle(node).maskImage);
  assert.match(mask,/282px/);
  const evidence = process.env.OBS_EVIDENCE;
  if (evidence) await page.screenshot({path:join(evidence,'five-steady.png'),omitBackground:true});

  await exact.update(advance(7,2000),cards(7,6,5,4,3));
  assert.deepEqual(await timing(inspect(page,2)),[enter]);
  assert.deepEqual(await timing(inspect(page,6)),[enter]);
  await seek(page,35);
  const moved = await measure(inspect(page,2));
  assert.ok(moved.y>fifth.y && moved.y<346);
  assert.equal(await page.locator('#feed').evaluate(node=>getComputedStyle(node).maskImage),mask);
  if (evidence) await page.screenshot({path:join(evidence,'displacement.png'),omitBackground:true});
  const mid = await measure(inspect(page,6));
  await exact.update(advance(8,3000),cards(8,7,6,5,4));
  assert.ok(Math.abs((await measure(inspect(page,6))).y-mid.y)<1,'burst retarget starts from sampled position');
  await finish(page);
  assert.equal(await page.locator('.feed-row').count(),5);

  await exact.disconnect();
  await exact.update(advance(8,4000),cards(8,7,6,5,4));
  await page.waitForFunction(()=>!document.querySelector('#status').textContent);
  assert.equal(await page.evaluate(()=>document.getAnimations().length),0,'same revision does not replay existing rows');
  await exact.update(advance(7,4500));
  assert.deepEqual(await page.locator(selector).evaluateAll(rows=>rows.map(row=>row.dataset.eventId)),cards(8,7,6,5,4));

  // Reduce to two, stage a short TTL original, then cancel that row independently.
  await exact.update(advance(9,20000,{config:{...original.config,maxRows:2,ttlSeconds:4}}),cards(9,8));
  await finish(page);
  const cancellation = {event:event(9),cancelledAt:time(21100)};
  const keep = [1,2,3,4,5,6,7,8].map(event);
  await exact.update(advance(10,21100,{events:keep,retractions:[cancellation],config:{...original.config,maxRows:2,ttlSeconds:4}}),cards(9,9,8));
  assert.equal(await inspect(page,9,'cancellation').locator('.cancel-label').textContent(),'Отмена: Перехват');
  await finish(page);
  assert.equal((await measure(inspect(page,9,'cancellation'))).height,(await measure(inspect(page,9))).height);
  const positionBeforeExpiry = await measure(inspect(page,9));
  await exact.update(advance(11,24030,{events:[...keep,event(10)],retractions:[cancellation]}),cards(10,9,8));
  assert.deepEqual(await timing(inspect(page,9)),[fade]);
  assert.deepEqual(await timing(inspect(page,10)),[enter]);
  await seek(page,150);
  const halfway = await measure(inspect(page,9));
  assert.equal(halfway.y,positionBeforeExpiry.y,'fading row remains at its old y during a simultaneous entrance');
  assert.equal(halfway.x,positionBeforeExpiry.x);
  assert.ok(Math.abs(halfway.opacity-0.5)<0.01);
  if (evidence) await page.screenshot({path:join(evidence,'overlap.png'),omitBackground:true});
  await finish(page);
  assert.equal(await inspect(page,9).count(),0);
  assert.equal(await inspect(page,9,'cancellation').count(),1);
  assert.equal((await measure(inspect(page,8))).y,140,'expiry closes the reserved slot');
  assert.deepEqual(exact.errors,[]);
  await page.close();

  const auto = await source('auto',fixture({corner:'BOTTOM_LEFT',maxRows:2}));
  const next = {...fixture({corner:'BOTTOM_LEFT',maxRows:2}),logRevision:2,events:[event(1),event(2),event(3),event(4)]};
  await auto.update(next,cards(4,3));
  assert.deepEqual(await timing(inspect(auto.page,4)),[enter]);
  await finish(auto.page);
  await auto.update({...next,events:[...next.events,event(5)],logRevision:3},cards(5,4));
  assert.deepEqual(await timing(inspect(auto.page,3)),[enter]);
  await seek(auto.page,349);
  assert.ok((await measure(inspect(auto.page,3))).y>=540,'bottom exit clears the whole mask before removal');
  await finish(auto.page);
  await auto.page.emulateMedia({reducedMotion:'reduce'});
  await auto.update({...next,events:[...next.events,event(5),event(6)],logRevision:4},cards(6,5));
  assert.deepEqual(await timing(inspect(auto.page,6)),[]);
  assert.deepEqual(await measure(inspect(auto.page,5)).then(({x,y,height})=>[x,y,height]),[24,466,50]);
  await auto.update({...fixture({},other),events:[event(4)]},[]);
  await auto.update(null,[]);
  await auto.page.waitForFunction(()=>!document.querySelector('#feed').dataset.corner);
  assert.deepEqual(auto.errors,[]);
  await auto.page.close();

  const staff = await source('staff',fixture({corner:'TOP_LEFT'}));
  await staff.update(advance(2,1000,{config:{...original.config,corner:'TOP_LEFT'}}),cards(2));
  assert.deepEqual(await timing(inspect(staff.page,2)),[enter]);
  assert.ok((await measure(inspect(staff.page,2))).x>=960);
  await finish(staff.page);
  assert.equal((await measure(inspect(staff.page,2))).x,24);
  assert.deepEqual(staff.errors,[]);
  await staff.page.close();

  const legacy = fixture({ttlSeconds:20, teamColors:{[match]:'#00ff00',[other]:'#0000ff'}});
  const palette = {
    background:'#e0e1e2', text:'#bbbbbb', caption:'#aaaa00',
    teamAccents:{[match]:'#123456',[other]:'#ee7744'},
  };
  // The left actor belongs to the second canonical team, regardless of the event's teamId.
  const crossTeam = {...event(2),teamId:match,fromParticipantId:id(502),toParticipantId:id(501)};
  const missing = {...event(3),teamId:other,toParticipantId:id(903)};
  const looks = target => target.evaluate(node => ({
    background:getComputedStyle(node).backgroundColor,
    text:getComputedStyle(node).color,
    left:getComputedStyle(node.querySelector('.left')).borderLeftColor,
    right:getComputedStyle(node.querySelector('.right')).borderRightColor,
  }));
  const commonStyle = {background:'rgb(224, 225, 226)',text:'rgb(187, 187, 187)',
    left:'rgb(238, 119, 68)',right:'rgb(18, 52, 86)'};
  const legacyStyle = {background:'rgb(23, 32, 46)',text:'rgb(255, 255, 255)',
    left:'rgb(0, 0, 255)',right:'rgb(0, 255, 0)'};
  for (const kind of ['exact','auto','staff','staff-auto']) {
    const sourcePage = await source(kind, legacy);
    const page = sourcePage.page;
    const target = inspect(page,2);
    const active = {...legacy, logRevision:2, serverNow:time(1000), events:[event(1),crossTeam,missing], palette};
    await sourcePage.update(active,cards(3,2));
    assert.deepEqual(await looks(target),commonStyle,kind);
    const unresolved = inspect(page,3);
    assert.deepEqual(await looks(unresolved),{...commonStyle,left:commonStyle.right,right:'rgb(0, 0, 0)'},kind);
    assert.equal(await unresolved.locator('.right').textContent(),'Неизвестный игрок');
    await finish(page);
    const geometry = await measure(target);
    await target.evaluate(node => { window.observedRow = node; });
    const stillSame = () => target.evaluate(node => node === window.observedRow);
    const restyled = {...active,serverNow:time(2000),palette:{...palette,text:'#ababab'}};
    await sourcePage.update(restyled,cards(3,2));
    await page.waitForFunction(() => getComputedStyle(window.observedRow).color === 'rgb(171, 171, 171)');
    assert.deepEqual(await measure(target),geometry);
    assert.deepEqual(await timing(target),[]);
    assert.ok(await stillSame());
    await sourcePage.disconnect();
    await sourcePage.update({...active,serverNow:time(4500),palette:null},cards(3,2));
    await page.waitForFunction(() => !document.querySelector('#status').textContent);
    await page.waitForFunction(() => getComputedStyle(window.observedRow).color === 'rgb(255, 255, 255)');
    assert.deepEqual(await looks(target),legacyStyle,kind);
    assert.ok(await stillSame());
    assert.deepEqual(await timing(target),[]);

    const removed = {...active, logRevision:3, serverNow:time(5500), events:[event(1),missing],
      retractions:[{event:crossTeam,cancelledAt:time(5500)}]};
    await sourcePage.update(removed,cards(2,2,3));
    const cancelled = inspect(page,2,'cancellation');
    assert.deepEqual(await looks(cancelled),{...commonStyle,text:'rgb(121, 29, 50)'},kind);
    assert.equal(await cancelled.locator('.cancel-label').textContent(),'Отмена: Блок');
    assert.equal(await cancelled.evaluate(node => getComputedStyle(node,'::after').backgroundColor),'rgb(121, 29, 50)');
    await finish(page);
    if (evidence && kind==='exact') await page.screenshot({path:join(evidence,'shared-palette.png'),omitBackground:true});
    await sourcePage.update({...removed,serverNow:time(21400)},cards(2));
    await finish(page);
    assert.equal(await target.count(),0,'original expires at its existing deadline');
    assert.equal(await cancelled.count(),1,'cancellation keeps its independent deadline');
    await sourcePage.update({...removed,serverNow:time(26000)},[]);
    await finish(page);
    assert.equal(await cancelled.count(),0);
    assert.deepEqual(sourcePage.errors,[]);
    await page.close();
  }
  console.log('PASS shared and legacy colors, unknown affiliation, same rows and deadlines, cancellation and reconnect in EXACT, AUTO, staff EXACT and staff AUTO.');
  console.log('PASS EXACT entry, simultaneous shift, opaque fifth row, fixed displacement mask, burst, reconnect, stale revision and overlap; AUTO bottom exit, reduced motion and match change; protected staff preview.');
} finally {
  await browser.close();
}
