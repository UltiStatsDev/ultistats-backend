import {readableText,teamAccent} from './colors.mjs';
import {scoreboardTeams} from './scoreboard-model.mjs';
const easing = 'cubic-bezier(.22,.75,.25,1)';
const element=(tag,className,text)=>{const node=document.createElement(tag);node.className=className;if(text!==undefined)node.textContent=text;return node;};
export function createScoreboardBar(snapshot,profile,auto,score = null) {
 const teams=scoreboardTeams(snapshot,profile);
 const plate=(team,side)=>{
  const node=element('div',`scoreboard-team ${side}`);node.dataset.teamId=team.teamId;
  const color=teamAccent(team.teamId,profile.teamColors,auto);
  node.style.setProperty('--scoreboard-team-legacy-background', color);
  node.style.setProperty('--scoreboard-team-legacy-text', readableText(color));
  const logo=element('div','scoreboard-logo');
  const initials=element('span','scoreboard-initials',team.teamName.trim().split(/\s+/u).slice(0,2).map(s=>Array.from(s)[0]??'').join('').toLocaleUpperCase());
  logo.append(initials);
  if(team.photoUrl) {
   const url=new URL(team.photoUrl,location.href);
   if(['http:','https:'].includes(url.protocol)) {
    const image=element('img','');image.alt='';image.src=url.href;
    image.addEventListener('load',()=>{initials.hidden=true;});
    image.addEventListener('error',()=>{image.remove();initials.hidden=false;});logo.append(image);
   }
  }
  const name=element('span','scoreboard-name',team.teamName);name.title=team.teamName;
  node.append(logo,name);return node;
 };
 const bar=element('div','scoreboard-bar');bar.append(plate(teams[0],'left'));
 const middle=element('div','scoreboard-middle');middle.append(score ?? element('span','scoreboard-score',`${teams[0].score} : ${teams[1].score}`));
 bar.append(middle,plate(teams[1],'right'));
 return bar;
}

export function updateScoreboardPalette(root, palette) {
 if (palette) root.dataset.sharedPalette = 'true';
 else delete root.dataset.sharedPalette;
 root.style.setProperty('--scoreboard-background', palette?.background ?? '');
 root.style.setProperty('--scoreboard-text', palette?.text ?? '');
 for (const plate of root.querySelectorAll('.scoreboard-team')) {
  plate.style.setProperty('--scoreboard-team-accent', palette?.teamAccents[plate.dataset.teamId] ?? '');
 }
}

function scoreSlot(teamId) {
 const node = element('span', 'scoreboard-score-slot');
 node.dataset.teamId = teamId;
 const current = element('span', 'scoreboard-score-current');
 node.append(current);
 let outgoing = null;

 function finish() {
  if (!outgoing) return;
  for (const digit of node.children) for (const animation of digit.getAnimations()) animation.cancel();
  outgoing.remove();
  outgoing = null;
 }

 function update(score, accent, animate) {
  node.style.setProperty('--scoreboard-goal-accent', accent);
  const next = String(score);
  const previous = current.textContent;
  if (previous === next) return;
  finish();
  current.textContent = next;
  if (!animate || !previous) return;
  const old = element('span', 'scoreboard-score-outgoing');
  old.dataset.score = previous;
  old.setAttribute('aria-hidden', 'true');
  node.prepend(old);
  outgoing = old;
  const options = { duration: 300, easing };
  old.animate([{ transform: 'translateY(0)' }, { transform: 'translateY(-105%)' }], { ...options, fill: 'forwards' });
  // Resolve the palette on the running animation so a recolor keeps its current position.
  const incoming = current.animate([
   { transform: 'translateY(105%)', color: 'var(--scoreboard-goal-accent)' },
   { transform: 'translateY(0)', color: 'var(--scoreboard-text, #fff)' },
  ], options);
  void incoming.finished.then(() => { if (outgoing === old) finish(); }, () => {});
 }

 return { node, update, finish };
}

export function createScoreboardScore() {
 const node = element('span', 'scoreboard-score scoreboard-score-motion');
 const separator = element('span', 'scoreboard-score-separator', ' : ');
 const slots = new Map();
 function finish() {
  for (const slot of slots.values()) slot.finish();
 }
 function update(snapshot, profile, auto, goals) {
  const teams = scoreboardTeams(snapshot, profile);
  for (const [id, slot] of slots) {
   if (teams.some(team => team.teamId === id)) continue;
   slot.finish();
   slots.delete(id);
  }
  const [left, right] = teams.map(({ teamId, score }) => {
   if (!slots.has(teamId)) slots.set(teamId, scoreSlot(teamId));
   const slot = slots.get(teamId);
   const accent = snapshot.palette?.teamAccents[teamId] ?? teamAccent(teamId, profile.teamColors, auto);
   slot.update(score, accent, goals.has(teamId));
   return slot.node;
  });
  if (node.firstChild !== left || node.lastChild !== right) node.replaceChildren(left, separator, right);
 }
 return { node, update, finish };
}

export function scoreboardNotices(snapshot) {
 const labels={TIMEOUT:'Таймаут',HALFTIME:'Халфтайм',ANNOUNCEMENT:'Объявление'};
 const noticeLabel=pause=>{
  if(pause.type==='TIMEOUT'){
   const name=snapshot.teams.find(team=>team.teamId===pause.teamId)?.teamName;
   if(name?.trim())return `Таймаут «${name}»`;
  }
  return labels[pause.type];
 };
 // Older public snapshots omit activePauses. Never infer a phase from the clock.
 if (snapshot.status === 'FINISHED') return [{ text: 'Матч завершён', type: 'FINISHED' }];
 if (snapshot.status !== 'IN_PROGRESS') return [];
 const notices = new Map();
 for (const pause of snapshot.activePauses ?? []) {
  const text = noticeLabel(pause);
  if (text) notices.set(text, { text, type: pause.type });
 }
 return [...notices.values()];
}

function scoreboardClock() {
 const clock=element('div','scoreboard-clock','00:00');
 clock.setAttribute('aria-label','Время матча');
 return clock;
}

function notice({ text, type }) {
 const node = element('span', 'scoreboard-notice', text);
 node.dataset.type = type;
 node.title = text;
 return node;
}

export function renderScoreboard(root,snapshot,profile=snapshot.profile,auto={}) {
 const bar=createScoreboardBar(snapshot,profile,auto),clock=scoreboardClock();
 const timing=element('div','scoreboard-timing');timing.append(clock);
 timing.append(...scoreboardNotices(snapshot).map(notice));
 root.replaceChildren(bar,timing);root.hidden=false;
 return clock;
}

export function createScoreboardTiming() {
 const node = element('div', 'scoreboard-timing scoreboard-timing-motion');
 const clock = scoreboardClock();
 const slot = element('div', 'scoreboard-notices');
 node.append(clock, slot);
 let current = null;
 let widthMotion = null;

 function cancel() {
  widthMotion?.cancel();
  widthMotion = null;
  for (const label of slot.children) {
   for (const animation of label.getAnimations()) animation.cancel();
  }
 }

 function update(labels, animate) {
  if (animate && labels.length === current?.length && labels.every(({ text }, index) => text === current[index].text)) return;
  // Sample the rendered width and label opacity before canceling an interrupted transition.
  const width = animate ? getComputedStyle(node).width : '';
  const previous = new Map(Array.from(slot.children, label => [
   label.textContent, { label, opacity: animate ? getComputedStyle(label).opacity : '1' },
  ]));
  cancel();
  current = labels;
  const open = labels.length > 0;
  if (open || !animate) slot.replaceChildren(...labels.map(label => previous.get(label.text)?.label ?? notice(label)));
  slot.setAttribute('aria-hidden', String(!open));
  node.style.setProperty('--scoreboard-notice-width', `${open ? slot.offsetWidth : 0}px`);

  for (const label of slot.children) {
   const opacity = open ? '1' : '0';
   const from = previous.get(label.textContent)?.opacity ?? '0';
   label.style.opacity = opacity;
   if (animate && from !== opacity) {
    label.animate([{ opacity: from }, { opacity }], {
     duration: open ? 290 : 160, delay: open && from === '0' ? 40 : 0,
     easing: open ? easing : 'ease-in', fill: 'backwards',
    });
   }
  }
  if (!animate) return;
  const animation = node.animate([{ width }, { width: getComputedStyle(node).width }], {
   duration: 350, easing, fill: 'backwards',
  });
  widthMotion = animation;
  void animation.finished.then(() => {
   if (widthMotion !== animation) return;
   widthMotion = null;
   if (!open) slot.replaceChildren();
  }, () => {});
 }

 return { node, clock, update, cancel };
}
