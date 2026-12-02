import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
import {extname} from 'node:path';

const {chromium} = await import(pathToFileURL(process.env.OBS_PLAYWRIGHT).href);
const origin = 'https://player-grid.test';
const assets = new URL('../../main/resources/static/',import.meta.url);
const mime = {'.html':'text/html','.mjs':'text/javascript','.css':'text/css'};
const id = n => `10000000-0000-4000-8000-${String(n).padStart(12,'0')}`;
const serverNow = new Date().toISOString();
const session = {contractVersion:'1.0.0',installationId:id(1),sessionId:id(2),state:'AUTHENTICATED',serverNow,
  idleExpiresAt:new Date(Date.now()+3600000).toISOString(),lastActivityAt:serverNow,reauthenticatedUntil:null,
  replacedSessionId:null,
  account:{id:id(3),login:'synthetic',displayName:'Synthetic',status:'ACTIVE',role:'ORGANIZER',
    mustChangePassword:false,createdAt:serverNow,updatedAt:serverNow},permissions:['SPORTS_WRITE','STATISTICS_READ_ALL','TRANSFER','OBS_ADMIN','API_DOCS']};
const matches = [id(10),id(11)];
const grid = new Map(matches.map(match=>[match,{point:'2x5',roster:'2x5'}]));
const teams = [1,2].map(n=>({teamId:id(20+n),teamName:`Команда ${n}`,score:0}));
const profile = {shortNames:{},teamColors:{},swapped:false};
const settings = {rosterPageSeconds:2,pointPageSeconds:2,leaderPageSeconds:8,statsSeconds:15};
const browser = await chromium.launch({executablePath:process.env.OBS_CHROMIUM});
try {
  const page = await browser.newPage({viewport:{width:1280,height:1000}});
  page.setDefaultTimeout(7000);
  const errors = [], writes = [];
  page.on('pageerror',error=>errors.push(error.message));
  await page.route('**/*',route=>{
    const request = route.request(), url = new URL(request.url()), path = url.pathname;
    if (url.origin !== origin) return route.abort();
    const choose = path.split('/').at(-1);
    if (path === '/api/v1/installation') return route.fulfill({json:{contractVersion:'1.0.0',installationId:id(1),
      entryMode:'SECURE',publicOrigin:origin,secureOrigin:origin}});
    if (path === '/api/v1/auth/session' || path === '/api/v1/auth/renew') return route.fulfill({json:session});
    if (path === '/api/v1/auth/csrf') return route.fulfill({json:{headerName:'X-CSRF-TOKEN',token:'synthetic-csrf'}});
    if (path === '/api/v1/matches') return route.fulfill({json:{content:[],totalPages:1}});
    if (path.startsWith('/api/v1/obs/source-keys/current')) return route.fulfill({json:{status:'NO_ACTIVE_LINK',key:null,url:null}});
    if (path === '/api/v1/obs/palette') return route.fulfill({status:404});
    if (path === '/api/v1/obs/infographics/settings') return route.fulfill({json:settings});
    if (path === '/api/v1/obs/config') return route.fulfill({json:{maxRows:5,ttlSeconds:8,corner:'TOP_RIGHT',categories:[],
      backgroundColor:'#141e30',textColor:'#ffffff',teamColors:{}}});
    if (path.startsWith('/api/v1/obs/infographics/grids/')) {
      const {authorization,...headers}=request.headers();
      assert.equal(authorization,undefined);
      assert.equal(headers['x-ultistats-session-id'],id(2));
      if (request.method()==='PUT') {
        assert.equal(headers['x-csrf-token'],'synthetic-csrf');
        const change=request.postDataJSON();writes.push({match:choose,change});
        grid.set(choose,{...grid.get(choose),...change});
      }
      return route.fulfill({json:grid.get(choose)});
    }
    const matchId=choose==='auto'?matches[0]:choose;
    if (path.startsWith('/api/v1/obs/previews/scoreboard/') || path.startsWith('/api/v1/obs/scoreboard/')) {
      const value={matchId,status:'PLANNED',serverNow,teams,profile};
      return route.fulfill({json:choose==='auto'?{snapshot:value}:value});
    }
    if (path.startsWith('/api/v1/obs/previews/infographics/')) {
      const value={matchId,status:'PLANNED',serverNow,presentationRevision:'fixture',settings,previewGrids:grid.get(matchId),
        teams:teams.map(team=>({teamId:team.teamId,name:team.teamName,roster:[],places:[]})),phase:{kind:'HIDDEN',startedAt:null}};
      return route.fulfill({json:choose==='auto'?{snapshot:value}:value});
    }
    if (path === '/staff-auth-v1.mjs') return route.fulfill({path:process.env.OBS_STAFF_HELPER,contentType:'text/javascript'});
    const type = mime[extname(path)];
    if (!type) return route.abort();
    return route.fulfill({contentType:type,body:readFileSync(new URL(path.slice(1),assets))});
  });
  const button = (kind,value) => page.locator(`fieldset[data-grid-kind=${kind}] button[value="${value}"]`);
  const pressed = (kind,value) => page.locator(`fieldset[data-grid-kind=${kind}] button[value="${value}"][aria-pressed=true]`).waitFor();
  const preview = value => page.frameLocator('#links-preview').locator(`#infographics[data-player-grid="${value}"]`).waitFor();
  await page.goto(origin+'/obs-admin.html');
  try {await pressed('roster','2x5');await pressed('point','2x5');}
  catch(error) {
    throw Error(JSON.stringify({auth:await page.locator('#auth-status').textContent(),
      match:await page.locator('#editor-context').textContent(),grid:await page.locator('#player-grid-status').textContent(),errors}),{cause:error});
  }
  await button('point','1x7').click();await pressed('point','1x7');await preview('1x7');
  await button('roster','2x7').click();await pressed('roster','2x7');await preview('2x7');
  await pressed('point','1x7');
  await page.reload();await pressed('roster','2x7');await pressed('point','1x7');
  await page.selectOption('#links-mode','exact');
  await page.fill('#links-match',matches[1]);await page.locator('#links-open').click();
  await pressed('roster','2x5');await pressed('point','2x5');
  assert.deepEqual(writes,[{match:matches[0],change:{point:'1x7'}},{match:matches[0],change:{roster:'2x7'}}]);
  assert.deepEqual(errors,[]);
  console.log('Actual operator desk and staff helper: sparse writes, exact match scoping, reload, independent selectors and previews');
} finally {await browser.close();}
