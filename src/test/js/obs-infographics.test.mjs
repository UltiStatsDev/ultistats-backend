import test from 'node:test';
import assert from 'node:assert/strict';
import { validateInfographics, infographicsPage, rosterPage, RosterClock } from '../../main/resources/static/obs/infographics-model.mjs';
import { parseSource } from '../../main/resources/static/obs/protected-source-client.mjs';
import { parsePreview } from '../../main/resources/static/obs/staff-preview.mjs';
const id = n => `00000000-0000-0000-0000-${String(n).padStart(12,'0')}`;
const started = '2026-01-01T00:00:00Z';
const fixture = () => ({matchId:id(1), serverNow:'2026-01-01T00:00:06Z', presentationRevision:'revision', status:'IN_PROGRESS',
  phase:{kind:'ROSTER', startedAt:started}, settings:{rosterPageSeconds:5,pointPageSeconds:5,leaderPageSeconds:5},
  teams:[12,2].map((count,t) => ({teamId:id(t+2),name:'Team',roster:Array.from({length:count},(_,p) => ({participantId:id(100+t*100+p),name:`Player ${p}`,number:p,photoUrl:null}))}))});
test('new source and keyless preview accept only their typed exact or AUTO bindings', () => {
  const key = 'A'.repeat(43);
  assert.equal(parseSource(new URL(`https://localhost/obs-sources/infographics.html?mode=auto#key=${key}`),'infographics').matchId,null);
  assert.equal(parsePreview(new URL(`https://localhost/obs-preview/infographics.html?matchId=${id(1)}`),'infographics').matchId,id(1));
  assert.throws(() => parseSource(new URL(`https://localhost/obs-sources/scoreboard.html?mode=auto#key=${key}`),'infographics'));
  assert.throws(() => parsePreview(new URL(`https://localhost/obs-preview/infographics.html?mode=auto#key=${key}`),'infographics'));
});
test('server anchored ten card pages hold the shorter side and loop until confirmation', () => {
  const value=validateInfographics(fixture(),id(1));
  assert.deepEqual(rosterPage(value,Date.parse(value.serverNow)).teams.map(t=>t.roster.map(p=>p.number)),[[10,11],[0,1]]);
  assert.deepEqual(rosterPage(value,Date.parse(started)+11000).teams[0].roster.map(p=>p.number),[0,1,2,3,4,5,6,7,8,9]);
  assert.equal(rosterPage(value,Date.parse(started)+15000).page,1);
  assert.equal(rosterPage(value,Date.parse(started)+50000).page,0);
  assert.equal(rosterPage({...value,phase:{kind:'HIDDEN',startedAt:null}},Date.parse(started)),null);
});
test('snapshot rejects stale binding, invalid phase and duplicate identities; optional photos fall back', () => {
  assert.throws(()=>validateInfographics(fixture(),id(99)));
  const value=fixture();value.phase.startedAt='bad';
  assert.throws(()=>validateInfographics(value,id(1)));
  const duplicate=fixture();duplicate.teams[0].roster[1].participantId=duplicate.teams[0].roster[0].participantId;
  assert.throws(()=>validateInfographics(duplicate,id(1)));
  const photos=fixture();photos.teams[0].roster[0].photoUrl='https://elsewhere/photo';
  assert.equal(validateInfographics(photos,id(1),'https://localhost').teams[0].roster[0].photoUrl,null);
});

test('the optional shared palette requires all roles and exactly the snapshot team UUIDs', () => {
  const value = fixture();
  const palette = {background:'#123456',text:'#FEDCBA',caption:'#ABCDEF',
    teamAccents:{[id(3)]:'#FF8000',[id(2)]:'#12CCDD'}};
  assert.equal(validateInfographics(value,id(1)).palette,undefined);
  assert.equal(validateInfographics({...value,palette:null},id(1)).palette,null);
  const snapshot = validateInfographics({...value,palette},id(1));
  assert.deepEqual(rosterPage(snapshot,Date.parse(value.serverNow)).palette,palette);
  for (const invalid of [
    {...palette,caption:undefined},
    {...palette,background:'#FFF'},
    {...palette,text:'red'},
    {...palette,teamAccents:{[id(2)]:'#12CCDD',[id(4)]:'#FF8000'}},
    {...palette,teamAccents:{...palette.teamAccents,[id(4)]:'#FF8000'}},
    {...palette,teamAccents:{...palette.teamAccents,[id(3)]:'#FF8000\n'}},
  ]) {
    assert.throws(()=>validateInfographics({...value,palette:invalid},id(1)),/Некорректные данные инфографики/);
  }
});

test('only a canonical same-origin uploaded image enters roster, point and leader cards', () => {
  const value = fixture(), team = value.teams[0], player = team.roster[0];
  const path = '/uploads/00000000-0000-0000-0000-000000000001.webp';
  const origin = 'https://localhost';
  team.places = [player];
  value.leaderPresentation = {generation:id(500),startedAt:started,expiresAt:'2026-01-01T00:00:05Z',pageSeconds:5,
    teams:value.teams.map(({teamId}, i) => ({teamId,state:'READY',defense:[],attack:i ? [] : [{
      ...player,ratingTenths:1,components:{ordinaryAccuratePasses:1,ratedGoals:0,assists:0,
        blocks:0,blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0}
    }]}))};
  const leader = value.leaderPresentation.teams[0].attack[0];
  for (const [source, expected] of [
    [path, origin + path], ['/api/v1/players', null], [path + '?preview=1', null], [path + '#key', null],
    [origin + path, null], ['//elsewhere' + path, null], [path.replace('.webp','.svg'), null],
    [path + '\n', null], ['/uploads/%2e%2e'+path, null], ['/uploads/fake.png', null],
  ]) {
    leader.photoUrl = player.photoUrl = source;
    const checked = validateInfographics(value,id(1),origin);
    assert.equal(checked.teams[0].roster[0].photoUrl,expected);
    assert.equal(checked.teams[0].places[0].photoUrl,expected);
    assert.equal(checked.leaderPresentation.teams[0].attack[0].photoUrl,expected);
  }
});

test('late repeated polls cannot rewind the current page; a new match resets the clock', () => {
  let monotonic = 0;
  const clock = new RosterClock(() => monotonic);
  const value = fixture();
  value.serverNow = '2026-01-01T00:00:04Z';
  clock.accept(value);
  monotonic = 1500;
  assert.equal(rosterPage(value, clock.current()).page, 1);
  clock.accept(value);
  assert.equal(rosterPage(value, clock.current()).page, 1);
  monotonic = 8000;
  clock.accept(value);
  assert.equal(rosterPage(value, clock.current()).page, 0);
  clock.accept({...value, matchId:id(99),serverNow:'2026-01-01T00:00:01Z'});
  assert.equal(rosterPage(value, clock.current()).page, 0);
});

test('early confirmation waits for full roster pass then holds selected seven and four cards', () => {
  const value=fixture();
  value.phase={kind:'ROSTER',startedAt:started,pointId:id(50),lineupRevision:1,
    lineupStartedAt:'2026-01-01T00:00:15Z',anchorKind:'CONFIRMED'};
  value.teams.forEach((team,t)=>team.places=t ? Array.from({length:4},(_,p)=>({participantId:id(300+p),name:`Selected ${p}`,number:p,photoUrl:null})) : team.roster.slice(0,7));
  assert.equal(rosterPage(value,Date.parse(started)+14999).phase.kind,'ROSTER');
  const page=rosterPage(value,Date.parse(started)+20000);
  assert.equal(page.phase.kind,'LINEUP');
  assert.deepEqual(page.teams.map(t=>t.roster.length),[7,4]);
  assert.equal(rosterPage(value,Date.parse(started)+25000).page,0);
  const reconnect={...value,phase:{...value.phase,kind:'LINEUP',startedAt:value.phase.lineupStartedAt}};
  assert.deepEqual(rosterPage(reconnect,Date.parse(started)+20000).teams,page.teams);
});
test('late confirmation and empty selections preserve honest lineup state', () => {
  const value=fixture();
  value.phase={kind:'LINEUP',startedAt:'2026-01-01T00:00:30Z',pointId:id(50),lineupRevision:1,
    lineupStartedAt:'2026-01-01T00:00:30Z',anchorKind:'LEGACY_POINT_OPEN'};
  value.teams.forEach(team=>team.places=[]);
  const page=rosterPage(value,Date.parse(started)+90000);
  assert.equal(page.phase.kind,'LINEUP');assert.equal(page.page,0);
  assert.deepEqual(page.teams.map(t=>t.roster),[[],[]]);
});

test('old source payload is discarded across phase and revision changes without resetting time', () => {
  let now=0;const clock=new RosterClock(()=>now), value=fixture();clock.accept(value);
  now=6000;const current=clock.current();
  assert.equal(clock.accept({...value,presentationRevision:'unrelated',phase:{kind:'LINEUP',startedAt:value.serverNow}}),true);
  assert.equal(clock.current(),current);
  assert.equal(clock.accept({...value,serverNow:started}),false);
  assert.equal(clock.current(),current);
});
test('lineup validates phase metadata and anonymous temporary tiles', () => {
  const value=fixture();value.phase={kind:'LINEUP',startedAt:started,lineupStartedAt:started,pointId:id(50),lineupRevision:1,anchorKind:'CONFIRMED'};
  value.teams.forEach(t=>t.places=[]);
  value.teams[0].places=[{participantId:id(500),name:'Игрок неизвестен',number:null,photoUrl:null,temporary:true}];
  assert.equal(validateInfographics(value,id(1)).teams[0].places[0].temporary,true);
  value.teams[0].places[0].number=7;assert.throws(()=>validateInfographics(value,id(1)));
  value.teams[0].places[0].number=null;value.phase.anchorKind='fabricated';assert.throws(()=>validateInfographics(value,id(1)));
});

test('scheduled lineup uses its own captured interval, independent of roster and latest settings', () => {
  const value=fixture();
  value.phase={kind:'ROSTER',startedAt:started,pageSeconds:2,lineupPageSeconds:7,
    pointId:id(50),lineupRevision:1,lineupStartedAt:'2026-01-01T00:00:06Z',anchorKind:'CONFIRMED'};
  value.settings={rosterPageSeconds:15,pointPageSeconds:3,leaderPageSeconds:8};
  value.teams.forEach(team=>team.places=team.roster);
  assert.equal(rosterPage(value,Date.parse(started)+12000).page,0);
  assert.equal(rosterPage(value,Date.parse(started)+13000).page,1);
  assert.equal(rosterPage(value,Date.parse(started)+5000).page,0);
});

test('finite leader pages run three attack then two defense slots and restore the current base', async () => {
  const {infographicsPage} = await import('../../main/resources/static/obs/infographics-model.mjs');
  const value = fixture();
  const player = n => ({participantId:id(n),name:`Player ${n}`,number:n,ratingTenths:15,
    components:{ordinaryAccuratePasses:0,ratedGoals:1,assists:0,blocks:1,blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0}});
  value.leaderPresentation = {generation:id(500),startedAt:started,expiresAt:'2026-01-01T00:00:15Z',pageSeconds:3,
    teams:value.teams.map((team,i)=>({teamId:team.teamId,state:'READY',attack:(i?[11]:[1,2,3]).map(player),defense:(i?[12,13]:[4]).map(player)}))};
  const at = sec => infographicsPage(validateInfographics(value,id(1)),Date.parse(started)+sec*1000);
  assert.deepEqual([0,3,6,9,12].map(sec=>{
    const p=at(sec);return [p.category,p.teams.map(t=>t.leader?.number)];
  }), [['attack',[1,11]],['attack',[2,11]],['attack',[3,11]],['defense',[4,12]],['defense',[4,13]]]);
  // Reconnected payload has the same finite command. Current E setting and current base have changed.
  value.settings.leaderPageSeconds=15;
  value.phase={kind:'LINEUP',startedAt:started,lineupStartedAt:started,lineupRevision:1,pointId:id(10),anchorKind:'CONFIRMED'};
  assert.equal(at(12).category,'defense');
  assert.equal(at(15).phase.kind,'LINEUP');
  value.leaderPresentation.teams[1].attack=[];
  assert.deepEqual(at(3).teams.map(t=>t.leader?.number),[2,undefined]);
  value.leaderPresentation.teams[0].attack=[];
  value.leaderPresentation.expiresAt='2026-01-01T00:00:06Z';
  assert.equal(at(0).category,'defense');
  value.leaderPresentation.expiresAt='2026-01-01T00:00:10Z';
  assert.throws(()=>at(0));
  value.leaderPresentation=null;
  assert.equal(at(0).phase.kind,'LINEUP');
});

test('canonical final stats air only within the latest stats show deadline', () => {
  const value = {...fixture(),status:'FINISHED',phase:{kind:'HIDDEN',startedAt:null}};
  value.postmatch = {statsAsOfEventAt:null,teams:value.teams.map(({teamId}) => ({
    teamId,score:0,accuracy:null,possession:null,possessionTimeMs:0,
    metrics:{accuratePasses:0,inaccuratePasses:0,blocks:0,interceptions:0,callahans:0,breaks:0},
  }))};
  const at = ms => infographicsPage(validateInfographics(value,id(1)), Date.parse(started)+ms);
  assert.equal(at(0),null);
  value.statsPresentation = {kind:'STATS',origin:'AUTO',generation:id(500),matchId:id(1),startedAt:started,
    expiresAt:'2026-01-01T00:00:10Z',pageSeconds:10};
  assert.equal(at(-1),null);
  assert.equal(at(0).phase.kind,'POSTMATCH');
  assert.equal(at(9999).phase.kind,'POSTMATCH');
  assert.equal(at(10000),null);
  value.statsPresentation.matchId=id(99);
  assert.throws(()=>at(0));
});

test('manual roster starts at page zero, holds the shorter side and restores the live lineup at expiry', () => {
  const value = fixture();
  value.phase = {kind:'LINEUP',startedAt:started,lineupStartedAt:started,pointId:id(50),
    lineupRevision:1,anchorKind:'CONFIRMED'};
  value.teams.forEach(team => team.places = team.roster.slice(0,1));
  value.playerPresentation = {kind:'ROSTER',origin:'MANUAL',generation:id(500),matchId:id(1),
    startedAt:'2026-01-01T00:00:06Z',expiresAt:'2026-01-01T00:00:15Z',pageSeconds:3};
  const at = sec => infographicsPage(validateInfographics(value,id(1)),Date.parse(started)+sec*1000);
  assert.equal(at(5).phase.kind,'LINEUP');
  assert.deepEqual([6,9,12].map(sec=>at(sec).teams.map(team=>team.roster[0].number)),[[0,0],[5,0],[10,0]]);
  assert.equal(at(15).phase.kind,'LINEUP');
  value.playerPresentation.expiresAt='2026-01-01T00:00:18Z';
  assert.throws(()=>at(6));
});

test('finite ten-card swipes use the reading epoch and keep the short side still', () => {
  const value = fixture();
  const t = Date.parse(started);
  const iso = ms => new Date(t + ms).toISOString();
  value.playerPresentation = {kind:'ROSTER',origin:'MANUAL',generation:id(500),matchId:id(1),
    enterStartedAt:iso(0),startedAt:iso(350),expiresAt:iso(4350),pageSeconds:2};
  const snapshot = validateInfographics(value,id(1));
  const at = ms => infographicsPage(snapshot,t+ms);
  assert.deepEqual(at(0).teams.map(team=>team.roster.length),[10,2]);
  assert.equal(at(2349).nextPageChangeAt,t+2350);
  assert.equal(at(2349).swipe,null);
  assert.equal(at(2350).swipe.startsAt,t+2350);
  assert.equal(at(2350).swipe.endsAt,t+2700);
  assert.deepEqual(at(2699).swipe.outgoing.map(team=>team?.length ?? 0),[10,0]);
  assert.deepEqual(at(2699).teams.map(team=>team.roster.length),[2,2]);
  assert.equal(at(2700).swipe,null);
  assert.equal(at(2700).nextPageChangeAt,null);
  assert.equal(at(4349).page,1);
  assert.equal(at(4350),null);

  value.teams[0].roster.length=10;
  value.playerPresentation.expiresAt=iso(2350);
  const single=validateInfographics(value,id(1));
  assert.equal(infographicsPage(single,t+2349).nextPageChangeAt,null);
  assert.equal(infographicsPage(single,t+2349).swipe,null);
});

test('manual confirmed point can air before its scheduled automatic phase', () => {
  const value = fixture();
  value.phase = {kind:'ROSTER',startedAt:started,lineupStartedAt:'2026-01-01T00:00:15Z',pointId:id(50),
    lineupRevision:1,anchorKind:'CONFIRMED'};
  value.teams.forEach(team => team.places = team.roster.slice(-1));
  value.playerPresentation = {kind:'POINT',origin:'MANUAL',generation:id(501),matchId:id(1),
    startedAt:'2026-01-01T00:00:06Z',expiresAt:'2026-01-01T00:00:09Z',pageSeconds:3};
  const at = sec => infographicsPage(validateInfographics(value,id(1)),Date.parse(started)+sec*1000);
  assert.equal(at(6).phase.kind,'LINEUP');
  assert.deepEqual(at(6).teams.map(t=>t.roster[0].number),[11,1]);
  assert.equal(at(9).phase.kind,'ROSTER');
  delete value.phase.lineupRevision;
  assert.throws(()=>at(6));
});

test('captured grid defines the page capacity of match rosters and selected lineups', () => {
  const t = Date.parse(started);
  for (const [grid,capacity] of [['1x5',5],['2x5',10],['1x7',7],['2x7',14]]) {
    for (const kind of ['ROSTER','POINT']) {
      const value = fixture();
      value.phase = {...value.phase,pointId:id(50),lineupRevision:1};
      value.teams.forEach(team => team.places = team.roster);
      value.playerPresentation = {kind,origin:'MANUAL',generation:id(500),matchId:id(1),grid,
        startedAt:started,expiresAt:new Date(t+Math.ceil(12/capacity)*2000).toISOString(),pageSeconds:2};
      const snapshot = validateInfographics(value,id(1));
      const first = infographicsPage(snapshot,t);
      assert.equal(first.grid,grid);
      assert.deepEqual(first.teams.map(team=>team.roster.length),[Math.min(capacity,12),2]);
      if (capacity < 12) {
        const second = infographicsPage(snapshot,t+2000);
        assert.deepEqual(second.swipe.outgoing.map(page=>page?.length ?? 0),[capacity,0]);
        assert.equal(second.swipe.endsAt,t+2350);
      }
    }
  }
});

test('phase hide keeps the next scheduled phase playable without a fresh poll', () => {
  const value = fixture();
  value.phase = {kind:'ROSTER',startedAt:started,lineupStartedAt:'2026-01-01T00:00:15Z',pointId:id(50),
    lineupRevision:1,anchorKind:'CONFIRMED'};
  value.teams.forEach(team => team.places = team.roster.slice(0,1));
  value.suppressedPhase='ROSTER';
  const at = sec => infographicsPage(validateInfographics(value,id(1)),Date.parse(started)+sec*1000);
  assert.equal(at(14),null);
  assert.equal(at(15).phase.kind,'LINEUP');
});

test('motion roster reads from the end of entry and honors its full page budget', async () => {
  const {infographicMotion} = await import('../../main/resources/static/obs/infographics-model.mjs');
  const value = fixture();
  const t = Date.parse(started);
  const iso = ms => new Date(t+ms).toISOString();
  value.playerPresentation = {kind:'ROSTER',origin:'MANUAL',generation:id(500),matchId:id(1),
    enterStartedAt:iso(0),startedAt:iso(350),expiresAt:iso(6350),pageSeconds:2};
  const checked = validateInfographics(value,id(1));
  assert.equal(infographicsPage(checked,t+20).playerGeneration,id(500));
  assert.equal(infographicMotion(checked,t+349).phase,'entering');
  assert.equal(infographicMotion(checked,t+350).phase,'reading');
  assert.equal(infographicsPage(checked,t+2349).page,0);
  assert.equal(infographicsPage(checked,t+2350).page,1);
  assert.equal(infographicsPage(checked,t+6349).page,2);
  assert.equal(infographicMotion(checked,t+6350).phase,'exiting');
  assert.equal(infographicMotion(checked,t+6699).endsAt,t+6700);
  assert.equal(infographicMotion(checked,t+6700),null);
  value.playerPresentation.enterStartedAt = iso(1);
  assert.throws(()=>validateInfographics(value,id(1)));
});

test('a replacement is gated by the authoritative outgoing generation and ends on the same boundary', async () => {
  const {infographicMotion} = await import('../../main/resources/static/obs/infographics-model.mjs');
  const value = fixture();
  const t = Date.parse(started);
  const iso = ms => new Date(t+ms).toISOString();
  value.serverNow = iso(120);
  value.rosterExit = {generation:id(500),startsAt:iso(110),endsAt:iso(460)};
  value.playerPresentation = {kind:'ROSTER',origin:'MANUAL',generation:id(501),matchId:id(1),
    enterStartedAt:iso(460),startedAt:iso(810),expiresAt:iso(6810),pageSeconds:2};
  const checked = validateInfographics(value,id(1));
  assert.equal(infographicMotion(checked,t+120).generation,id(500));
  assert.equal(infographicsPage(checked,t+459),null);
  assert.equal(infographicMotion(checked,t+460).generation,id(501));
  assert.equal(infographicsPage(checked,t+460).page,0);
});

test('automatic handoff respects the exit and the confirmed lineup reading deadline after stale polls', () => {
  const v = fixture();
  const at = ms => Date.parse(started) + ms;
  const iso = ms => new Date(at(ms)).toISOString();
  v.serverNow = iso(700);
  v.teams.forEach(team => team.places = team.roster);
  v.phase = {kind:'LINEUP', scheduled:true, startedAt:iso(1400), lineupStartedAt:iso(1400),
    pointId:id(50), lineupRevision:1, anchorKind:'CONFIRMED'};
  v.rosterExit = {generation:id(501), startsAt:iso(700), endsAt:iso(1050)};
  v.playerPresentation = {generation:id(502), kind:'POINT', origin:'AUTO', matchId:id(1), pageSeconds:5,
    enterStartedAt:iso(1050), startedAt:iso(1400), expiresAt:iso(6400)};
  const snapshot = validateInfographics(v,id(1));
  assert.equal(infographicsPage(snapshot,at(1049)),null);
  assert.equal(infographicsPage(snapshot,at(1050)).phase.kind,'LINEUP');
  assert.equal(infographicsPage(snapshot,at(6399)).playerGeneration,id(502));
  assert.equal(infographicsPage(snapshot,at(6400)),null);
  assert.equal(infographicsPage(snapshot,at(6750)),null);
  assert.equal(infographicsPage({...snapshot,playerPresentation:null},at(6750)),null);
  assert.throws(() => validateInfographics({...v,playerPresentation:{...v.playerPresentation,expiresAt:iso(6399)}},id(1)));
});

test('leader pass attempts distinguish missing denominators from a supplied zero and reject invalid counts', () => {
  const value = fixture();
  const stats = {ordinaryAccuratePasses:0,ratedGoals:1,assists:0,blocks:0,
    blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0};
  value.leaderPresentation = {
    generation:id(500),startedAt:started,expiresAt:'2026-01-01T00:00:05Z',pageSeconds:5,
    teams:value.teams.map(({teamId}, index) => ({teamId,state:'READY',defense:[],attack:index ? [] : [{
      ...value.teams[0].roster[0],ratingTenths:15,components:stats,
    }]})),
  };
  const attempts = () => validateInfographics(value,id(1)).leaderPresentation.teams[0].attack[0].components.ordinaryPassAttempts;
  assert.equal(attempts(), undefined);
  stats.ordinaryPassAttempts = null;
  assert.equal(attempts(), null);
  stats.ordinaryPassAttempts = 0;
  assert.equal(attempts(), 0);
  for (const invalid of [-1,0.5,'2',Number.MAX_SAFE_INTEGER + 1]) {
    stats.ordinaryPassAttempts = invalid;
    assert.throws(attempts, /Некорректные данные инфографики/);
  }
});

test('scheduled leader categories read on separate clocks with no overlap or skipped ties', async () => {
  const {infographicMotion} = await import('../../main/resources/static/obs/infographics-model.mjs');
  const value = {...fixture(),phase:{kind:'HIDDEN',startedAt:null}};
  const epoch = Date.parse(started);
  const iso = ms => new Date(epoch+ms).toISOString();
  const leader = number => ({participantId:id(500+number),name:'Leader',number,ratingTenths:15,
    components:{ordinaryAccuratePasses:0,ratedGoals:1,assists:0,blocks:1,blocksAsMarker:0,blocksAsFieldPlayer:0,interceptions:0,callahans:0}});
  const cycle = (category, entry, pages) => ({category,enterStartedAt:iso(entry),startedAt:iso(entry+350),
    expiresAt:iso(entry+350+pages*2000),exitEndsAt:iso(entry+700+pages*2000)});
  const attack = cycle('attack',1100,2), defense = cycle('defense',5800,1);
  value.leaderPresentation = {generation:id(900),startedAt:attack.startedAt,expiresAt:defense.expiresAt,pageSeconds:2,
    categoryCycles:[attack,defense],
    teams:value.teams.map(({teamId}, i) => ({teamId,state:'READY',
      attack:(i ? [3] : [1,2]).map(leader),defense:i ? [leader(4)] : []}))};
  const parsed = validateInfographics(value,id(1));
  const motion = ms => infographicMotion(parsed,epoch+ms);
  const page = ms => infographicsPage(parsed,epoch+ms);
  assert.equal(motion(1099).phase,'pending');
  assert.deepEqual([1100,1449,1450,5449,5450,5799,5800,6149,6150,8150,8500].map(ms => motion(ms)?.phase),
    ['entering','entering','reading','reading','exiting','exiting','entering','entering','reading','exiting',undefined]);
  assert.deepEqual([1100,3449,3450,5449,5800].map(ms => page(ms).teams.map(t=>t.leader?.number)),
    [[1,3],[1,3],[2,3],[2,3],[undefined,4]]);
  assert.equal(page(1450).nextPageChangeAt,epoch+3450);
  const swipe = page(3550).swipe;
  assert.equal(swipe.startsAt,epoch+3450);
  assert.equal(swipe.endsAt,epoch+3800);
  assert.deepEqual(swipe.outgoing.map(player=>player?.number ?? null),[1,null]);
  assert.equal(page(3449).swipe,null);
  assert.equal(page(3800).swipe,null);
  assert.equal(page(5800).swipe,null);

  const old = {...value.leaderPresentation,categoryCycles:undefined,expiresAt:iso(7450)};
  const legacy = validateInfographics({...value,leaderPresentation:old},id(1));
  const legacyPage = ms => infographicsPage(legacy,epoch+ms);
  assert.equal(legacyPage(1450).nextPageChangeAt,epoch+3450);
  assert.deepEqual(legacyPage(3550).swipe,swipe);
  assert.equal(legacyPage(5450).category,'defense');
  assert.equal(legacyPage(5450).swipe,null);

  assert.equal(motion(5799).category,'attack');
  assert.equal(motion(5800).category,'defense');
  assert.equal(page(5450),null);
  assert.equal(page(8500),null);

  value.leaderPresentation.categoryCycles = [attack,{...defense,enterStartedAt:iso(5799)}];
  assert.throws(()=>validateInfographics(value,id(1)));
  value.leaderPresentation.categoryCycles = [defense];
  value.leaderPresentation.startedAt = defense.startedAt;
  value.leaderPresentation.teams.forEach(team=>team.attack=[]);
  const defenseOnly = validateInfographics(value,id(1));
  assert.equal(infographicMotion(defenseOnly,epoch+5800).category,'defense');
});
