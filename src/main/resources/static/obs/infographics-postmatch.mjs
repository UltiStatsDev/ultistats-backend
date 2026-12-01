const metrics = [
  ['accuratePasses', 'Точные пасы'],
  ['inaccuratePasses', 'Неточные пасы'],
  ['blocks', 'Блоки'],
  ['interceptions', 'Перехваты'],
  ['callahans', 'Кэллаханы'],
  ['breaks', 'Брейки'],
];

const count = value => Number.isSafeInteger(value) && value >= 0 ? value : null;
const fraction = value => Number.isFinite(value) && value >= 0 && value <= 1 ? value : null;
const display = value => value === null ? '—' : String(value);
const percentage = value => value === null ? '—' : (value * 100).toFixed(1) + ' %';
const countDuration = 350;
const fillDuration = 1000;
const marks = '!?%@#&';

function fillProgress(elapsed) {
  if (elapsed <= 0) return 0;
  if (elapsed >= fillDuration) return 1;
  // Solve cubic-bezier(0.42, 0, 0.58, 1) for the given time before evaluating its height.
  const time = elapsed / fillDuration;
  let lower = 0, upper = 1;
  for (let i = 0; i < 24; i++) {
    const t = (lower + upper) / 2, u = 1 - t;
    const x = 3 * u * t * (0.42 * u + 0.58 * t) + t ** 3;
    if (x < time) lower = t;
    else upper = t;
  }
  const t = (lower + upper) / 2;
  return t * t * (3 - 2 * t);
}

export function validatePostmatch(value, teams) {
  if (!Array.isArray(value?.teams) || value.teams.length !== teams.length ||
      (value.statsAsOfEventAt !== null && !Number.isFinite(Date.parse(value.statsAsOfEventAt))) ||
      !teams.every((team, index) => team.teamId === value.teams[index]?.teamId)) {
    throw Error('Некорректные данные инфографики');
  }
  return {
    statsAsOfEventAt: value.statsAsOfEventAt,
    teams: value.teams.map(team => ({
      teamId: team.teamId,
      score: count(team.score),
      accuracy: fraction(team.accuracy),
      possession: fraction(team.possession),
      possessionTimeMs: count(team.possessionTimeMs),
      metrics: Object.fromEntries(metrics.map(([key]) => [key, count(team.metrics?.[key])])),
    })),
  };
}

export function renderPostmatch(node, teams, postmatch, elapsed = () => Infinity) {
  const initial = Math.max(0, elapsed());
  const panel = node('div', '', 'postmatch-panel');
  const summary = node('div', '', 'postmatch-summary');
  const comparison = node('div', '', 'postmatch-comparison');
  const fields = [], fills = [];

  function numberField(tag, text, className, obscured, announce = false) {
    const field = node(tag, text, className);
    if (!obscured || initial >= countDuration) return field;

    const visual = node('span');
    visual.setAttribute('aria-hidden', 'true');
    const digits = [];
    for (const ch of text) {
      if (/[0-9]/.test(ch)) {
        const glyph = node('span', '', 'postmatch-scramble-glyph');
        const slot = node('span', '', 'postmatch-scramble-slot');
        slot.append(glyph);
        visual.append(slot);
        digits.push({glyph, ch});
      } else visual.append(ch);
    }
    field.replaceChildren(visual);
    if (announce) field.append(node('span', text, 'postmatch-screen-reader'));
    fields.push({field, text, digits});
    return field;
  }

  function ring(label, value) {
    const group = node('figure', '', 'postmatch-ring-item');
    const circle = node('div', '', 'postmatch-ring');
    const text = percentage(value);
    if (value !== null) fills.push(progress => {
      circle.style.background = `conic-gradient(var(--postmatch-color) ${value * 100 * progress}%, var(--postmatch-track, #344055) 0)`;
    });
    circle.setAttribute('aria-hidden', 'true');
    circle.append(numberField('b', text, 'postmatch-ring-value', value > 0));
    const caption = node('figcaption', label);
    caption.append(node('span', value === null ? ' · Нет данных' : ` · ${text}`, 'postmatch-screen-reader'));
    group.append(circle, caption);
    return group;
  }

  function bar(value, scale) {
    const track = node('div', '', 'postmatch-track');
    const fill = node('span', '', 'postmatch-fill');
    const target = value === null || scale === null ? 0 : value / scale * 100;
    fills.push(progress => { fill.style.width = `${target * progress}%`; });
    track.append(fill);
    return track;
  }

  for (const [index, team] of postmatch.teams.entries()) {
    const side = node('section', '', 'postmatch-side');
    const header = node('div', '', 'postmatch-team');
    const teamName = teams[index].name;
    const name = node('h3', teamName);
    name.title = teamName;
    const result = display(team.score);
    const score = numberField('strong', result, 'postmatch-score', team.score > 0, true);
    score.style.setProperty('--postmatch-score-digits', result.length);
    header.append(name, score);

    const rings = node('div', '', 'postmatch-rings');
    rings.append(ring('Точность передач', team.accuracy), ring('Время владения', team.possession));
    side.append(header, rings);
    summary.append(side);
  }
  const unavailable = postmatch.teams.every(team => team.possession === null);
  summary.append(node('p', unavailable ? 'Нет данных о владении.' : '', 'postmatch-no-possession'));

  for (const [key, name] of metrics) {
    const [left, right] = postmatch.teams.map(team => team.metrics[key]);
    const scale = left === null || right === null ? null : Math.max(1, left, right);
    const spoken = value => value === null ? 'нет данных' : value;
    const row = node('div', '', 'postmatch-row');
    row.setAttribute('role', 'img');
    row.setAttribute('aria-label', `${name} · ${teams[0].name} ${spoken(left)}, ${teams[1].name} ${spoken(right)}`);
    row.append(
      bar(left, scale),
      numberField('b', display(left), 'postmatch-count', left > 0),
      node('h3', name),
      numberField('b', display(right), 'postmatch-count', right > 0),
      bar(right, scale),
    );
    comparison.append(row);
  }
  panel.append(node('h2', 'Итоговый счёт'), summary, comparison);

  function draw(time) {
    if (time >= countDuration) {
      for (const {field, text} of fields) field.textContent = text;
      fields.length = 0;
    }
    const phase = Math.floor(time / 60);
    for (const [index, {digits}] of fields.entries()) {
      const spacing = Math.min(42, countDuration / digits.length);
      digits.forEach(({glyph, ch}, i) => {
        const ready = time >= countDuration - (digits.length - 1 - i) * spacing;
        const value = ready ? ch : marks[(index * 5 + i * 2 + phase * 5) % marks.length];
        if (glyph.textContent !== value) {
          glyph.textContent = value;
          glyph.classList.toggle('postmatch-scramble-mark', !ready);
        }
      });
    }
    const progress = fillProgress(time);
    for (const fill of fills) fill(progress);
  }

  function frame() {
    if (!panel.isConnected) return;
    const time = Math.max(0, elapsed());
    draw(time);
    if (time < fillDuration) requestAnimationFrame(frame);
  }

  draw(initial);
  if (initial < fillDuration) requestAnimationFrame(frame);
  return panel;
}
