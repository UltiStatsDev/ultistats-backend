import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {extname} from 'node:path';
import {pathToFileURL} from 'node:url';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const root = new URL('../../main/resources/static/', import.meta.url);
const epoch = Date.parse('2026-12-01T10:00:00Z');
const iso = offset => new Date(epoch + offset).toISOString();
const id = n => `795cb927-0000-4000-8000-${String(n).padStart(12,'0')}`;
const origin = 'https://late-lineup.test';
const mime = {'.html':'text/html','.mjs':'text/javascript','.css':'text/css'};
const teams = [2,3].map(n => {
  const player = {participantId:id(n+100),name:`Игрок ${n}`,number:n,photoUrl:null};
  return {teamId:id(n),name:`Команда ${n}`,roster:[player],places:[player]};
});

function snapshot(now, {match = 1, confirm, leave, exit, manual = false, kind = 'POINT'} = {}) {
  const isRoster = kind === 'ROSTER';
  const command = confirm == null ? null : {
    kind, origin:manual ? 'MANUAL' : 'AUTO', matchId:id(match), generation:id(isRoster ? 402 : 401), pageSeconds:2,
    ...(manual && !isRoster ? {} : {enterStartedAt:iso(confirm)}),
    startedAt:iso(confirm + 350), expiresAt:iso(leave ?? (confirm + (manual || isRoster ? 2350 : 5350))),
  };
  return {
    matchId:id(match), serverNow:iso(now), status:'IN_PROGRESS', presentationRevision:'snapshot',
    settings:{rosterPageSeconds:2,pointPageSeconds:2,leaderPageSeconds:5},
    phase:command ? {kind:isRoster ? 'ROSTER' : 'LINEUP',scheduled:true,startedAt:command.startedAt,pageSeconds:2,
      ...(!isRoster && {lineupStartedAt:command.startedAt,pointId:id(501),lineupRevision:1,anchorKind:'CONFIRMED'})}
      : {kind:'HIDDEN',scheduled:true,startedAt:null},
    teams, playerPresentation:command, rosterExit:exit,
  };
}

const roster = snapshot(0,{kind:'ROSTER',confirm:-450});
const empty = now => ({snapshot:null,serverNow:iso(now)});
const rosterAt = (now, confirm, other = {}) => snapshot(now,{...other,kind:'ROSTER',confirm});

const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
try {
  for (const mode of ['EXACT','AUTO']) {
    async function run(initial, scenario, motion = 'no-preference') {
      const page = await browser.newPage({viewport:{width:1280,height:720},reducedMotion:motion});
      page.setDefaultTimeout(5000);
      const errors = [];
      page.on('pageerror',error => errors.push(error.message));
      const path = `/api/v1/obs/sources/infographics/${mode === 'AUTO' ? 'auto' : id(1)}`;
      const target = mode === 'AUTO' ? 'mode=auto' : `matchId=${id(1)}`;
      const panel = page.locator('#infographics');
      const history = () => page.evaluate(() => window.entries);
      const exits = () => page.evaluate(() => window.exits);
      const next = () => page.waitForResponse(response => new URL(response.url()).pathname === path);
      let value = initial;
      await page.addInitScript(() => {
        window.entries = [];
        window.exits = [];
        const animate = Element.prototype.animate;
        Element.prototype.animate = function(frames, options) {
          if (this.id === 'infographics' && this.dataset.rosterMotion === 'entering') window.entries.push(options.duration);
          if (this.id === 'infographics' && this.dataset.rosterMotion === 'exiting') window.exits.push(options.duration);
          return animate.call(this,frames,options);
        };
      });
      await page.route('**/*',route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin) return route.abort();
        if (url.pathname === path) {
          if (value === 'offline') return route.fulfill({status:503,body:'Unavailable'});
          return route.fulfill({json:mode === 'AUTO' && value.snapshot !== null ? {snapshot:value} : value});
        }
        const type = mime[extname(url.pathname)];
        if (!type) return route.abort();
        return route.fulfill({contentType:type,body:readFileSync(new URL(url.pathname.slice(1),root))});
      });
      await page.clock.install({time:epoch - 100});
      await page.clock.pauseAt(epoch);
      const initialRead = next();
      await page.goto(`${origin}/obs-sources/infographics.html?${target}#key=${'A'.repeat(43)}`);
      await (await initialRead).finished();
      async function poll(newValue, advance) {
        value = newValue;
        const pending = next();
        const [response] = await Promise.all([pending,page.clock.runFor(advance)]);
        if (response.ok()) await response.finished();
      }
      try {
        await scenario({page,panel,poll,history,exits});
        assert.deepEqual(errors,[]);
      } finally {await page.close();}
    }
    const phase = (page,state) => page.locator(`#infographics[data-roster-motion="${state}"]`).waitFor();
    const activeLineup = snapshot(5600,{confirm:100,leave:10450});
    const pullExit = {generation:id(401),startsAt:iso(5700),endsAt:iso(6050)};
    const afterPull = {...snapshot(6200),recentPointPullExit:pullExit};
    await run(activeLineup, async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll(afterPull,175);
      assert.equal(await panel.getAttribute('data-roster-motion'),'exiting',`${mode} missed pull exit`);
      assert.deepEqual(await exits(),[350]);
      // The hidden snapshot returns to idle polling. Advancing visual time still ends the local exit.
      await page.clock.runFor(350);
      await panel.waitFor({state:'hidden'});
      await poll({...afterPull,serverNow:iso(7000)},650);
      assert.deepEqual(await exits(),[350]);
    });
    await run(activeLineup, async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll(snapshot(5775,{exit:pullExit}),175);
      await phase(page,'exiting');
      assert.deepEqual(await exits(),[275]);
      await poll({...afterPull,serverNow:iso(6200)},175);
      await panel.waitFor({state:'hidden'});
      assert.deepEqual(await exits(),[275]);
    });
    await run(snapshot(3000,{confirm:100,leave:10450}), async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll(snapshot(3175,{confirm:100,leave:5450}),175);
      await page.clock.runFor(2274);
      await phase(page,'reading');
      await page.clock.runFor(1);
      await phase(page,'exiting');
      assert.deepEqual(await exits(),[350]);
      await page.clock.runFor(350);
      await panel.waitFor({state:'hidden'});
    });
    await run(afterPull, async ({page,panel,exits}) => {
      assert.equal(await panel.isVisible(),false);
      await page.reload();
      assert.equal(await panel.isVisible(),false);
      assert.deepEqual(await exits(),[]);
    });
    await run(activeLineup, async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll('offline',175);
      await panel.waitFor({state:'hidden'});
      await poll(afterPull,1000);
      assert.equal(await panel.isVisible(),false);
      assert.deepEqual(await exits(),[]);
    });
    for (const unrelated of [snapshot(6200), {...afterPull,recentPointPullExit:{...pullExit,generation:id(999)}}]) {
      await run(activeLineup, async ({page,panel,poll,exits}) => {
        await phase(page,'reading');
        await poll(unrelated,175);
        await panel.waitFor({state:'hidden'});
        assert.deepEqual(await exits(),[]);
      });
    }
    await run(activeLineup, async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll(afterPull,175);
      await panel.waitFor({state:'hidden'});
      assert.deepEqual(await exits(),[]);
    },'reduce');
    if (mode === 'AUTO') await run(activeLineup, async ({page,panel,poll,exits}) => {
      await phase(page,'reading');
      await poll({...afterPull,matchId:id(2)},175);
      await panel.waitFor({state:'hidden'});
      assert.deepEqual(await exits(),[]);
    });
    console.log(`${mode}: early PULL, on-time and missed exit, duplicate, fresh load, reconnect and reduced motion verified`);
    const beforeStart = mode === 'AUTO' ? empty(0) : {...snapshot(0),status:'PLANNED'};
    await run(beforeStart, async ({page,panel,poll,history}) => {
      await poll(rosterAt(1000,100),1000);
      await panel.waitFor();
      assert.equal(await panel.getAttribute('data-roster-motion'),'entering',`${mode} missed roster entry`);
      assert.deepEqual(await history(),[350]);
      await poll(rosterAt(1175,100),175);
      assert.deepEqual(await history(),[350]);
      await page.clock.runFor(175);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(beforeStart, async ({page,poll,history}) => {
      await poll(rosterAt(1000,850),1000);
      await phase(page,'entering');
      await page.clock.runFor(200);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(rosterAt(1000,100), async ({page,history}) => {
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
      await page.reload();
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    });
    await run(activeLineup, async ({page,panel,poll,history}) => {
      await phase(page,'reading');
      await poll('offline',175);
      await panel.waitFor({state:'hidden'});
      assert.equal(await page.locator('#status').textContent(),'');
      await poll(snapshot(6775,{confirm:100,leave:10450}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    });
    await run(beforeStart, async ({page,poll,history}) => {
      await poll(rosterAt(1000,100,{manual:true}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    });
    await run(beforeStart, async ({page,poll,history}) => {
      await poll(rosterAt(1000,100),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    },'reduce');
    await run(beforeStart, async ({page,panel,poll,history}) => {
      await poll(rosterAt(2400,100),1000);
      await phase(page,'entering');
      assert.deepEqual(await history(),[50]);
      await page.clock.runFor(400);
      await panel.waitFor({state:'hidden'});
    });
    await run(beforeStart, async ({page,panel,poll,history}) => {
      await poll(rosterAt(2450,100),1000);
      assert.equal(await panel.isVisible(),false);
      assert.deepEqual(await history(),[]);
      const active = rosterAt(3450,2600);
      await poll({...active,playerPresentation:null,suppressedPhase:'ROSTER'},175);
      assert.equal(await panel.isVisible(),false);
      assert.deepEqual(await history(),[]);
    });
    if (mode === 'AUTO') {
      for (const previous of [empty(0),snapshot(0)]) {
        await run(previous, async ({page,poll,history}) => {
          await poll(rosterAt(1000,-100,{match:2}),1000);
          await phase(page,'reading');
          assert.deepEqual(await history(),[]);
        });
      }
      await run(snapshot(0), async ({page,poll,history}) => {
        await poll(rosterAt(1000,100,{match:2}),1000);
        await phase(page,'entering');
        assert.deepEqual(await history(),[350]);
      });
    } else {
      await run(beforeStart, async ({page,panel,poll,history}) => {
        await poll(rosterAt(1000,-100),1000);
        await panel.waitFor();
        assert.equal(await panel.getAttribute('data-roster-motion'),'entering','EXACT observed the match before it started');
        assert.deepEqual(await history(),[350]);
      });
    }
    console.log(`${mode}: automatic roster after a missed poll, canonical entry, attach/reload/reconnect, manual, reduced motion and deadline verified`);
    await run(snapshot(0), async ({page,panel,poll,history}) => {
      await poll(snapshot(1000,{confirm:100}),1000);
      await panel.waitFor();
      assert.equal(await panel.getAttribute('data-roster-motion'),'entering',`${mode} missed entry`);
      assert.deepEqual(await history(),[350]);
      await poll(snapshot(1175,{confirm:100}),175);
      assert.deepEqual(await history(),[350]);
      await page.clock.runFor(175);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
      await poll(snapshot(1525),175);
      await panel.waitFor({state:'hidden'});
      await poll(snapshot(2525,{confirm:100}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
      await poll('offline',175);
      await panel.waitFor({state:'hidden'});
      await poll(snapshot(3700,{confirm:100}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(snapshot(1000,{confirm:100}), async ({page,history}) => {
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
      await page.reload();
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    });
    await run(snapshot(0), async ({page,poll,history}) => {
      await poll(snapshot(1000,{confirm:850}),1000);
      await phase(page,'entering');
      assert.deepEqual(await history(),[350]);
      await poll(snapshot(1175,{confirm:850}),175);
      await page.clock.runFor(25);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(roster, async ({page,panel,poll,history}) => {
      await phase(page,'reading');
      const exit = {generation:id(402),startsAt:iso(175),endsAt:iso(525)};
      await poll(snapshot(175,{confirm:525,exit}),175);
      await phase(page,'exiting');
      assert.equal(await panel.getAttribute('data-graphic-kind'),'roster');
      await page.clock.runFor(350);
      await phase(page,'entering');
      assert.equal(await panel.getAttribute('data-graphic-kind'),'lineup');
      await page.clock.runFor(350);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(snapshot(0), async ({page,poll,history}) => {
      await poll(snapshot(1000,{confirm:1050}),1000);
      await page.clock.runFor(50);
      await phase(page,'entering');
      await page.clock.runFor(350);
      await phase(page,'reading');
      assert.deepEqual(await history(),[350]);
    });
    await run(snapshot(0), async ({page,poll,history}) => {
      await poll(snapshot(1000,{confirm:100}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    },'reduce');
    await run(snapshot(0), async ({page,poll,history}) => {
      await poll(snapshot(1000,{confirm:100,manual:true}),1000);
      await page.locator('#infographics[data-graphic-kind="lineup"]').waitFor();
      assert.deepEqual(await history(),[]);
    });
    await run(snapshot(0), async ({panel,poll,history}) => {
      await poll(snapshot(5450,{confirm:100}),1000);
      assert.equal(await panel.isVisible(),false);
      assert.deepEqual(await history(),[]);
    });
    await run(snapshot(0), async ({page,panel,poll,history}) => {
      await poll(snapshot(5400,{confirm:100}),1000);
      await phase(page,'entering');
      assert.deepEqual(await history(),[50]);
      await page.clock.runFor(400);
      await panel.waitFor({state:'hidden'});
    });
    if (mode === 'AUTO') await run(snapshot(0), async ({page,poll,history}) => {
      await poll(snapshot(1000,{match:2,confirm:100}),1000);
      await phase(page,'reading');
      assert.deepEqual(await history(),[]);
    });
    console.log(`${mode}: missed poll, duplicates, reconnect, opening/refresh, roster exit, pending and on-time entry, reduced motion, manual and deadline verified`);
  }
} finally {await browser.close();}
