import {parseSource,watchProtectedSource} from './protected-source-client.mjs';
import {validateInfographics,infographicsPage,infographicMotion,playerPreviewPage,pointPullExitCatchUpMs,RosterClock} from './infographics-model.mjs';
import {renderPostmatch} from './infographics-postmatch.mjs';
const root = document.getElementById('infographics'), status = document.getElementById('status');
const clock=new RosterClock();
let statsOnly=false, snapshot=null, disposed=false, viewKey='', stop=()=>{};
let gridView, previewEpoch, previewKey;
const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
const offstage = 'translateY(calc(100% + 5vh + 30px))';
const easing = 'cubic-bezier(0.22, 0.75, 0.25, 1)';
let viewGeneration, viewCategory, motionKey, animation, boundary, playerView, leaderView;
const seenAutoPlayers = new Set();
let latePlayerEntry, latePointExit, emptyObservedAt;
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
  const urls = new Set(panelExiting() || leaderView ? visiblePhotos : []);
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
  clearLeaderView();
  viewGeneration = viewCategory = playerView = undefined;
  if (!viewKey) return;
  root.hidden=true;root.replaceChildren();viewKey='';
  visiblePhotos.clear();
  trimInactivePhotos();
}
function applyTeamAccent({side,teamId}, palette) {
  side.style.setProperty('--infographic-team-accent',palette?.teamAccents[teamId] ?? '');
}

function applyPalette(palette) {
  root.style.setProperty('--infographic-background',palette?.background ?? '');
  root.style.setProperty('--infographic-text',palette?.text ?? '');
  root.style.setProperty('--infographic-caption',palette?.caption ?? '');
  root.style.setProperty('--postmatch-first-accent',palette?.teamAccents[snapshot?.teams[0]?.teamId] ?? '');
  root.style.setProperty('--postmatch-second-accent',palette?.teamAccents[snapshot?.teams[1]?.teamId] ?? '');
  playerView?.sides.forEach(side=>applyTeamAccent(side,palette));
  leaderView?.sides.forEach(side=>applyTeamAccent(side,palette));
}

function reset() {
  clearTimeout(boundary);
  snapshot=null;seenAutoPlayers.clear();latePlayerEntry=latePointExit=emptyObservedAt=undefined;
  previewEpoch=previewKey=undefined;
  clear();applyPalette(null);keepPhotos(null);
}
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

function leaderDetail(team, player) {
  const detail = node('div','','leader-detail');
  detail.append(player ? playerCard(player)
    : node('p',team.state === 'UNAVAILABLE' ? 'Статистика недоступна' : 'Нет результативных действий','no-leader'));
  return detail;
}

const leaderSymbols = '!?%@#&';
const passSeparator = ' / ';

function setLeaderValue(cell, target, previous = target) {
  const parts = target.split(passSeparator), before = previous.split(passSeparator);
  const fraction = parts.length === 2;
  // Manrope's 700-weight tabular digits and spaced slash, in em with the applied letter spacing.
  const widest = Math.max(...parts.map(part => part.length));
  const width = fraction ? 1.19 * widest + .758 : .595 * widest;
  cell.style.setProperty('--leader-value-width',width);
  cell.dataset.value = target;
  const run = node('span','','leader-value-run');
  const digits = [];
  parts.forEach((part,index) => {
    if (index) run.append(node('span',passSeparator,'leader-separator'));
    const segment = fraction ? node('span','','leader-fraction-part') : run;
    const old = before.length === parts.length ? before[index] : '';
    const shift = fraction && index === 1 ? 0 : old.length - part.length;
    for (const [i,character] of Array.from(part).entries()) {
      if (!/[0-9]/.test(character) || character === old[i + shift]) {
        segment.append(character);
        continue;
      }
      const slot = node('span','','leader-digit');
      const symbol = node('span','','leader-symbol');
      slot.append(node('span',character),symbol);
      segment.append(slot);
      digits.push({slot,symbol,character});
    }
    if (fraction) run.append(segment);
  });
  if (fraction) run.classList.add('leader-fraction');
  cell.replaceChildren(run);
  if (digits.length) {
    run.setAttribute('aria-hidden','true');
    cell.prepend(node('span',target,'leader-accessible-value'));
  }
  return digits;
}

function runLeaderDigits(view, swipe, digits) {
  let last = -1;
  const duration = swipe.endsAt - swipe.startsAt;
  function frame() {
    const elapsed = clock.current() - swipe.startsAt;
    const phase = Math.floor(elapsed / 62);
    if (elapsed >= duration) {
      settleLeaderSwipe(view);
      return;
    }
    if (phase !== last) {
      last = phase;
      digits.forEach(({symbol,character},index) => {
        const stop = duration * (.42 + .52 * (index + 1) / digits.length);
        symbol.textContent = elapsed >= stop ? character : leaderSymbols[(phase + index) % leaderSymbols.length];
      });
      for (const {slot,symbol} of digits) {
        const fit = Math.min(1,slot.getBoundingClientRect().width / symbol.offsetWidth);
        symbol.style.setProperty('--leader-glyph-fit',fit);
      }
    }
    view.frame = requestAnimationFrame(frame);
  }
  frame();
}

function settleLeaderSwipe(view) {
  settleSwipe(view);
  cancelAnimationFrame(view.frame);
  view.frame = undefined;
  for (const cell of view.values) {
    if (cell.querySelector('.leader-symbol')) setLeaderValue(cell,cell.dataset.value);
  }
}

function clearLeaderView() {
  leaderView?.sides.forEach(settleLeaderSwipe);
  leaderView = undefined;
}

function renderLeaders(page, swipe, now) {
  const attack = page.category === 'attack';
  const identity = JSON.stringify([page.matchId,page.generation,page.category,page.teams.map(team=>team.teamId)]);
  if (leaderView?.identity !== identity) {
    clearLeaderView();
    const pair = node('div','','team-pair leader-pair');
    const sides = page.teams.map(({teamId}) => {
      const side = node('section','','team-side'), name = node('h3'), clip = node('div','','leader-clip');
      side.append(name,clip);
      pair.append(side);
      const view = {side,teamId,name,clip,values:[]};
      applyTeamAccent(view,page.palette);
      return view;
    });
    const labels = attack ? ['Пасы','Голевые пасы','Голы'] : ['Блоки','Перехваты','Кэллаханы'];
    const comparison = node('div','','leader-comparison');
    labels.forEach((label,index) => {
      const row = node('p','','leader-stat');
      const caption = node('span',label);
      if (attack && index === 0) caption.append(' ',node('small','Точные / всего'));
      const values = sides.map(side => {
        const cell = node('strong','','leader-value');
        side.values.push(cell);
        return cell;
      });
      row.append(values[0],caption,values[1]);
      comparison.append(row);
    });
    leaderView = {identity,sides};
    root.dataset.graphicKind = 'leaders';
    root.dataset.category = page.category;
    root.replaceChildren(node('h2',attack ? 'Лучшие в атаке' : 'Лучшие в защите'),pair,comparison);
    root.hidden = false;
  }

  page.teams.forEach((team,index) => {
    const view = leaderView.sides[index];
    if (view.name.textContent !== team.name) view.name.textContent = team.name;
    const key = JSON.stringify(team.leader ?? team.state);
    const previous = swipe?.outgoing[index];
    if (key === view.key) {
      if (!previous) settleLeaderSwipe(view);
      return;
    }
    settleLeaderSwipe(view);
    view.key = key;
    const mounted = view.clip.firstElementChild;
    const incoming = leaderDetail(team,team.leader);
    view.clip.replaceChildren(incoming);
    if (previous) {
      const outgoing = mounted?.firstElementChild.dataset.participantId === previous.participantId
        ? mounted : leaderDetail(team,previous);
      outgoing.setAttribute('aria-hidden','true');
      view.clip.prepend(outgoing);
      view.outgoing = outgoing;
      view.slide = [outgoing,incoming].map((detail,i) => {
        const slide = detail.animate([
          {transform:`translateY(${100*i}%)`},
          {transform:`translateY(${100*(i-1)}%)`},
        ],{duration:swipe.endsAt-swipe.startsAt,easing,fill:'both'});
        slide.startTime = document.timeline.currentTime - (now-swipe.startsAt);
        return slide;
      });
    }
    const old = previous ? leaderValues(previous,attack) : [];
    const digits = leaderValues(team.leader,attack).flatMap((value,i) => {
      const cell = view.values[i], target = String(value);
      if (cell.dataset.value === target) return [];
      return setLeaderValue(cell,target,old[i] == null ? target : String(old[i]));
    });
    if (digits.length) runLeaderDigits(view,swipe,digits);
  });
}

function render() {
  clearTimeout(boundary);
  const now = clock.current();
  let motion = !statsOnly && !gridView && infographicMotion(snapshot,now);
  if (latePlayerEntry) {
    const {kind, generation, startsAt, endsAt} = latePlayerEntry;
    if (!reducedMotion.matches && motion?.kind === kind && motion.phase === 'reading' &&
        motion.generation === generation && now < endsAt) {
      motion = {...motion, phase:'entering', startsAt, endsAt:Math.min(endsAt,motion.endsAt)};
    } else latePlayerEntry=undefined;
  }
  if (latePointExit) {
    if (!motion && !reducedMotion.matches && now < latePointExit.endsAt &&
        snapshot?.recentPointPullExit?.generation === latePointExit.generation) motion=latePointExit;
    else latePointExit=undefined;
  }
  if (motion?.phase === 'pending' || motion?.phase === 'exiting') {
    boundary = setTimeout(render,Math.max(1,motion.endsAt-now));
    if (motion.phase === 'exiting' && motion.generation === viewGeneration && motion.category === viewCategory && !reducedMotion.matches) {
      playerView?.sides.forEach(settleSwipe);
      leaderView?.sides.forEach(settleLeaderSwipe);
      applyMotion(motion,now);
    } else clear();
    return;
  }
  const page=gridView ? playerPreviewPage(snapshot,gridView.toUpperCase(),now,previewEpoch) : statsOnly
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
      ? JSON.stringify([page.matchId,page.generation,page.category,page.page,page.teams,swipe?.startsAt])
      : JSON.stringify([page.matchId,page.playerGeneration ?? page.presentationRevision,page.phase.kind,page.grid,page.page,page.teams,swipe]);
  if (key===viewKey) return;
  viewKey=key;
  const visiblePlayers = page.generation ? page.teams.map(team => team.leader)
    : isPostmatch ? [] : page.teams.flatMap(team => team.roster);
  const outgoingPlayers = swipe?.outgoing.filter(Boolean).flat() ?? [];
  visiblePhotos = new Set([...visiblePlayers,...outgoingPlayers].map(player => player?.photoUrl).filter(Boolean));
  trimInactivePhotos();
  if (page.generation) {playerView=undefined;renderLeaders(page,swipe,now);return;}
  clearLeaderView();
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
  root.dataset.playerGrid = page.grid;
  const identity = JSON.stringify([page.matchId,kind,page.grid,page.playerGeneration,page.teams.map(team=>team.teamId)]);
  if (playerView?.identity !== identity) {
    const pair = node('div','','team-pair player-pair');
    const sides = page.teams.map(({teamId}) => {
      const side = node('section','','team-side'), strip = node('header','','team-strip');
      const name = node('h3'), range = node('p'), clip = node('div','','team-grid-clip');
      strip.append(name,range);
      side.append(strip,clip);
      pair.append(side);
      const view = {side,teamId,name,range,clip};
      applyTeamAccent(view,page.palette);
      return view;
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

function observeAutoPlayers(value, continuous) {
  const command = value?.playerPresentation;
  if (command?.origin !== 'AUTO' || seenAutoPlayers.has(command.generation)) return;
  seenAutoPlayers.add(command.generation);
  if (statsOnly || gridView || reducedMotion.matches) return;
  const enterAt = Date.parse(command.enterStartedAt);
  const observedAt = snapshot ? Date.parse(snapshot.serverNow) : emptyObservedAt;
  // AUTO can find a newly started match after a successful empty poll or while another match was selected.
  const observedPlanned = continuous && snapshot.status === 'PLANNED';
  const eligible = command.kind === 'POINT' ? continuous : observedPlanned || enterAt > observedAt;
  if (!eligible) return;
  const now = clock.current(), motion = infographicMotion(value,now);
  if (motion?.phase !== 'reading' || motion.kind !== command.kind || motion.generation !== command.generation) return;
  // Recover a missed entrance visually. Page epochs, handoffs and expiry still use the server schedule.
  const duration = Date.parse(command.startedAt) - enterAt;
  latePlayerEntry = {kind:command.kind, generation:command.generation, startsAt:now, endsAt:Math.min(now+duration,motion.endsAt)};
}

function observePointPullExit(value, continuous) {
  const receipt = value?.recentPointPullExit, prior = snapshot?.playerPresentation;
  if (!continuous || !receipt || statsOnly || gridView || reducedMotion.matches || root.hidden ||
      root.dataset.rosterMotion !== 'reading' || prior?.origin !== 'AUTO' || prior.kind !== 'POINT' ||
      receipt.generation !== prior.generation || receipt.generation !== viewGeneration) return;
  const now = clock.current(), start = Date.parse(receipt.startsAt), end = Date.parse(receipt.endsAt);
  if (now < end || now >= end + pointPullExitCatchUpMs || start > Date.parse(prior.expiresAt)) return;
  latePointExit = {kind:'POINT',phase:'exiting',generation:prior.generation,startsAt:now,endsAt:now+end-start};
}

function accept(value) {
  if (disposed) return;
  const continuous = value != null && snapshot?.matchId === value.matchId;
  const advance = continuous ? Date.parse(value.serverNow) - clock.current() : 0;
  if (!clock.accept(value)) return;
  // Only a forward server correction moves mounted swipes. Duplicate polls keep their timeline.
  if (advance > 0) {
    leaderView?.sides.forEach(side => side.slide?.forEach(slide => {slide.startTime -= advance;}));
  }
  if (!continuous) {seenAutoPlayers.clear();latePlayerEntry=latePointExit=undefined;clear();keepPhotos(null);}
  observeAutoPlayers(value,continuous);
  observePointPullExit(value,continuous);
  snapshot=value;
  if (gridView) {
    const key = `${value?.matchId}:${value?.previewGrids?.[gridView === 'lineup' ? 'point' : 'roster']}`;
    if (key !== previewKey) {previewKey=key;previewEpoch=clock.current();}
  }
  // A palette update can also arrive during entry, swipe or exit of the mounted panel.
  applyPalette(value?.palette);
  render();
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
    gridView=preview?.source.gridView;
    const retryMessage = 'Инфографика: переподключение…';
    stop=watchProtectedSource(preview?.source??parseSource(url,'infographics'),accept,(message,serverNow)=>{
      if (disposed) return;
      const visibleStatus = !preview && message === retryMessage ? '' : message;
      status.textContent=visibleStatus || (statsOnly && !snapshot?.postmatch ? 'Итоги появятся после завершения матча' : '');
      // A lost response cannot keep a roster visible after an unseen PULL or match switch.
      if (message) {
        reset();
        if (typeof serverNow === 'string') emptyObservedAt=Date.parse(serverNow);
      }
    },{
      transport:preview?.transport, validate:validateInfographics,
      pollMs:()=>!statsOnly && !gridView && infographicMotion(snapshot,clock.current()) ? 175 : 1000,
      retryMessage,
    });
  } catch {if (!disposed) {clear();status.textContent='Источник недоступен';}}
}
void start();
