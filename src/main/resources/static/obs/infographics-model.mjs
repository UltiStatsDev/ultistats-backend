import {validatePostmatch} from './infographics-postmatch.mjs';
import {isValidMatchPalette} from './colors.mjs';

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
const managedPhotoPath = /^\/uploads\/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.(?:jpg|png|webp)$(?!.)/s;
const photoSource = (path, origin) =>
  typeof path === 'string' && origin.startsWith('https://') && managedPhotoPath.test(path) ? origin + path : null;
const invalid = () => { throw Error('Некорректные данные инфографики'); };
export function validateInfographics(value, matchId, origin = globalThis.location?.origin ?? 'https://localhost') {
  if (!value || value.matchId !== matchId || !uuid.test(matchId) || !Number.isFinite(Date.parse(value.serverNow)) ||
      typeof value.presentationRevision !== 'string' || !['PLANNED','IN_PROGRESS','FINISHED'].includes(value.status) ||
      !['ROSTER','LINEUP','HIDDEN'].includes(value.phase?.kind) ||
      !value.settings || ['rosterPageSeconds','pointPageSeconds','leaderPageSeconds'].some(k => !Number.isInteger(value.settings[k]) || value.settings[k] < 2 || value.settings[k] > 15) ||
      !Array.isArray(value.teams) || value.teams.length !== 2 || new Set(value.teams.map(t=>t.teamId)).size !== 2) invalid();
  const kind = value.phase.kind;
  if (value.phase.scheduled != null && typeof value.phase.scheduled !== 'boolean') invalid();
  if (kind === 'HIDDEN') {
    if (value.phase.startedAt !== null) invalid();
  } else if (value.status !== 'IN_PROGRESS' || !Number.isFinite(Date.parse(value.phase.startedAt))) invalid();
  const finished = value.status === 'FINISHED';
  if (finished ? kind !== 'HIDDEN' || value.postmatch == null : value.postmatch != null) invalid();
  const postmatch = finished ? validatePostmatch(value.postmatch,value.teams) : null;
  const stats = value.statsPresentation;
  if (stats != null && (!finished || stats.kind !== 'STATS' ||
      !['AUTO','MANUAL'].includes(stats.origin) || stats.matchId !== matchId || !uuid.test(stats.generation) ||
      !Number.isInteger(stats.pageSeconds) || stats.pageSeconds <= 0 ||
      Date.parse(stats.expiresAt) - Date.parse(stats.startedAt) !== stats.pageSeconds * 1000 ||
      (stats.enterStartedAt != null && Date.parse(stats.startedAt) - Date.parse(stats.enterStartedAt) !== rosterMotionMs))) invalid();
  if (value.phase.lineupStartedAt != null && (!Number.isFinite(Date.parse(value.phase.lineupStartedAt)) ||
      !uuid.test(value.phase.pointId) || !Number.isSafeInteger(value.phase.lineupRevision) ||
      !['CONFIRMED','LEGACY_POINT_OPEN'].includes(value.phase.anchorKind))) invalid();
  if (value.phase.kind === 'LINEUP' && value.phase.lineupStartedAt == null) invalid();
  if (value.phase.pageSeconds != null && (!Number.isInteger(value.phase.pageSeconds) || value.phase.pageSeconds < 2 || value.phase.pageSeconds > 15)) invalid();
  if (value.phase.lineupPageSeconds != null && (!Number.isInteger(value.phase.lineupPageSeconds) || value.phase.lineupPageSeconds < 2 || value.phase.lineupPageSeconds > 15)) invalid();
  const leaderPresentation = validatePresentation(value.leaderPresentation, value.teams, origin);
  const choices = [value.leaderPresentation,value.statsPresentation,value.playerPresentation,value.suppressedPhase];
  if (choices.filter(choice=>choice!=null).length > 1 ||
      (value.suppressedPhase != null && (!['ROSTER','LINEUP'].includes(kind) || value.suppressedPhase !== kind))) invalid();
  const identities = new Set();
  const teams = value.teams.map(team => {
    if (!uuid.test(team.teamId) || typeof team.name !== 'string' || !Array.isArray(team.roster)) invalid();
    const players = (entries, selected = false) => entries.map(player => {
      if (!uuid.test(player.participantId) || (!selected && identities.has(player.participantId)) || typeof player.name !== 'string' ||
          (player.number !== null && (!Number.isSafeInteger(player.number) || player.number < 0))) invalid();
      if (!selected) identities.add(player.participantId);
      if (player.temporary === true && (player.name !== 'Игрок неизвестен' || player.number !== null || player.photoUrl !== null)) invalid();
      return {...player,photoUrl:photoSource(player.photoUrl, origin)};
    });
    if (team.places != null && !Array.isArray(team.places)) invalid();
    const places = players(team.places ?? [], true);
    if (new Set(places.map(p=>p.participantId)).size !== places.length) invalid();
    return {...team,roster:players(team.roster),places};
  });
  if (value.palette != null && !isValidMatchPalette(value.palette,teams.map(team=>team.teamId))) invalid();
  if (value.previewGrids != null && ![value.previewGrids.point,value.previewGrids.roster].every(validGrid)) invalid();
  validatePlayerPresentation(value, teams);
  const exit = value.rosterExit;
  const nextEntry = stats?.enterStartedAt ?? value.playerPresentation?.enterStartedAt ??
    leaderPresentation?.categoryCycles?.[0].enterStartedAt;
  if (exit != null && (!uuid.test(exit.generation) ||
      (exit.kind != null && exit.kind !== 'LEADERS' && (exit.kind !== 'STATS' || !finished)) ||
      (exit.kind === 'LEADERS' ? !categories.includes(exit.category) : exit.category != null) ||
      Date.parse(exit.endsAt) - Date.parse(exit.startsAt) !== rosterMotionMs ||
      Date.parse(exit.startsAt) > Date.parse(value.serverNow) ||
      (nextEntry != null && Date.parse(nextEntry) < Date.parse(exit.endsAt)))) invalid();
  const pullExit = value.recentPointPullExit;
  if (pullExit != null) {
    const now = Date.parse(value.serverNow), endsAt = Date.parse(pullExit.endsAt);
    if (value.status !== 'IN_PROGRESS' || kind !== 'HIDDEN' || exit != null ||
        choices.some(choice=>choice!=null) || !uuid.test(pullExit.generation) ||
        endsAt - Date.parse(pullExit.startsAt) !== rosterMotionMs ||
        now < endsAt || now >= endsAt + pointPullExitCatchUpMs) invalid();
  }
  return {...value,postmatch,teams,leaderPresentation};
}

const rosterMotionMs = 350;
export const pointPullExitCatchUpMs = 1000;
const pageSize = 10;
const legacyPageSize = 5;
const defaultGrid = '2x5';
const validGrid = grid => typeof grid === 'string' && ['1x5','2x5','1x7','2x7'].includes(grid);
const gridCapacity = grid => Number(grid[0]) * Number(grid[2]);
const pageCount = (players, size) => Math.ceil(players.length/size);
const teamPageCount = (teams, size) => Math.max(...teams.map(team=>pageCount(team.roster,size)));
const receiptDuration = command => Date.parse(command.expiresAt) - Date.parse(command.startedAt);
function receiptPageSize(command, teams) {
  if (command.grid != null) return gridCapacity(command.grid);
  // Receipts already recorded with five-card pages retain their original reading duration and slices.
  if (command.origin === 'MANUAL' && receiptDuration(command) !== teamPageCount(teams,pageSize)*command.pageSeconds*1000) {
    return legacyPageSize;
  }
  return pageSize;
}
function validatePlayerPresentation(value, teams) {
  const command = value.playerPresentation;
  if (command == null) return;
  const lineup = command.kind === 'POINT';
  const automatic = command.origin === 'AUTO';
  if ((!lineup && command.kind !== 'ROSTER') || (!automatic && command.origin !== 'MANUAL') ||
      command.matchId !== value.matchId || !uuid.test(command.generation) ||
      (command.grid != null && !validGrid(command.grid)) ||
      !Number.isInteger(command.pageSeconds) || command.pageSeconds < 2 || command.pageSeconds > 15) invalid();
  const enter = Date.parse(command.enterStartedAt);
  const read = Date.parse(command.startedAt);
  const expires = Date.parse(command.expiresAt);
  if (automatic && (!value.phase.scheduled || value.phase.kind !== (lineup ? 'LINEUP' : 'ROSTER') ||
      read !== Date.parse(value.phase.startedAt) || value.status !== 'IN_PROGRESS' || !Number.isFinite(enter))) invalid();
  if (command.enterStartedAt != null && ((!automatic && lineup) || read - enter !== rosterMotionMs)) invalid();
  if (lineup && (value.status !== 'IN_PROGRESS' || !uuid.test(value.phase.pointId) ||
      !Number.isSafeInteger(value.phase.lineupRevision) || value.phase.lineupRevision <= 0)) invalid();
  const playerLists = playerTeams({teams},lineup ? 'LINEUP' : 'ROSTER');
  const pages = teamPageCount(playerLists,receiptPageSize(command,playerLists));
  const duration = expires - read;
  const pageDuration = pages * command.pageSeconds * 1000;
  const validDuration = !automatic ? duration === pageDuration
    : lineup ? value.phase.anchorKind === 'CONFIRMED' && duration >= 5000 && duration <= 10000
    : expires > enter && duration <= pageDuration;
  if ((!pages && (!automatic || !lineup)) || !validDuration) invalid();
}
const categories = ['attack','defense'];
const slotCount = (teams, category) => Math.max(...teams.map(team => team[category].length));
const isCount = value => Number.isSafeInteger(value) && value >= 0;
const components = ['ordinaryAccuratePasses','ratedGoals','assists','blocks','blocksAsMarker','blocksAsFieldPlayer','interceptions','callahans'];
function validatePresentation(command, teams, origin) {
  if (command == null) return command;
  const {generation, startedAt, expiresAt, pageSeconds} = command;
  if (!uuid.test(generation) || !Number.isFinite(Date.parse(startedAt)) ||
      !Number.isInteger(pageSeconds) || pageSeconds < 2 || pageSeconds > 15 ||
      !Array.isArray(command.teams) || command.teams.length !== teams.length) invalid();
  command.teams.forEach((team, i) => {
    if (team.teamId !== teams[i].teamId || !['READY','UNAVAILABLE'].includes(team.state)) invalid();
    for (const category of categories) {
      const leaders = team[category];
      if (!Array.isArray(leaders) || new Set(leaders.map(player => player.participantId)).size !== leaders.length) invalid();
      for (const player of leaders) {
        if (!uuid.test(player.participantId) || typeof player.name !== 'string' ||
            (player.number != null && (!Number.isSafeInteger(player.number) || player.number < 0)) ||
            !Number.isSafeInteger(player.ratingTenths) || player.ratingTenths <= 0 ||
            !player.components || components.some(key => !isCount(player.components[key])) ||
            (player.components.ordinaryPassAttempts != null && !isCount(player.components.ordinaryPassAttempts))) invalid();
      }
    }
  });
  const slots = categories.reduce((sum, category) => sum + slotCount(command.teams, category), 0);
  if (!slots) invalid();
  if (command.categoryCycles == null) {
    if (Date.parse(expiresAt) - Date.parse(startedAt) !== slots * pageSeconds * 1000) invalid();
  } else {
    validateLeaderCycles(command);
  }
  const photos = players => players.map(player => ({...player,photoUrl:photoSource(player.photoUrl, origin)}));
  return {...command,teams:command.teams.map(team => ({...team,attack:photos(team.attack),defense:photos(team.defense)}))};
}

function validateLeaderCycles(command) {
  const {categoryCycles:cycles, teams, startedAt, expiresAt, pageSeconds} = command;
  const populated = categories.filter(category => slotCount(teams,category) > 0);
  if (!Array.isArray(cycles) || cycles.length !== populated.length) invalid();
  let read = Date.parse(startedAt);
  cycles.forEach((cycle, index) => {
    const category = populated[index];
    const leave = read + slotCount(teams,category) * pageSeconds * 1000;
    if (cycle?.category !== category || Date.parse(cycle.enterStartedAt) !== read - rosterMotionMs ||
        Date.parse(cycle.startedAt) !== read || Date.parse(cycle.expiresAt) !== leave ||
        Date.parse(cycle.exitEndsAt) !== leave + rosterMotionMs) invalid();
    read = leave + 2 * rosterMotionMs;
  });
  if (Date.parse(expiresAt) !== read - 2 * rosterMotionMs) invalid();
}

const isOnAir = (command, now) =>
  command && now >= Date.parse(command.startedAt) && now < Date.parse(command.expiresAt);

// Scheduled entry, reading and exit all use the original server epoch.
export function infographicMotion(snapshot, now) {
  const exit = snapshot?.rosterExit;
  if (exit && now < Date.parse(exit.endsAt)) {
    return {phase:'exiting', kind:exit.kind, generation:exit.generation, category:exit.category,
      startsAt:Date.parse(exit.startsAt), endsAt:Date.parse(exit.endsAt)};
  }
  const leaders = snapshot?.leaderPresentation;
  if (leaders?.categoryCycles) {
    const cycle = leaders.categoryCycles.find(cycle => now < Date.parse(cycle.exitEndsAt));
    if (!cycle) return null;
    return panelMotion(leaders.generation, 'LEADERS', cycle.category, cycle, now);
  }
  const command = snapshot?.statsPresentation ?? snapshot?.playerPresentation;
  if (command?.enterStartedAt == null) return null;
  return panelMotion(command.generation, command.kind, undefined, command, now);
}

function panelMotion(generation, kind, category, command, now) {
  const enter = Date.parse(command.enterStartedAt);
  const reading = Date.parse(command.startedAt);
  const leave = Date.parse(command.expiresAt);
  if (now < enter) return {phase:'pending', kind, generation, category, endsAt:enter};
  if (now < reading && now < leave) return {phase:'entering', kind, generation, category, startsAt:enter, endsAt:reading};
  if (now < leave) return {phase:'reading', kind, generation, category, endsAt:leave};
  if (now < leave + rosterMotionMs) return {phase:'exiting', kind, generation, category, startsAt:leave, endsAt:leave+rosterMotionMs};
  return null;
}

export function infographicsPage(snapshot, serverNow) {
  const motion = infographicMotion(snapshot, serverNow);
  if (motion?.phase === 'pending' || motion?.phase === 'exiting') return null;
  const command = snapshot?.leaderPresentation;
  if (motion?.kind === 'LEADERS') {
    const cycle = command.categoryCycles.find(cycle => cycle.category === motion.category);
    return leaderPage(snapshot,command,motion.category,Date.parse(cycle.startedAt),serverNow);
  }
  if (!command?.categoryCycles && isOnAir(command, serverNow)) {
    let read = Date.parse(command.startedAt);
    for (const category of categories) {
      const end = read + slotCount(command.teams,category) * command.pageSeconds * 1000;
      if (serverNow < end) return leaderPage(snapshot,command,category,read,serverNow);
      read = end;
    }
  }
  const stats = snapshot?.statsPresentation;
  if (motion?.kind === 'STATS' || isOnAir(stats, serverNow)) {
    return {...snapshot,phase:{...snapshot.phase,kind:'POSTMATCH'}};
  }
  const players = snapshot?.playerPresentation;
  if (motion || isOnAir(players, serverNow)) {
    const kind = players.kind === 'POINT' ? 'LINEUP' : 'ROSTER';
    const teams = playerTeams(snapshot,kind);
    const page = playerPage(snapshot,kind,teams,serverNow,Date.parse(players.startedAt),players.pageSeconds,
      Date.parse(players.expiresAt), receiptPageSize(players,teams), false, players.grid ?? defaultGrid);
    return {...page,playerGeneration:players.generation};
  }
  return rosterPage(snapshot, serverNow);
}

function leaderPage(snapshot, command, category, read, now) {
  const interval = command.pageSeconds * 1000;
  const page = Math.floor(Math.max(0,now-read) / interval);
  const startsAt = read + page * interval;
  const endsAt = startsAt + rosterMotionMs;
  const slots = slotCount(command.teams,category);
  const nextPageChangeAt = page + 1 < slots || !command.categoryCycles ? startsAt + interval : null;
  const outgoing = [];
  const teams = command.teams.map((team, i) => {
    const leaders = team[category];
    const leader = leaders[Math.min(page,leaders.length-1)];
    const previous = leaders[Math.min(page-1,leaders.length-1)];
    outgoing.push(previous !== leader ? previous ?? null : null);
    return {teamId:team.teamId,name:snapshot.teams[i].name,state:team.state,leader};
  });
  const swipe = page > 0 && now < endsAt ? {startsAt,endsAt,outgoing} : null;
  return {...snapshot,generation:command.generation,category,page,nextPageChangeAt,swipe,teams};
}

// Stable phase epochs govern both polls and reconnects; each team holds its last page within a cycle.
export function rosterPage(snapshot, serverNow) {
  if (!snapshot || snapshot.phase.scheduled || !['ROSTER','LINEUP'].includes(snapshot.phase.kind)) return null;
  const lineup = snapshot.phase.lineupStartedAt != null && serverNow >= Date.parse(snapshot.phase.lineupStartedAt);
  const kind = lineup ? 'LINEUP' : snapshot.phase.kind;
  const startedAt = lineup ? snapshot.phase.lineupStartedAt : snapshot.phase.startedAt;
  const seconds = lineup ? (snapshot.phase.lineupPageSeconds ?? snapshot.phase.pageSeconds ?? snapshot.settings.pointPageSeconds) : (snapshot.phase.pageSeconds ?? snapshot.settings.rosterPageSeconds);
  if (kind === snapshot.suppressedPhase ||
      (kind === 'ROSTER' && snapshot.playerPresentation?.enterStartedAt != null)) return null;
  const teams = playerTeams(snapshot,kind);
  const nextPhase = !lineup && snapshot.phase.lineupStartedAt != null ? Date.parse(snapshot.phase.lineupStartedAt) : Infinity;
  return playerPage(snapshot,kind,teams,serverNow,Date.parse(startedAt),seconds,nextPhase,pageSize,true);
}

function playerTeams(snapshot, kind) {
  return kind === 'LINEUP' ? snapshot.teams.map(team=>({...team,roster:team.places})) : snapshot.teams;
}

export function playerPreviewPage(snapshot, kind, now, startsAt) {
  if (!snapshot) return null;
  const field = kind === 'LINEUP' ? 'point' : 'roster';
  const grid = snapshot.previewGrids?.[field] ?? defaultGrid;
  return playerPage(snapshot,kind,playerTeams(snapshot,kind),now,startsAt,
    snapshot.settings[`${field}PageSeconds`],Infinity,gridCapacity(grid),true,grid);
}

function playerPage(snapshot, kind, teams, now, startsAt, seconds, expiresAt, size, loop = false, grid = defaultGrid) {
  const pages = Math.max(1,teamPageCount(teams,size));
  const interval = seconds*1000;
  const slot = Math.floor(Math.max(0,now-startsAt)/interval);
  const page = loop ? slot % pages : Math.min(slot,pages-1);
  const pageStart = startsAt + slot*interval;
  const next = pageStart + interval;
  const nextPageChangeAt = pages > 1 && (loop || page+1 < pages) && next < expiresAt ? next : null;
  const previousPage = (page+pages-1)%pages;
  const swipeEnd = pageStart+rosterMotionMs;
  const swiping = pages > 1 && slot > 0 && (loop || slot === page) && now < swipeEnd && swipeEnd <= expiresAt;
  const outgoing = [];
  const current = teams.map(team => {
    const lastPage = Math.max(0,pageCount(team.roster,size)-1);
    const first = Math.min(page,lastPage)*size;
    const previous = Math.min(previousPage,lastPage)*size;
    outgoing.push(swiping && previous !== first ? team.roster.slice(previous,previous+size) : null);
    return {...team,total:team.roster.length,first,roster:team.roster.slice(first,first+size)};
  });
  const swipe = swiping ? {startsAt:pageStart,endsAt:swipeEnd,outgoing} : null;
  return {...snapshot,phase:{...snapshot.phase,kind},grid,page,nextPageChangeAt,swipe,teams:current};
}

export class RosterClock {
  constructor(now = () => performance.now()) { this.now = now; this.identity = null; }
  current() { return this.server + Math.max(0, this.now() - this.anchor); }
  accept(value) {
    const identity = value ? value.matchId : null;
    const received = value ? Date.parse(value.serverNow) : 0;
    if (identity !== null && identity === this.identity && received < this.received) return false;
    this.received = received;
    this.server = identity !== null && identity === this.identity ? Math.max(this.current(),received) : received;
    this.anchor = this.now();
    this.identity = identity;
    return true;
  }
}
