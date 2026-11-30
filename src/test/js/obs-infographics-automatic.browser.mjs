// Exercise committed match changes through the normal staff routes and protected browser sources.
import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
import {randomUUID} from 'node:crypto';

const {origin,match,other,teams,players,urls,cookies,staff,evidence,playwright,launcher} = JSON.parse(readFileSync(0,'utf8'));
const {chromium} = await import(pathToFileURL(playwright).href);
const browser = await chromium.launch({executablePath:launcher,headless:true});
const panel = '#infographics';
const matchPath = id => '/api/v1/matches/' + id;
const lineupPath = id => matchPath(id) + '/point-lineups';
const source = id => '/api/v1/obs/sources/infographics/' + id;
const key = url => new URL(url).hash.slice('#key='.length);
const ms = Date.parse;
const results = [];
const errors = [];

function trackPanel() {
  window.transitions = [];
  setInterval(() => {
    const panel = document.querySelector('#infographics');
    if (!panel || panel.hidden) return;
    const {graphicKind:kind, rosterGeneration:generation, rosterMotion:phase} = panel.dataset;
    const transform = getComputedStyle(panel).transform;
    window.transitions.push({kind,generation,phase,now:performance.now(),
      offset:transform === 'none' ? 0 : new DOMMatrix(transform).m42});
  },16);
}

try {
  const viewer = await browser.newContext({viewport:{width:1280,height:720}});
  const operator = await browser.newContext();
  await Promise.all([viewer,operator].map(context=>context.addInitScript(trackPanel)));
  await operator.addCookies(Object.entries(cookies).map(([name,value])=>({name,value,url:origin,secure:true})));
  const exact = await viewer.newPage(), automatic = await viewer.newPage(), preview = await operator.newPage();
  for (const page of [exact,automatic,preview]) page.on('pageerror',failure=>errors.push(failure.message));

  async function http(method,path,{body,status=200,bearer}={}) {
    const headers = bearer ? {Authorization:'Bearer '+bearer} : {...staff,'X-UltiStats-Point-Lineups':'4'};
    const response = await operator.request.fetch(origin+path,{method,headers,data:body});
    assert.equal(response.status(),status,`${method} ${path}: HTTP ${response.status()} ${response.status() === status ? '' : await response.text()}`);
    return status===204 ? null : response.json();
  }
  const snapshot = async (binding='exact') => {
    const data = await http('GET',source(binding==='exact' ? match : 'auto'),{bearer:key(urls[binding])});
    return binding==='exact' ? data : data.snapshot;
  };
  const reading = (page,kind) => page.locator(`${panel}[data-graphic-kind="${kind}"][data-roster-motion="reading"]`).waitFor({timeout:5500});
  const gone = page => page.locator(panel).waitFor({state:'hidden',timeout:7500});
  const frames = (page,generation) => page.evaluate(id=>window.transitions.filter(frame=>frame.generation===id),generation);
  const next = async id => (await http('GET',lineupPath(id))).points.at(-1);
  async function start(id) {
    const timestamp = new Date().toISOString();
    await http('POST',matchPath(id)+'/start',{body:{timestamp}});
    return timestamp;
  }
  async function confirm(id, pointId) {
    const lineup = await http('GET',lineupPath(id));
    const body = {expectedLogRevision:lineup.logRevision,teams:teams.map((teamId,i)=>({teamId,entries:[
      {kind:'PLAYER',participantId:players[id][i]}, ...(i ? [{kind:'TEMPORARY',slotId:randomUUID(),number:2}] : []),
    ]}))};
    await http('PUT',lineupPath(id)+'/'+pointId,{body});
    return body;
  }

  assert.equal((await snapshot()).status,'PLANNED');
  assert.equal(await snapshot('auto'),null);
  const protectedPoll = (page,path) => page.waitForResponse(response=>new URL(response.url()).pathname===path && response.status()===200);
  const initial = [protectedPoll(exact,source(match)),protectedPoll(automatic,source('auto')),
    protectedPoll(preview,'/api/v1/obs/previews/infographics/'+match)];
  await Promise.all([exact.goto(urls.exact),automatic.goto(urls.auto),preview.goto(origin+'/obs-preview/infographics.html?matchId='+match),...initial]);
  const started = await start(match);
  const roster = (await snapshot()).playerPresentation;
  assert.equal(ms(roster.enterStartedAt),ms(started));
  assert.equal(ms(roster.startedAt)-ms(started),350);
  await Promise.all([exact,automatic,preview].map(page=>reading(page,'roster')));
  const first = await next(match);

  const confirmation = await confirm(match,first.pointId);
  const handoff = await snapshot();
  const lineup = handoff.playerPresentation;
  assert.equal(lineup.kind,'POINT');
  assert.equal(handoff.rosterExit.generation,roster.generation);
  assert.equal(ms(handoff.rosterExit.endsAt),ms(lineup.enterStartedAt));
  assert.equal(ms(lineup.startedAt)-ms(lineup.enterStartedAt),350);
  const pull = {eventId:randomUUID(),type:'PULL',occurredAt:new Date().toISOString(),participantId:players[match][1]};
  await http('POST',matchPath(match)+'/events',{body:pull,status:201});
  await http('PUT',lineupPath(match)+'/'+first.pointId,{body:confirmation});
  const pulled = (await snapshot()).playerPresentation;
  assert.equal(pulled.generation,lineup.generation);
  assert.equal(pulled.startedAt,lineup.startedAt);
  assert.equal(ms(pulled.expiresAt)-ms(pulled.startedAt),5000);
  assert.deepEqual((await snapshot('auto')).playerPresentation,pulled);
  await Promise.all([exact,automatic,preview].map(page=>reading(page,'lineup')));
  assert.equal(await exact.locator(panel+' h2').textContent(),'Состав розыгрыша');
  assert.equal(await exact.getByText('Игрок неизвестен',{exact:true}).count(),1);
  for (const page of [exact,automatic,preview]) {
    const exit = (await frames(page,roster.generation)).filter(frame=>frame.phase==='exiting');
    const entry = (await frames(page,lineup.generation)).filter(frame=>frame.phase==='entering');
    assert.ok(exit.length>1 && exit.at(-1).offset>exit[0].offset && entry.length>1 &&
      entry.at(-1).offset<entry[0].offset && exit.at(-1).now<entry[0].now,
      JSON.stringify({exit,entry}));
  }
  await automatic.reload();
  await reading(automatic,'lineup');
  assert.ok((await frames(automatic,lineup.generation)).every(frame=>frame.phase==='reading'));
  assert.equal((await snapshot()).playerPresentation.expiresAt,pulled.expiresAt);
  await Promise.all([exact,automatic,preview].map(gone));
  assert.ok((await frames(exact,lineup.generation)).some(frame=>frame.phase==='exiting'));
  results.push('EXACT, AUTO and staff preview showed a committed roster, serialized its exit and lineup entry, then used the same early-PULL deadline after reload.');

  await automatic.evaluate(()=>window.transitions.length=0);
  await start(other);
  await reading(automatic,'roster');
  const second = await next(other);
  const skipped = await http('PUT',lineupPath(other)+'/'+second.pointId+'/result',{body:{
    operationId:randomUUID(),scoringTeamId:teams[0],expectedLogRevision:0,expectedLastSequenceNumber:0,
  }});
  assert.equal(skipped.marker.type,'POINT_RESULT');
  const completed = await snapshot('auto');
  assert.equal(completed.matchId,other);
  assert.equal(completed.playerPresentation,null);
  assert.ok(completed.teams.every(team=>team.places.length===0));
  await gone(automatic);
  assert.ok(!(await automatic.evaluate(()=>window.transitions)).some(frame=>frame.kind==='lineup'));
  await automatic.reload();
  await gone(automatic);
  await http('DELETE',matchPath(other),{status:204});
  assert.equal((await snapshot('auto')).matchId,match);
  assert.equal((await snapshot('auto')).playerPresentation,null);
  await http('DELETE',matchPath(match),{status:204});
  assert.equal(await snapshot('auto'),null);
  assert.deepEqual(errors,[]);
  results.push('A real POINT_RESULT without a first lineup only stopped the roster. AUTO reselected the old match without restarting it, then returned null.');
} finally {
  await browser.close();
}
writeFileSync(evidence+'/browser-results.json',JSON.stringify({results},null,2)+'\n');
console.log(results.join('\n'));
