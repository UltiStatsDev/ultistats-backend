import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://leader-page-motion.test';
const id = n => '00000000-0000-0000-0000-' + String(n).padStart(12,'0');
const epoch = Date.parse('2026-12-01T00:00:00Z');
const iso = ms => new Date(epoch + ms).toISOString();
const key = 'a'.repeat(43);
const match = id(1);
const source = '/api/v1/obs/sources/infographics/';
const preview = '/api/v1/obs/previews/infographics/';
const font = '/obs/Manrope-Variable.woff2';
const root = new URL('../../main/resources/static/',import.meta.url);
const teams = [{teamId:id(2),name:'Север',roster:[]},{teamId:id(3),name:'Юг',roster:[]}];
const palette = {
  background:'#1B3028',text:'#FCF8EA',caption:'#D1DBCB',
  teamAccents:{[id(3)]:'#E3A97A',[id(2)]:'#A3CA84'},
};
const player = (number,name,passes,attempts) => ({participantId:id(10+number),name,number,ratingTenths:15,
  components:{ordinaryAccuratePasses:passes,ordinaryPassAttempts:attempts,ratedGoals:1,assists:0,
    blocks:0,blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0}});
const ratings = teams.map(({teamId},side) => ({teamId,state:'READY',
  attack:side ? [player(3,'Юрий',5,null)] : [player(1,'Анна',12,19),player(2,'Борис',15,29)],
  defense:side ? [] : [player(4,'Вера',0,0)],
}));
const cycle = (category,entry,pages) => ({category,enterStartedAt:iso(entry),startedAt:iso(entry+350),
  expiresAt:iso(entry+350+pages*2000),exitEndsAt:iso(entry+700+pages*2000)});
const attack = cycle('attack',0,2), defense = cycle('defense',4700,1);
const scheduled = {generation:id(100),startedAt:attack.startedAt,expiresAt:defense.expiresAt,
  categoryCycles:[attack,defense],pageSeconds:2,teams:ratings};
const staffSession = `
export function createStaffSession() {
  const binding = {};
  return {
    bootstrap: async permission => {if (permission !== 'OBS_ADMIN') throw Error('unexpected permission');},
    capture: () => binding, isCurrent: value => value === binding, subscribe: () => () => {},
    protectedFetch: (url, options) => fetch(url,{...options,headers:{'x-staff-fixture':'OBS_ADMIN'}}),
    dispose: () => {},
  };
}`;
const cases = [
  ['EXACT','/obs-sources/infographics.html?matchId='+match+'#key='+key,source+match],
  ['AUTO','/obs-sources/infographics.html?mode=auto#key='+key,source+'auto'],
  ['staff','/obs-preview/infographics.html?matchId='+match,preview+match],
];

const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
try {
  for (const [mode,url,expectedPath] of cases) {
    const context = await browser.newContext({viewport:{width:1920,height:1080}});
    const page = await context.newPage();
    page.setDefaultTimeout(4000);
    const errors = [];
    page.on('pageerror',error => errors.push(error.message));
    let server = 350, presentation = scheduled, outgoing, available = true, fontReads = 0, reads = 0;
    let activePalette, visualTeams = teams;
    await context.route('**/*',route => {
      const request = route.request();
      const {origin:host,pathname} = new URL(request.url());
      if (host !== origin) return route.abort();
      if (pathname === '/auth/staff-session.mjs') {
        return route.fulfill({contentType:'text/javascript',body:staffSession});
      }
      if (/^\/obs-(sources|preview)\/infographics\.html$|^\/obs\/[a-z-]+\.(mjs|css)$/.test(pathname) || pathname === font) {
        const contentType = pathname === font ? 'font/woff2' : pathname.endsWith('.css') ? 'text/css'
          : pathname.endsWith('.mjs') ? 'text/javascript' : 'text/html';
        if (pathname === font) fontReads++;
        return route.fulfill({contentType,body:readFileSync(new URL(pathname.slice(1),root))});
      }
      if (pathname !== expectedPath) return route.abort();
      assert.equal(request.headers().authorization,mode === 'staff' ? undefined : 'Bearer '+key);
      assert.equal(request.headers()['x-staff-fixture'],mode === 'staff' ? 'OBS_ADMIN' : undefined);
      reads++;
      if (!available) return route.fulfill({status:503});
      const snapshot = {matchId:match,serverNow:iso(server),presentationRevision:'leader-page-fixture',
        status:'IN_PROGRESS',phase:{kind:'HIDDEN',startedAt:null},teams:visualTeams,palette:activePalette,
        settings:{rosterPageSeconds:8,pointPageSeconds:8,leaderPageSeconds:2},
        leaderPresentation:presentation,rosterExit:outgoing};
      return route.fulfill({json:mode === 'AUTO' ? {snapshot} : snapshot});
    });

    await page.clock.install({time:epoch-100});
    await page.clock.pauseAt(epoch);
    const plate = page.locator('#infographics');
    const reading = page.locator('[data-leader-motion=reading][data-category=attack]');
    const names = () => plate.locator('.leader-detail:not([aria-hidden]) .name').allTextContents();
    const digits = () => plate.locator('.leader-symbol').allTextContents();
    const open = async () => {
      if (page.url() === 'about:blank') await page.goto(origin+url);
      else await page.reload();
      await reading.waitFor({timeout:4000});
    };
    const geometry = () => plate.evaluate(element => {
      const rect = node => node.getBoundingClientRect().toJSON();
      const home = element.querySelector('.leader-value');
      const away = element.querySelector('.team-side + .team-side .leader-detail');
      const font = node => {
        const style = getComputedStyle(node);
        return [style.fontFamily,style.fontSize,style.fontWeight];
      };
      return {plate:rect(element),title:rect(element.querySelector('h2')),
        labels:[...element.querySelectorAll('.leader-stat > span')].map(rect),
        teams:[...element.querySelectorAll('h3')].map(rect),
        separator:rect(home.querySelector('.leader-separator')),value:rect(home),
        away:rect(away),portrait:rect(away.querySelector('.photo')),
        valueFont:font(home),symbolFonts:[...home.querySelectorAll('.leader-symbol')].map(font)};
    });
    const animations = () => plate.evaluate(element => [...element.querySelectorAll('.leader-detail')]
      .flatMap(detail => detail.getAnimations()).map(animation => ({
        start:animation.startTime,elapsed:document.timeline.currentTime-animation.startTime,
        duration:animation.effect.getTiming().duration,easing:animation.effect.getTiming().easing,
        transforms:animation.effect.getKeyframes().map(frame=>frame.transform),
      })));
    const pollAfter = async ms => {
      const response = page.waitForResponse(res => new URL(res.url()).pathname === expectedPath,{timeout:2500});
      await page.clock.runFor(ms);
      await response;
      // The protected reader accepts after asynchronous response decoding.
      await page.evaluate(() => new Promise(resolve => {
        const task = new MessageChannel();
        task.port1.onmessage = resolve;
        task.port2.postMessage(null);
      }));
    };
    const colors = () => plate.evaluate(element => {
      const color = (selector, property = 'color') => {
        const node = element.querySelector(selector);
        return node && getComputedStyle(node)[property];
      };
      return {
        background:getComputedStyle(element).backgroundColor,
        title:color('h2'),
        team:color('h3'),
        name:color('.name'),
        label:color('.leader-stat > span'),
        caption:color('.leader-stat small'),
        empty:color('.no-leader'),
        value:color('.leader-value'),
        missing:color('.leader-value[data-value="—"]'),
        portrait:color('.photo'),
        portraitBackground:color('.photo','backgroundColor'),
        number:color('.number'),
        numberBackground:color('.number','backgroundColor'),
        divider:color('.leader-stat','borderTopColor'),
        accents:[...element.querySelectorAll('.team-side')].map(side=>getComputedStyle(side).borderTopColor),
      };
    });
    const rememberCards = () => plate.evaluate(element => {
      window.leaderNodes = [...element.querySelectorAll('h2,.leader-detail,.leader-value,.leader-symbol')];
      window.leaderSlides = element.getAnimations({subtree:true});
    });
    const sameCards = () => plate.evaluate(element => {
      const nodes = [...element.querySelectorAll('h2,.leader-detail,.leader-value,.leader-symbol')];
      const slides = element.getAnimations({subtree:true});
      return nodes.length === window.leaderNodes.length && nodes.every((node,i)=>node===window.leaderNodes[i]) &&
        slides.length === window.leaderSlides.length && slides.every((slide,i)=>slide===window.leaderSlides[i]);
    });
    const text = 'rgb(252, 248, 234)', caption = 'rgb(209, 219, 203)', background = 'rgb(27, 48, 40)';
    const accents = ['rgb(163, 202, 132)','rgb(227, 169, 122)'];

    await open();
    assert.deepEqual(await names(),['Анна','Юрий']);
    const legacy = await colors();
    assert.deepEqual(legacy,{
      background:'rgb(20, 30, 48)', title:'rgb(241, 244, 251)', team:'rgb(241, 244, 251)', name:'rgb(241, 244, 251)',
      label:'rgb(241, 244, 251)', caption:'rgb(167, 181, 202)', empty:null, value:'rgb(241, 244, 251)',
      missing:'rgb(241, 244, 251)', portrait:'rgb(212, 184, 255)', portraitBackground:'rgb(36, 49, 73)',
      number:'rgb(241, 244, 251)', numberBackground:'rgb(20, 30, 48)', divider:'rgb(54, 66, 91)',
      accents:['rgb(83, 199, 237)','rgb(212, 184, 255)'],
    });
    assert.equal(await page.evaluate(async () => {
      const [face] = await document.fonts.load('700 41px "OBS Manrope"','1!?%@#&');
      return face?.status;
    }),'loaded');
    assert.ok(fontReads > 0);
    const steady = await geometry();
    assert.deepEqual([steady.plate.width,steady.plate.height,steady.portrait.width,steady.portrait.height],
      [940,747,216,216]);
    assert.equal(steady.valueFont[1],'41px');
    assert.match(steady.valueFont[0],/OBS Manrope/);
    await plate.evaluate(element => {
      element.querySelector('h2').dataset.keep = 'title';
      element.querySelector('.team-side + .team-side .leader-detail').dataset.keep = 'away';
      element.querySelector('.leader-stat:nth-child(2) > .leader-value').firstChild.keep = true;
    });
    await page.clock.runFor(2000);
    assert.deepEqual(await names(),['Борис','Юрий']);
    assert.equal(await plate.locator('.leader-detail[aria-hidden=true]').count(),1);
    assert.equal(await plate.locator('[data-keep=title],[data-keep=away]').count(),2);
    assert.equal(await plate.locator('.leader-stat:nth-child(2) > .leader-value').first().evaluate(cell=>cell.firstChild.keep),true);
    const began = await animations();
    assert.deepEqual(began.map(animation=>animation.transforms),[['translateY(0%)','translateY(-100%)'],['translateY(100%)','translateY(0%)']]);
    assert.ok(began.every(animation=>animation.duration === 350 && animation.easing === 'cubic-bezier(0.22, 0.75, 0.25, 1)'));
    const changed = await digits();
    assert.equal(changed.length,2);
    assert.ok(changed.every(digit => /^[!?%@#&]$/.test(digit)));
    const ax = await plate.ariaSnapshot();
    assert.match(ax,/15 \/ 29/);
    assert.doesNotMatch(ax,/Анна|[!?%@#&]/);
    const mid = await geometry();
    assert.deepEqual(mid.symbolFonts,[steady.valueFont,steady.valueFont]);
    for (const fixed of ['plate','title','labels','teams','separator','value','away','portrait']) {
      assert.deepEqual(mid[fixed],steady[fixed],fixed);
    }

    server = 2350;
    activePalette = palette;
    await rememberCards();
    await pollAfter(175);
    const shared = await colors();
    assert.deepEqual({...shared,portraitBackground:null,divider:null},{
      background,title:text,team:text,name:text,label:caption,caption,empty:null,value:text,missing:caption,
      portrait:text,portraitBackground:null,number:text,numberBackground:background,divider:null,accents,
    });
    assert.match(shared.portraitBackground,/^color\(srgb 0\.1965[0-9]* 0\.2909[0-9]* 0\.2181[0-9]*\)$/);
    assert.match(shared.divider,/^color\(srgb 0\.3441[0-9]* 0\.4[0-9]* 0\.362[0-9]*\)$/);
    assert.ok(await sameCards());
    assert.notDeepEqual(await digits(),changed);
    assert.deepEqual((await animations()).map(animation=>animation.start),began.map(animation=>animation.start));
    server = 1250; // A stale response with no presentation must not hide or reopen the current page.
    presentation = null;
    await pollAfter(175);
    assert.deepEqual(await names(),['Борис','Юрий']);
    assert.equal(await plate.locator('.leader-detail[aria-hidden=true],.leader-symbol').count(),0);
    assert.equal(await plate.locator('.leader-value').first().textContent(),'15 / 29');

    presentation = scheduled;
    server = 2705;
    activePalette = undefined;
    await rememberCards();
    await pollAfter(175);
    assert.deepEqual(await colors(),legacy);
    assert.ok(await sameCards());
    activePalette = palette;
    await pollAfter(175);
    assert.deepEqual(await colors(),shared);
    assert.ok(await sameCards());

    server = 2530;
    await open();
    const attached = await animations();
    assert.ok(attached.every(animation=>animation.elapsed >= 170 && animation.elapsed < 315),JSON.stringify(attached));
    assert.equal(attached.length,2);
    await page.clock.runFor(190);
    assert.deepEqual(await names(),['Борис','Юрий']);
    assert.equal(await plate.locator('.leader-symbol').count(),0);
    server = 2390;
    await open();
    const beforeJump = await animations();
    server = 2660;
    await pollAfter(175);
    const afterJump = await animations();
    assert.equal(afterJump.length,2);
    assert.ok(afterJump.every((animation,i) => beforeJump[i].start-animation.start >= 80),
      JSON.stringify({beforeJump,afterJump}));
    await page.clock.runFor(50);
    assert.deepEqual(await animations(),[]);

    server = 2850;
    await open();
    assert.deepEqual(await names(),['Борис','Юрий']);
    assert.deepEqual(await animations(),[]);

    if (mode === 'EXACT') {
      await page.clock.runFor(1500);
      await page.locator('[data-leader-motion=exiting][data-category=attack]').waitFor();
      assert.deepEqual(await animations(),[]);
      await page.clock.runFor(350);
      await page.locator('[data-leader-motion=entering][data-category=defense]').waitFor();
      assert.deepEqual(await names(),['Вера']);
      assert.equal(await plate.locator('.leader-symbol').count(),0);
      assert.equal(await plate.getByText('Итог',{exact:true}).count(),0);
      const defenseColors = await colors();
      assert.equal(defenseColors.empty,caption);
      assert.equal(defenseColors.value,text);
      assert.equal(defenseColors.missing,caption);
      assert.deepEqual(defenseColors.accents,accents);

      visualTeams = teams.toReversed();
      presentation = {...scheduled,teams:scheduled.teams.toReversed()};
      server = 350;
      await open();
      assert.deepEqual(await names(),['Юрий','Анна']);
      assert.deepEqual((await colors()).accents,accents.toReversed());
      assert.equal(await plate.getByText('Итог',{exact:true}).count(),0);
      visualTeams = teams;

      presentation = structuredClone(scheduled);
      presentation.teams[0].attack[1].components.ordinaryPassAttempts = 129;
      server = 350;
      await open();
      const originalSlash = (await geometry()).separator;
      await page.clock.runFor(2000);
      assert.deepEqual((await geometry()).separator,originalSlash);
      const denominator = plate.locator('.leader-fraction-part').nth(1);
      assert.equal(await denominator.evaluate(part=>part.firstChild.nodeValue),'1');
      assert.equal(await denominator.locator('.leader-symbol').count(),2);
    }

    if (mode === 'AUTO') {
      server = 2410;
      await open();
      assert.equal((await animations()).length,2);
      outgoing = {generation:scheduled.generation,kind:'LEADERS',category:'attack',startsAt:iso(2480),endsAt:iso(2830)};
      presentation = null;
      server = 2480;
      await pollAfter(180);
      await page.locator('[data-leader-motion=exiting][data-category=attack]').waitFor();
      assert.deepEqual(await names(),['Борис','Юрий']);
      assert.deepEqual(await animations(),[]);
      assert.equal(await plate.locator('.leader-symbol').count(),0);
      await page.clock.runFor(350);
      assert.equal(await plate.isHidden(),true);
    }

    if (mode === 'staff') {
      await page.emulateMedia({reducedMotion:'reduce'});
      server = 2380;
      await open();
      assert.deepEqual(await names(),['Борис','Юрий']);
      assert.deepEqual(await animations(),[]);
      assert.equal(await plate.locator('.leader-symbol').count(),0);
      await page.emulateMedia({reducedMotion:'no-preference'});
      await page.clock.runFor(100);
      assert.deepEqual(await animations(),[]);
      available = false;
      await pollAfter(175);
      await page.getByText('Инфографика: переподключение…').waitFor();
      assert.equal(await plate.isHidden(),true);
      available = true;
      server = 2900;
      await pollAfter(1000);
      await reading.waitFor();
      assert.deepEqual(await names(),['Борис','Юрий']);
      assert.deepEqual(await animations(),[]);
    }
    assert.ok(reads > 0);
    assert.deepEqual(errors,[]);
    await context.close();
    console.log(mode + ': 350 ms changed-side swipe, canonical accessible digits, stable geometry, font and lifecycle');
  }
} finally {
  await browser.close();
}
