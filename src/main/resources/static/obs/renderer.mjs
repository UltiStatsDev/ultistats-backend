import {maxPhysicalRows,resolveRow} from './feed.mjs';
import {contrast,teamAccent,readableText} from './colors.mjs';
const labels={GOAL:'Гол',BLOCK:'Блок',INTERCEPTION:'Перехват',CALLAHAN:'Кэллахан'};
// Original INTERCEPTION outline: flat disc on the left, upright catching hand on the right.
const paths={GOAL:'M4 12h16m-6-6 6 6-6 6',BLOCK:'M12 3 4 7v5c0 5 8 9 8 9s8-4 8-9V7z',
 INTERCEPTION:'M10 11c0 1-2 1.8-4.5 1.8S1 12 1 11s2-1.8 4.5-1.8S10 10 10 11ZM13 12V6a1.5 1.5 0 0 1 3 0v4-6a1.5 1.5 0 0 1 3 0v6-4a1.5 1.5 0 0 1 3 0v9c0 4-2 6-5 6h-1c-2 0-3-1-4-3l-2-4a1.3 1.3 0 0 1 2-1.5l2 2.5',CALLAHAN:'m13 2-9 12h7l-1 8 10-13h-7z'};
export class Renderer {
 constructor(root,{motion=false}={}) {this.root=root;this.layout=motion ? new EventLogMotion(root) : null;this.nodes=new Map();this.timers=new Set();}
 dispose() {this.layout?.dispose();for(const timer of this.timers)clearTimeout(timer);this.timers.clear();this.nodes.clear();this.root.replaceChildren();}
 render(rows,match,config,autoColors={},timing) {
  this.root.dataset.corner=config.corner;
  const palette=match.palette;
  const background=palette?.background??config.backgroundColor;
  const text=palette?.text??readableText(background,config.textColor);
  const ids=new Set(rows.map(row=>row.key??row.event.id));
  for(const [id,node] of this.nodes) if(!ids.has(id)) {
   this.nodes.delete(id);node.classList.add('leaving');
   if(this.layout)continue;
   const timer=setTimeout(()=>{node.remove();this.timers.delete(timer);},180);this.timers.add(timer);
  }
  for(const entry of rows) {
   const row=resolveRow(entry.event,match);if(!row)continue;
   const identity=entry.key??row.id;
   let node=this.nodes.get(identity);
   if(!node) {node=document.createElement('div');node.className='feed-row';node.dataset.eventId=row.id;this.nodes.set(identity,node);}
   if(entry.kind)node.dataset.kind=entry.kind;
   node.style.backgroundColor=background;
   node.style.color=text;
   const side=(player,which)=>{
    const span=document.createElement('span');span.className=`player ${which}`;
    const accent=palette?.teamAccents[player.teamId]??teamAccent(player.teamId,config.teamColors,autoColors,background);
    span.style.setProperty('--accent',accent);span.textContent=player.label;return span;
   };
   const icon=document.createElementNS('http://www.w3.org/2000/svg','svg');
   icon.setAttribute('viewBox','0 0 24 24');icon.setAttribute('aria-label',labels[row.category]);icon.setAttribute('role','img');
   const title=document.createElementNS(icon.namespaceURI,'title');title.textContent=labels[row.category];
   const path=document.createElementNS(icon.namespaceURI,'path');path.setAttribute('d',paths[row.category]);
   icon.append(title,path);node.replaceChildren(side(row.left,'left'),icon,side(row.right,'right'));
   if(entry.kind==='cancellation') {
    node.style.color=contrast(background,'#ffc0ca')>=4.5
     ? '#ffc0ca' : readableText(background,'#791d32');
    const label=document.createElement('span');label.className='cancel-label';label.textContent=`Отмена: ${labels[row.category]}`;node.prepend(label);
   }
  }
  // Reinserting even the same node restarts its CSS entrance in Chromium.
  // Only insert new/out-of-order rows; leave correctly placed rows connected.
  let cursor=this.root.firstElementChild;
  for(const row of rows) {
   while(cursor?.classList.contains('leaving'))cursor=cursor.nextElementSibling;
   const node=this.nodes.get(row.key??row.event.id);if(!node)continue;
   if(node===cursor)cursor=cursor.nextElementSibling;
   else this.root.insertBefore(node,cursor);
  }
  this.layout?.render(rows.flatMap(row=>{
   const node=this.nodes.get(row.key??row.event.id);
   return node ? [{node,key:row.key??row.event.id,deadline:row.deadline}] : [];
  }),config.corner,timing);
 }
}

const pitch = 58;
const moveTime = 350;
const fadeTime = 300;
const easing = 'cubic-bezier(0.22, 0.75, 0.25, 1)';
const position = (x, y) => `translate(${x}px, ${y}px)`;

class EventLogMotion {
  constructor(root) {
    root.dataset.motion = '';
    this.reduced = matchMedia('(prefers-reduced-motion: reduce)');
    this.states = new Map();
    this.active = [];
    this.corner = '';
    this.reduced.addEventListener('change', this.updatePreference);
  }

  updatePreference = () => {
    if (!this.reduced.matches) return;
    const active = new Set(this.active);
    for (const state of this.states.values()) {
      if (!active.has(state)) this.remove(state);
    }
    this.place(true);
  };

  dispose() {
    this.reduced.removeEventListener('change', this.updatePreference);
    for (const state of this.states.values()) this.remove(state);
    this.active = [];
  }

  remove(state) {
    state.motion?.cancel();
    state.fade?.cancel();
    state.node.remove();
    this.states.delete(state.node);
  }

  move(state, y, enter = false, end) {
    if (state.y === y && !enter) return;
    const {node} = state;
    // Preserve the current screen position when an in-flight displacement gets retargeted.
    const from = enter ? position(innerWidth - node.offsetLeft + 18, y) : getComputedStyle(node).transform;
    const to = position(0, y);
    state.motion?.cancel();
    state.y = y;
    node.style.transform = to;
    if (from === to && !end) return;
    state.motion = node.animate([{transform: from}, {transform: to}], {duration: moveTime, easing});
    if (end) state.motion.onfinish = end;
  }

  expire(state, remaining) {
    const {node} = state;
    // Freeze both axes for the whole fade, even when TTL catches a row mid-movement.
    const current = getComputedStyle(node).transform;
    state.motion?.cancel();
    node.style.transform = current;
    state.fade = node.animate([{opacity: 1}, {opacity: 0}], {duration: fadeTime, easing: 'linear', fill: 'forwards'});
    state.fade.currentTime = fadeTime - remaining;
    state.fade.onfinish = () => {
      this.remove(state);
      this.place();
    };
  }

  place(instant = false) {
    const reserved = new Set([...this.states.values()].filter(state => state.fade).map(state => state.y));
    let y = this.corner.startsWith('BOTTOM')
      ? -pitch * Math.max(0, Math.min(maxPhysicalRows, this.active.length + reserved.size) - 1) : 0;
    for (const state of this.active) {
      while (reserved.has(y)) y += pitch;
      if (instant) {
        state.motion?.cancel();
        state.node.style.transform = position(0, y);
        state.y = y;
      } else {
        this.move(state, y, state.y === undefined);
      }
      y += pitch;
    }
  }

  render(entries, corner, {now, initial, evicted}) {
    const instant = this.reduced.matches || initial || (this.corner && corner !== this.corner);
    this.corner = corner;
    const exitY = corner.startsWith('BOTTOM') ? 76 : maxPhysicalRows * pitch + 34;
    const firstEvictionY = Math.min(...[...this.states.values()]
      .filter(state => evicted?.has(state.key)).map(state => state.y));
    const incoming = new Set(entries.map(({node}) => node));
    this.active = entries.map(({node, key, deadline}) => {
      const state = this.states.get(node) ?? {node, key};
      state.deadline = deadline;
      this.states.set(node, state);
      return state;
    });
    for (const [node, state] of this.states) {
      if (incoming.has(node)) continue;
      if (instant) {
        this.remove(state);
      } else if (!state.fade && !state.exiting) {
        const elapsed = now - state.deadline;
        if (elapsed >= 0 && elapsed < fadeTime) {
          this.expire(state, fadeTime - elapsed);
        } else if (evicted?.has(state.key)) {
          state.exiting = true;
          this.move(state, exitY + state.y - firstEvictionY, false, () => this.remove(state));
        } else {
          this.remove(state);
        }
      }
    }
    this.place(instant);
  }
}
