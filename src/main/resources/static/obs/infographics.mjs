import {parseSource,watchProtectedSource} from './protected-source-client.mjs';
import {validateInfographics,infographicsPage,infographicMotion,RosterClock} from './infographics-model.mjs';
import {renderPostmatch} from './infographics-postmatch.mjs';
const root = document.getElementById('infographics'), status = document.getElementById('status');
const clock=new RosterClock();
let statsOnly=false, snapshot=null, disposed=false, viewKey='', stop=()=>{};
const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
const offstage = 'translateY(calc(100% + 5vh + 30px))';
const easing = 'cubic-bezier(0.22, 0.75, 0.25, 1)';
let viewGeneration, viewCategory, motionKey, animation, boundary, playerView;
const photos = new Map();
const photoTypes = new Set(['image/jpeg','image/png','image/webp']);
const maxPhotoBytes = 10 * 1024 * 1024;
const maxInactiveBytes = 32 * 1024 * 1024;
const maxInactivePhotos = 48;
let visiblePhotos = new Set();

function forgetPhoto(source) {
  const photo = photos.get(source);
  photos.delete(source);
  photo.controller.abort();
  if (photo.url) URL.revokeObjectURL(photo.url);
  photo.url = null;
  photo.bytes = 0;
}

// Active grids can share the clip during a swipe. Bound the cache for earlier pages separately.
function trimInactivePhotos() {
  let count = 0, bytes = 0;
  for (const [source, photo] of [...photos].reverse()) {
    if (visiblePhotos.has(source)) continue;
    if (count >= maxInactivePhotos || bytes + photo.bytes > maxInactiveBytes) {
      forgetPhoto(source);
    } else {
      count++;
      bytes += photo.bytes;
    }
  }
}

function keepPhotos(value) {
  const urls = new Set(panelExiting() ? visiblePhotos : []);
  if (!statsOnly && value) {
    for (const team of value.teams) for (const player of team.roster) urls.add(player.photoUrl);
  }
  for (const source of photos.keys()) if (!urls.has(source)) forgetPhoto(source);
}

async function fetchPhoto(source, photo) {
  const signal = photo.controller.signal;
  const timeout = setTimeout(() => photo.controller.abort(), 3000);
  try {
    const response = await fetch(source, {
      credentials:'omit', cache:'no-store', redirect:'error', referrerPolicy:'no-referrer', signal,
    });
    if (!response.ok || !photoTypes.has(response.headers.get('Content-Type')) ||
        Number(response.headers.get('Content-Length')) > maxPhotoBytes) {
      await response.body?.cancel();
      return null;
    }
    const blob = await response.blob();
    if (signal.aborted || !blob.size || blob.size > maxPhotoBytes) return null;
    photo.url = URL.createObjectURL(blob);
    photo.bytes = blob.size;
    trimInactivePhotos();
    if (signal.aborted) return null;
    const image = new Image();
    image.src = photo.url;
    await Promise.race([
      image.decode(),
      new Promise((_, reject) => signal.addEventListener('abort', () => reject(signal.reason), {once:true})),
    ]);
    if (!signal.aborted) return photo.url;
  } catch {
    // Keep a negative result for this binding to avoid repeated requests for broken media.
  } finally {
    clearTimeout(timeout);
  }
  if (photo.url) {
    URL.revokeObjectURL(photo.url);
    photo.url = null;
    photo.bytes = 0;
  }
  return null;
}

function photoFor(source) {
  let photo = photos.get(source);
  if (photo) {
    photos.delete(source);
  } else {
    photo = {controller:new AbortController(), url:null, bytes:0};
    photo.ready = fetchPhoto(source, photo);
  }
  photos.set(source, photo);
  return photo;
}

function node(tag,text='',className='') {
  const element=document.createElement(tag);element.textContent=text;element.className=className;return element;
}
const panelExiting = () => root.dataset.rosterMotion === 'exiting' || root.dataset.leaderMotion === 'exiting';
function clearMotion() {
  animation?.cancel();
  animation = motionKey = undefined;
  delete root.dataset.rosterMotion;
  delete root.dataset.rosterGeneration;
  delete root.dataset.statsMotion;
  delete root.dataset.statsGeneration;
  delete root.dataset.leaderMotion;
}

function applyMotion(motion, now) {
  if (!motion) {clearMotion();return;}
  const key = `${motion.generation}:${motion.category}:${motion.phase}:${reducedMotion.matches}`;
  if (key === motionKey) return;
  const current = motion.phase === 'exiting' ? getComputedStyle(root).transform : null;
  clearMotion();
  motionKey = key;
  if (motion.kind === 'STATS') {
    root.dataset.statsMotion = motion.phase;
    root.dataset.statsGeneration = motion.generation;
  } else if (motion.kind === 'LEADERS') {
    root.dataset.leaderMotion = motion.phase;
  } else {
    root.dataset.rosterMotion = motion.phase;
    root.dataset.rosterGeneration = motion.generation;
  }
  if (reducedMotion.matches || motion.phase === 'reading') return;
  const exiting = motion.phase === 'exiting';
  const leader = motion.kind === 'LEADERS';
  const resting = leader ? 'translate(-50%, -50%) translateY(0)' : 'translateY(0)';
  const outside = leader ? 'translate(-50%, -50%) translateY(calc(50vh + 50% + 30px))' : offstage;
  const transforms = exiting ? [current === 'none' ? resting : current, outside] : [outside, resting];
  animation = root.animate(transforms.map(transform => ({transform})), {
    duration:motion.endsAt - (exiting ? now : motion.startsAt), easing, fill:'both',
  });
  // Resolve the pending play against the document timeline, including on late attachment.
  animation.startTime = document.timeline.currentTime - (exiting ? 0 : now-motion.startsAt);
}

function clear() {
  clearMotion();
  viewGeneration = viewCategory = playerView = undefined;
  if (!viewKey) return;
  root.hidden=true;root.replaceChildren();viewKey='';
  visiblePhotos.clear();
  trimInactivePhotos();
}
function reset() {clearTimeout(boundary);snapshot=null;clear();keepPhotos(null);}
function playerCard(player) {
  const initials = player.temporary ? '?' : player.name.split(/\s+/).filter(Boolean).map(n=>n[0]).slice(0,2).join('');
  const card = node('article','','person'), photo = node('div','','photo');
  const fallback = node('span',initials);
  photo.append(fallback);
  card.dataset.participantId = player.participantId;
  const name = node('p',player.name,'name');
  name.title = player.name;
  if (player.photoUrl) {
    const entry = photoFor(player.photoUrl);
    void entry.ready.then(url => {
      if (!url || entry.url !== url || !photo.isConnected || panelExiting()) return;
      const image = document.createElement('img');
      image.alt = '';
      image.src = url;
      photo.prepend(image);
      fallback.hidden = true;
    });
  }
  if (player.number != null) photo.append(node('small',String(player.number),'number'));
  card.append(photo,name);
  return card;
}
function leaderValues(player, attack) {
  if (!player) return ['—','—','—'];
  const stats = player.components;
  if (attack) {
    const passes = stats.ordinaryPassAttempts == null ? '—'
      : `${stats.ordinaryAccuratePasses} / ${stats.ordinaryPassAttempts}`;
    return [passes,stats.assists,stats.ratedGoals];
  }
  return [stats.blocks + stats.blocksAsMarker + stats.blocksAsFieldPlayer,stats.interceptions,stats.callahans];
}

function renderLeaders(page) {
  const attack = page.category === 'attack';
  const pair = node('div','','team-pair leader-pair');
  for (const team of page.teams) {
    const side = node('section','','team-side');
    side.append(node('h3',team.name));
    const player = team.leader;
    if (player) {
      const detail = node('div','','leader-detail');
      detail.append(playerCard(player));
      side.append(detail);
    } else {
      side.append(node('p',team.state === 'UNAVAILABLE' ? 'Статистика недоступна' : 'Нет результативных действий','no-leader'));
    }
    pair.append(side);
  }
  const labels = attack ? ['Пасы','Голевые пасы','Голы'] : ['Блоки','Перехваты','Кэллаханы'];
  const [home,away] = page.teams.map(team => leaderValues(team.leader,attack));
  const comparison = node('div','','leader-comparison');
  const value = count => {
    const text = String(count);
    const cell = node('strong',text);
    cell.style.setProperty('--leader-value-length',text.length);
    return cell;
  };
  labels.forEach((label,index) => {
    const row = node('p','','leader-stat');
    const caption = node('span',label);
    if (attack && index === 0) caption.append(' ',node('small','Точные / всего'));
    row.append(value(home[index]),caption,value(away[index]));
    comparison.append(row);
  });
  root.dataset.graphicKind = 'leaders';
  root.dataset.category = page.category;
  root.replaceChildren(node('h2',attack ? 'Лучшие в атаке' : 'Лучшие в защите'),pair,comparison);
  root.hidden = false;
}
function render() {
  clearTimeout(boundary);
  const now = clock.current(), motion = !statsOnly && infographicMotion(snapshot,now);
  if (motion?.phase === 'pending' || motion?.phase === 'exiting') {
    boundary = setTimeout(render,Math.max(1,motion.endsAt-now));
    if (motion.phase === 'exiting' && motion.generation === viewGeneration && motion.category === viewCategory && !reducedMotion.matches) {
      playerView?.sides.forEach(settleSwipe);
      applyMotion(motion,now);
    } else clear();
    return;
  }
  const page=statsOnly
    ? snapshot?.postmatch && {...snapshot,phase:{kind:'POSTMATCH'}}
    : infographicsPage(snapshot,now);
  if (disposed || !page) {clear();return;}
  const swipe = reducedMotion.matches ? null : page.swipe;
  const statsEnd = !statsOnly && page.phase.kind === 'POSTMATCH' && page.statsPresentation
    ? Date.parse(page.statsPresentation.expiresAt) : Infinity;
  const next = Math.min(motion?.endsAt ?? Infinity,page.nextPageChangeAt ?? Infinity,swipe?.endsAt ?? Infinity,statsEnd);
  if (Number.isFinite(next)) boundary = setTimeout(render,Math.max(1,next-now));
  renderPage(page,swipe,now);
  viewGeneration = motion?.generation;
  viewCategory = motion?.category;
  applyMotion(motion,now);
}

function renderPage(page,swipe,now) {
  const isPostmatch = page.phase.kind === 'POSTMATCH';
  const key = isPostmatch
    ? JSON.stringify([page.matchId,page.phase.kind,statsOnly ? null : page.statsPresentation?.generation,
      page.teams.map(team=>team.name),page.postmatch])
    : page.generation
      ? JSON.stringify([page.generation,page.category,page.page,page.teams.map(team=>team.leader?.photoUrl)])
      : JSON.stringify([page.matchId,page.playerGeneration ?? page.presentationRevision,page.phase.kind,page.page,page.teams,swipe]);
  if (key===viewKey) return;
  viewKey=key;
  const visiblePlayers = page.generation ? page.teams.map(team => team.leader)
    : isPostmatch ? [] : page.teams.flatMap(team => team.roster);
  const outgoingPlayers = swipe?.outgoing.filter(Boolean).flat() ?? [];
  visiblePhotos = new Set([...visiblePlayers,...outgoingPlayers].map(player => player?.photoUrl).filter(Boolean));
  trimInactivePhotos();
  if (page.generation) {playerView=undefined;renderLeaders(page);return;}
  delete root.dataset.category;
  root.dataset.graphicKind = page.phase.kind.toLowerCase();
  if (isPostmatch) {
    playerView=undefined;
    const stats = page.statsPresentation;
    const start = !statsOnly && stats ? Date.parse(stats.enterStartedAt ?? stats.startedAt) : null;
    const elapsed = start === null ? undefined : () => reducedMotion.matches ? Infinity : clock.current()-start;
    root.replaceChildren(renderPostmatch(node,page.teams,page.postmatch,elapsed));
    root.hidden = false;
    return;
  }
  renderPlayerPage(page,swipe,now);
}

function renderPlayerPage(page, swipe, now) {
  const {kind} = page.phase;
  const identity = JSON.stringify([page.matchId,kind,page.playerGeneration,page.teams.map(team=>team.teamId)]);
  if (playerView?.identity !== identity) {
    const pair = node('div','','team-pair player-pair');
    const sides = page.teams.map(() => {
      const side = node('section','','team-side'), strip = node('header','','team-strip');
      const name = node('h3'), range = node('p'), clip = node('div','','team-grid-clip');
      strip.append(name,range);
      side.append(strip,clip);
      pair.append(side);
      return {name,range,clip};
    });
    playerView = {identity,sides};
    root.replaceChildren(node('h2',kind === 'LINEUP' ? 'Состав розыгрыша' : 'Ростер команд'),pair);
  }
  page.teams.forEach((team,i) => {
    const view = playerView.sides[i];
    if (view.name.textContent !== team.name) view.name.textContent = team.name;
    const range = team.total ? `${team.first+1}–${team.first+team.roster.length} из ${team.total}` : 'Нет игроков';
    if (view.range.textContent !== range) view.range.textContent = range;
    view.clip.setAttribute('aria-label',`${kind === 'LINEUP' ? 'Состав розыгрыша' : 'Ростер'} · ${team.name}`);
    view.clip.setAttribute('role','group');
    const key = JSON.stringify(team.roster);
    const previous = swipe?.outgoing[i];
    if (key === view.key) {
      if (!previous) settleSwipe(view);
      return;
    }
    settleSwipe(view);
    view.key = key;
    const incoming = playerGrid(team.roster);
    view.clip.replaceChildren(incoming);
    if (previous) {
      const outgoing = playerGrid(previous);
      outgoing.setAttribute('aria-hidden','true');
      view.clip.prepend(outgoing);
      view.outgoing = outgoing;
      view.slide = [outgoing,incoming].map((grid,index) => {
        const slide = grid.animate([
          {transform:`translateY(${index*100}%)`},
          {transform:`translateY(${(index-1)*100}%)`},
        ],{duration:swipe.endsAt-swipe.startsAt,easing,fill:'both'});
        slide.startTime = document.timeline.currentTime-(now-swipe.startsAt);
        return slide;
      });
    }
  });
  root.hidden = false;
}

function playerGrid(players) {
  const grid = node('div','','team-grid');
  grid.append(...players.map(playerCard));
  return grid;
}

function settleSwipe(view) {
  view.outgoing?.remove();
  view.slide?.forEach(slide => slide.cancel());
  view.outgoing = view.slide = undefined;
}
function accept(value) {
  if (disposed) return;
  if (!clock.accept(value)) return;
  if (snapshot?.matchId !== value?.matchId) {clear();keepPhotos(null);}
  snapshot=value;render();
  keepPhotos(value);
}
const tick=setInterval(render,100);
reducedMotion.addEventListener('change', render);
addEventListener('pagehide',()=>{
  disposed=true;stop();clearInterval(tick);reducedMotion.removeEventListener('change',render);reset();
},{once:true});
async function start() {
  try {
    const url=new URL(location.href);
    const preview=url.pathname==='/obs-preview/infographics.html'
      ? await (await import('./staff-preview.mjs')).openPreview(url,'infographics',()=>disposed) : null;
    if (disposed) {preview?.transport.dispose();return;}
    statsOnly=preview?.source.statsOnly === true;
    stop=watchProtectedSource(preview?.source??parseSource(url,'infographics'),accept,message=>{
      if (disposed) return;
      status.textContent=message || (statsOnly && !snapshot?.postmatch ? 'Итоги появятся после завершения матча' : '');
      // A lost response cannot keep a roster visible after an unseen PULL or match switch.
      if (message) reset();
    },{
      transport:preview?.transport, validate:validateInfographics,
      pollMs:()=>!statsOnly && infographicMotion(snapshot,clock.current()) ? 175 : 1000,
      retryMessage:'Инфографика: переподключение…',
    });
  } catch {if (!disposed) {clear();status.textContent='Источник недоступен';}}
}
void start();
