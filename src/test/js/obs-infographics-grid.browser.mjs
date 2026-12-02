// Uses the actual protected Browser Source assets, with synthetic routed responses.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const {chromium} = process.env.OBS_PLAYWRIGHT
  ? await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href)
  : await import('playwright');
const assetRoot = new URL('../../main/resources/static/', import.meta.url);
const cache = new Map();
const mime = {'.html':'text/html','.mjs':'text/javascript','.css':'text/css'};
const epoch = Date.parse('2026-11-30T10:00:00Z');
const iso = ms => new Date(epoch+ms).toISOString();
const id = n => `795cb927-0000-4000-8000-${String(n).padStart(12,'0')}`;
const fakeToken = 'A'.repeat(43);
const exact = `https://obs.test/obs-sources/infographics.html?matchId=${id(1)}#key=${fakeToken}`;
const auto = `https://obs.test/obs-sources/infographics.html?mode=auto#key=${fakeToken}`;
const preview = `https://obs.test/obs-preview/infographics.html?matchId=${id(1)}`;
const previewAuto = 'https://obs.test/obs-preview/infographics.html?mode=auto';
const palette = {
  background:'#1B3028',text:'#FCF8EA',caption:'#D1DBCB',
  teamAccents:{[id(3)]:'#E3A97A',[id(2)]:'#A3CA84'},
};
const fixture = (lineup = false) => {
  const teams = [12,2].map((count,side) => ({teamId:id(2+side),name:side ? 'Юг' : 'Север',
    roster:Array.from({length:count},(_,i)=>({participantId:id(100+side*20+i),
      name:`Игрок ${i+1}`,number:i+1,photoUrl:null}))}));
  teams[0].places = [
    ...teams[0].roster.slice(0,10),
    {participantId:id(300),name:'Игрок неизвестен',number:null,photoUrl:null,temporary:true},
  ];
  teams[1].places = teams[1].roster.slice(0,1);
  const phase = {kind:lineup ? 'LINEUP' : 'ROSTER',startedAt:iso(350),scheduled:true,pageSeconds:2};
  if (lineup) Object.assign(phase,{lineupStartedAt:iso(350),pointId:id(501),lineupRevision:1,anchorKind:'CONFIRMED'});
  return {matchId:id(1),serverNow:iso(0),presentationRevision:'fixture',status:'IN_PROGRESS',phase,teams,
    settings:{rosterPageSeconds:2,pointPageSeconds:2,leaderPageSeconds:5},
    playerPresentation:{kind:lineup ? 'POINT' : 'ROSTER',origin:lineup ? 'AUTO' : 'MANUAL',matchId:id(1),
      generation:id(400),enterStartedAt:iso(0),startedAt:iso(350),expiresAt:iso(lineup ? 5350 : 4350),pageSeconds:2}};
};
const previewSession = `export function createStaffSession() {
  return {bootstrap:async role=>{if (role !== 'OBS_ADMIN') throw Error(role);},
    capture:()=>null,isCurrent:()=>true,subscribe:()=>()=>{},
    protectedFetch:(path,init)=>fetch(path,init),dispose(){}};
}
export const BROWSER_AUTH_PROTOCOL = 'fixture';`;

const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
const activeGrid = '.team-grid:not([aria-hidden])';
const panel = '#infographics';
const errors = [];
async function serve(page,url,value) {
  const parsed = new URL(url);
  const isPreview = parsed.pathname.startsWith('/obs-preview/');
  const isAuto = parsed.searchParams.has('mode');
  page.on('pageerror',error=>errors.push(error.message));
  await page.route('https://obs.test/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (path.startsWith('/api/v1/obs/')) {
      assert.equal(path,`/api/v1/obs/${isPreview ? 'previews' : 'sources'}/infographics/${isAuto ? 'auto' : id(1)}`);
      assert.equal(request.headers().authorization,isPreview ? undefined : 'Bearer '+fakeToken);
      return route.fulfill({json:isAuto ? {snapshot:value} : value});
    }
    if (path === '/staff-auth-v1.mjs') return route.fulfill({contentType:'text/javascript',body:previewSession});
    const extension = path.slice(path.lastIndexOf('.'));
    if (!mime[extension]) return route.abort();
    if (!cache.has(path)) {
      const content = process.env.OBS_JAR
        ? execFileSync('unzip',['-p',process.env.OBS_JAR,'BOOT-INF/classes/static'+path])
        : readFileSync(new URL(path.slice(1),assetRoot));
      cache.set(path,content);
    }
    return route.fulfill({contentType:mime[extension],body:cache.get(path)});
  });
  await page.clock.install({time:epoch});
  await page.clock.pauseAt(epoch+1000);
}
try {
  for (const {url, lineup, reducedMotion, single} of [
    {url:exact,lineup:false}, {url:auto,lineup:true}, {url:auto,lineup:true,single:true},
    {url:preview,lineup:false,reducedMotion:'reduce'}, {url:previewAuto,lineup:true},
  ]) {
    const page = await browser.newPage({viewport:{width:1920,height:1080},reducedMotion});
    const value = fixture(lineup);
    if (single) value.teams[0].places.length = 7;
    await serve(page,url,value);
    const counts = () => page.locator(activeGrid).evaluateAll(grids=>grids.map(grid=>grid.children.length));
    const mode = phase => page.locator(`${panel}[data-roster-motion=${phase}]`).waitFor();
    const colors = () => page.locator(panel).evaluate(element=>{
      const style = (selector, property) => getComputedStyle(element.querySelector(selector))[property];
      return {
        background:getComputedStyle(element).backgroundColor,
        text:style('h2','color'),
        name:style('.name','color'),
        caption:style('.team-strip p','color'),
        accents:[...element.querySelectorAll('.team-side')].map(side=>getComputedStyle(side).borderTopColor),
      };
    });
    const shared = {
      background:'rgb(27, 48, 40)',text:'rgb(252, 248, 234)',name:'rgb(252, 248, 234)',
      caption:'rgb(209, 219, 203)',accents:['rgb(163, 202, 132)','rgb(227, 169, 122)'],
    };
    const legacy = {
      background:'rgb(20, 30, 48)',text:'rgb(241, 244, 251)',name:'rgb(241, 244, 251)',
      caption:'rgb(167, 181, 202)',accents:['rgb(83, 199, 237)','rgb(212, 184, 255)'],
    };
    const sharedRoot = page.locator(`${panel}[style*="--infographic-background"]`);
    const rememberMotion = selector => page.locator(selector).evaluateAll(nodes=>{
      window.motionNodes = nodes;
      window.motionAnimations = nodes.flatMap(node=>node.getAnimations());
      window.motionStarts = window.motionAnimations.map(animation=>animation.startTime);
    });
    const sameMotion = selector => page.locator(selector).evaluateAll(nodes=>{
      const animations = nodes.flatMap(node=>node.getAnimations());
      return nodes.length === window.motionNodes.length && nodes.every((node,i)=>node===window.motionNodes[i]) &&
        animations.length === window.motionAnimations.length &&
        animations.every((animation,i)=>animation===window.motionAnimations[i] && animation.startTime===window.motionStarts[i]);
    });
    await page.goto(url);
    await mode('entering');
    assert.deepEqual(await counts(),single ? [7,1] : lineup ? [10,1] : [10,2]);
    assert.deepEqual(await colors(),legacy);
    assert.equal(await page.locator('.team-grid[aria-hidden=true]').count(),0);
    const entering = `${panel}, ${activeGrid}`;
    await rememberMotion(entering);
    value.palette = palette;
    await page.clock.runFor(175);
    await sharedRoot.waitFor({state:'attached',timeout:4000});
    await mode('entering');
    assert.ok(await sameMotion(entering));
    assert.deepEqual(await colors(),shared);
    await page.clock.runFor(175);
    await mode('reading');
    assert.equal(await page.locator(panel+' h2').textContent(),lineup ? 'Состав розыгрыша' : 'Ростер команд');
    const bounds = await page.locator(panel).boundingBox();
    assert.deepEqual(bounds,{x:120,y:468,width:1680,height:558});
    if (process.env.OBS_EVIDENCE && (url===exact || url===auto && !single)) {
      await page.screenshot({path:`${process.env.OBS_EVIDENCE}/${lineup ? 'lineup' : 'roster'}-1920.png`});
    }
    if (single) {
      const firstGrid = page.locator(activeGrid).first();
      await firstGrid.evaluate(grid=>window.initialGrid=grid);
      await page.clock.runFor(4999);
      assert.deepEqual(await counts(),[7,1]);
      assert.ok(await firstGrid.evaluate(grid=>window.initialGrid===grid && grid.getAnimations().length===0));
      await page.clock.runFor(351);
      assert.equal(await page.locator(panel).isHidden(),true);
      await page.close();
      continue;
    }
    const firstPhotos = await page.locator(activeGrid).first().locator('.photo').evaluateAll(photos=>photos.map(photo=>{
      const {height,y} = photo.getBoundingClientRect(); return {height,y};
    }));
    assert.deepEqual(firstPhotos.map(photo=>Math.round(photo.height)),Array(10).fill(136));
    assert.deepEqual(Object.values(Object.groupBy(firstPhotos,photo=>photo.y)).map(row=>row.length),[5,5]);
    await page.evaluate(()=>{
      window.gridHeader = document.querySelector('.team-strip');
      window.heldGrid = document.querySelector('.team-side + .team-side .team-grid');
    });
    await page.clock.runFor(1999);
    assert.deepEqual(await counts(),lineup ? [10,1] : [10,2]);
    await page.clock.runFor(1);
    assert.deepEqual(await counts(),lineup ? [1,1] : [2,2]);
    assert.equal(await page.locator('.team-grid[aria-hidden=true]').count(),reducedMotion ? 0 : 1);
    if (!reducedMotion) {
      const slides = await page.locator('.team-grid').evaluateAll(grids=>grids.flatMap(grid=>grid.getAnimations().map(animation=>({
        duration:animation.effect.getTiming().duration,keyframes:animation.effect.getKeyframes().map(frame=>frame.transform),
      }))));
      assert.deepEqual(slides,[
        {duration:350,keyframes:['translateY(0%)','translateY(-100%)']},
        {duration:350,keyframes:['translateY(100%)','translateY(0%)']},
      ]);
    }
    await rememberMotion('.team-grid');
    delete value.palette;
    await page.clock.runFor(175);
    await sharedRoot.waitFor({state:'detached',timeout:4000});
    assert.deepEqual(await colors(),legacy);
    assert.ok(await sameMotion('.team-grid'));
    await page.clock.runFor(175);
    assert.equal(await page.locator('.team-grid[aria-hidden=true]').count(),0);
    assert.equal(await page.locator('.team-grid').evaluateAll(grids=>grids.flatMap(grid=>grid.getAnimations()).length),0);
    assert.deepEqual(await page.locator(panel).boundingBox(),bounds);
    assert.ok(await page.evaluate(()=>window.gridHeader===document.querySelector('.team-strip') &&
      window.heldGrid===document.querySelector('.team-side + .team-side .team-grid')));
    if (lineup) {
      const chosen = page.locator(`[data-participant-id="${id(300)}"]`);
      assert.equal(await chosen.locator('.name').textContent(),'Игрок неизвестен');
      assert.equal(await chosen.locator('.photo').textContent(),'?');
      assert.equal(await chosen.locator('.number').count(),0);
    }
    value.serverNow=iso(2750);
    value.palette = palette;
    value.teams.reverse();
    await page.reload();
    await mode('reading');
    assert.deepEqual(await counts(),lineup ? [1,1] : [2,2]);
    assert.deepEqual(await colors(),{...shared,accents:shared.accents.toReversed()});
    assert.equal(await page.locator('.team-grid[aria-hidden=true]').count(),0);
    await page.setViewportSize({width:320,height:180});
    const small = await page.locator(panel).boundingBox();
    assert.ok(small.x >= 0 && small.y >= 0 && small.x+small.width <= 320 && small.y+small.height <= 180);
    const remaining = Date.parse(value.playerPresentation.expiresAt)-Date.parse(value.serverNow);
    await page.clock.runFor(remaining-1);
    await mode('reading');
    await page.clock.runFor(351);
    assert.equal(await page.locator(panel).isHidden(),true);
    await page.close();
  }
  for (const lineup of [false,true]) for (const grid of ['1x5','2x5','1x7','2x7']) {
    const [rows,columns] = grid.split('x').map(Number);
    const capacity = rows*columns;
    const value = fixture(lineup);
    for (let n=13;n<=16;n++) value.teams[0].roster.push({participantId:id(100+n),name:`Игрок ${n}`,number:n,photoUrl:null});
    const teamSize = lineup && rows===1 ? columns : 16;
    value.teams[0].places = [...value.teams[0].roster.slice(0,teamSize-1),
      {participantId:id(300),name:'Игрок неизвестен',number:null,photoUrl:null,temporary:true}];
    Object.assign(value.playerPresentation,{grid,expiresAt:iso(350+(lineup ? 5000 : 2000*Math.ceil(16/capacity)))});
    value.previewGrids = {roster:grid,point:grid};
    for (const url of [lineup ? auto : exact, (lineup ? previewAuto : preview)+`&view=${lineup ? 'lineup' : 'roster'}`]) {
      const page = await browser.newPage({viewport:{width:1920,height:1080}});
      page.setDefaultTimeout(5000);
      await serve(page,url,value);
      try {
        await page.goto(url);
        const layout = page.locator(`${panel}[data-player-grid="${grid}"]`);
        await layout.waitFor();
        const players = page.locator(activeGrid).first().locator('.person');
        assert.equal(await players.count(),Math.min(teamSize,capacity));
        const geometry = await players.evaluateAll(cards => cards.map(({offsetTop,offsetWidth})=>[offsetTop,offsetWidth]));
        assert.deepEqual(Object.values(Object.groupBy(geometry,([top])=>top)).map(row=>row.length),
          rows===1 ? [columns] : [columns,columns]);
        assert.equal(await page.locator(activeGrid).last().locator('.person').count(),lineup ? 1 : 2);
        if (lineup && rows===1) {
          assert.equal(await players.last().locator('.name').textContent(),'Игрок неизвестен');
          assert.equal(await players.last().locator('.photo').textContent(),'?');
        }
      } finally {await page.close();}
    }
  }
  assert.deepEqual(errors,[]);
} finally {
  await browser.close();
}
console.log('All four roster and lineup grids, protected EXACT/AUTO and staff views, legacy sizes, TEMP, palette and motion verified.');
