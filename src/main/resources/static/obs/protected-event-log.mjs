import { parseSource, watchProtectedSource } from "./protected-source-client.mjs";
import { validateEventLog, eventLogMatch } from "./protected-event-log-model.mjs";
import { Feed, maxPhysicalRows } from "./feed.mjs";
import { dominantColor } from "./colors.mjs";
import { Renderer } from "./renderer.mjs";
const root = document.getElementById("feed"),
  status = document.getElementById("status");
const photos = new Map(),
  autoColors = {};
const editor = location.pathname === '/obs-editor/event-log.html';
let editorCurrent = () => false, testUntil = 0;
let generation = 0, tick;
let feed = new Feed(undefined, () => performance.now(), { protected: true }),
  renderer = new Renderer(root, { motion: true }),
  match = null,
  disposed = false,
  stop = () => {};
function reset() {
  testUntil = 0;
  clearTimeout(tick);
  generation++;
  for (const photo of photos.values()) photo.controller.abort();
  photos.clear();
  for (const id of Object.keys(autoColors)) delete autoColors[id];
  renderer.dispose();
  feed = new Feed(undefined, () => performance.now(), { protected: true });
  renderer = new Renderer(root, { motion: true });
  match = null;
  delete root.dataset.corner;
}
function render(initial = false, evicted) {
  clearTimeout(tick);
  if (match && !disposed) {
    const test = editor && editorCurrent() && Date.now() < testUntil;
    const rows = test ? [{event:{id:'preview-test',type:'GOAL',fromParticipantId:'preview-a',toParticipantId:'preview-b'}}] : [];
    const display = test ? {...match,teams:[...match.teams,{teamId:'preview-team',participants:[
      {participantId:'preview-a',kind:'PLAYER',number:22,lastName:'Сартаков',firstName:'Михаил'},
      {participantId:'preview-b',kind:'PLAYER',number:44,lastName:'Братчиков',firstName:'Денис'}]}]} : match;
    const now = feed.serverNow();
    const active = feed.rows(now);
    const shown = test ? [...rows,...active].slice(0,Math.min(maxPhysicalRows,feed.config.maxRows)) : active;
    renderer.render(shown, display, feed.config, autoColors, {now, initial, evicted});
    const next = Math.min(...active.map(row => row.deadline - now), test ? testUntil - Date.now() : Infinity);
    if (Number.isFinite(next)) tick = setTimeout(render, Math.max(1, Math.ceil(next)));
  }
}
function photoSource(value) {
  if (typeof value !== "string") return null;
  try {
    const url = new URL(value, location.origin);
    if (url.origin === location.origin && url.protocol === "https:" && !url.username && !url.password && !url.hash)
      return url.href;
  } catch {}
  return null;
}
async function loadColor(teamId, source, epoch) {
  const state = { source, controller: new AbortController() };
  photos.set(teamId, state);
  const valid = () => !disposed && generation === epoch && photos.get(teamId) === state && !state.controller.signal.aborted;
  const timeout = setTimeout(() => state.controller.abort(), 3000);
  let blobUrl;
  try {
    const response = await fetch(source, {
      credentials: "omit",
      cache: "no-store",
      redirect: "error",
      referrerPolicy: "no-referrer",
      signal: state.controller.signal,
    });
    if (!response.ok || !valid()) return;
    const blob = await response.blob();
    if (!valid()) return;
    blobUrl = URL.createObjectURL(blob);
    const image = new Image();
    image.src = blobUrl;
    await Promise.race([
      image.decode(),
      new Promise((_, reject) => state.controller.signal.addEventListener("abort", () => reject(Error()), { once: true })),
    ]);
    if (!valid()) return;
    const canvas = document.createElement("canvas");
    canvas.width = 64;
    canvas.height = 64;
    const context = canvas.getContext("2d", { willReadFrequently: true });
    context.drawImage(image, 0, 0, 64, 64);
    autoColors[teamId] = dominantColor(context.getImageData(0, 0, 64, 64).data);
    render();
  } catch {
  } finally {
    clearTimeout(timeout);
    if (blobUrl) URL.revokeObjectURL(blobUrl);
  }
}
function accept(snapshot) {
  if (disposed) return;
  if (!snapshot || snapshot.matchId !== match?.matchId) reset();
  if (!snapshot) return;
  if (snapshot.logRevision < feed.revision) return;
  const initial = match === null;
  match = { ...eventLogMatch(snapshot), matchId: snapshot.matchId };
  for (const team of snapshot.teams) {
    const source = photoSource(team.photoUrl),
      previous = photos.get(team.teamId);
    if (previous?.source === source) continue;
    previous?.controller.abort();
    photos.delete(team.teamId);
    delete autoColors[team.teamId];
    if (source) void loadColor(team.teamId, source, generation);
  }
  feed.configure(snapshot.config);
  // Work on copies only; original event identities and canonical payloads remain intact.
  const evicted = feed.reconcile({
    ...snapshot,
    events: snapshot.events.map(displayEvent),
    retractions: snapshot.retractions.map((r) => ({ ...r, event: displayEvent(r.event) })),
  });
  render(initial, evicted);
}
function displayEvent(event) {
  return {
      ...event,
      fromParticipantId: event.fromSlotId ?? event.fromParticipantId,
      toParticipantId: event.toSlotId ?? event.toParticipantId,
  };
}
addEventListener(
  "pagehide",
  () => {
    disposed = true;
    status.textContent = "";
    stop();
    reset();
  },
  { once: true },
);

async function start() {
try {
  const url = new URL(location.href);
  const preview = (url.pathname === '/obs-preview/event-log.html' || editor)
    ? await (await import('./staff-preview.mjs')).openPreview(url, 'event-log', () => disposed) : null;
  if (disposed) preview?.transport.dispose();
  else {
  if (editor) editorCurrent = preview.transport.isCurrent;
  const retryMessage = 'Журнал: переподключение…';
  stop = watchProtectedSource(
    preview?.source ?? parseSource(url, "event-log"),
    accept,
    (message) => {
      if (disposed) return;
      status.textContent = !preview && message === retryMessage ? '' : message;
      if (editor && editorCurrent()) parent.postMessage({type:'obs-status',message:message || 'Синхронизировано',matchId:match?.matchId},location.origin);
    },
    { transport: preview?.transport, validate: validateEventLog, retryMessage },
  );
}
} catch {
  if (disposed) return;
  reset();
  status.textContent = "Некорректная ссылка журнала";
}
}
void start();

if (editor) addEventListener('message', event => {
  if (disposed || !match || !editorCurrent() || event.origin !== location.origin || event.source !== parent || parent === window || event.data?.type !== 'obs-test') return;
  testUntil = Date.now() + feed.config.ttlSeconds * 1000; render();
});
