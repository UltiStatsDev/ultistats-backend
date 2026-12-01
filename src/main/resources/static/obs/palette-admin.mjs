import {contrast} from './colors.mjs';
import {readStaffJson} from './staff-reader.mjs';

const path = '/api/v1/obs/palette';
const roles = {
  background: '--palette-background', text: '--palette-text', caption: '--palette-caption',
  firstTeamAccent: '--palette-first-accent', secondTeamAccent: '--palette-second-accent',
};
const presets = {
  dark: ['#172A36', '#F5FAFB', '#BED1D5', '#6EDAC6', '#FFC181'],
  light: ['#F3F6F4', '#162D36', '#475C65', '#007264', '#A94A16'],
  pine: ['#1B3028', '#FCF8EA', '#D1DBCB', '#A3CA84', '#E3A97A'],
};
const names = Object.keys(roles);
const isColor = value => typeof value === 'string' && value.length === 7 && /^#[\da-f]{6}$/i.test(value);

export function mountObsPalette(session, form = document.querySelector('#obs-palette'), onSavedMode = () => {}) {
  const captured = session.capture(), controller = new AbortController();
  const fields = form.querySelector('fieldset');
  const mode = form.querySelector('#palette-mode');
  const status = form.querySelector('#palette-status');
  const preview = form.querySelector('#palette-preview');
  const contrastStatus = form.querySelector('#palette-contrast');
  const {active, preset} = form.elements;
  const current = () => !controller.signal.aborted && session.isCurrent(captured);
  let unsubscribe = () => {};
  function stop() {
    if (controller.signal.aborted) return;
    controller.abort();
    unsubscribe();
    fields.disabled = true;
    status.textContent = 'Сессия изменилась. Откройте страницу заново.';
  }
  unsubscribe = session.subscribe(() => {if (!current()) stop();});

  function draftColors() {
    return Object.fromEntries(names.map(name => [name, form.elements[name].value]));
  }

  function paint() {
    const colors = draftColors();
    for (const name of names) {
      const valid = isColor(colors[name]);
      form.elements[name].setCustomValidity(valid ? '' : 'Введите цвет в формате #RRGGBB.');
      if (valid) {
        form.elements[`${name}Picker`].value = colors[name].toLowerCase();
        preview.style.setProperty(roles[name], colors[name]);
      }
    }
    preset.value = Object.keys(presets).find(key =>
      names.every((name, index) => colors[name].toUpperCase() === presets[key][index])) ?? 'custom';
    const {background, text, caption} = colors;
    const low = [background, text, caption].every(isColor) &&
      (contrast(background, text) < 4.5 || contrast(background, caption) < 4.5);
    contrastStatus.textContent = low ? 'Текст сливается с фоном. Проверьте цвета в предпросмотре.' : '';
  }

  function render(saved) {
    if (typeof saved?.active !== 'boolean' || names.some(name => !isColor(saved.colors?.[name]))) {
      throw Error('Не удалось прочитать палитру.');
    }
    active.checked = saved.active;
    mode.textContent = saved.active ? 'Общая палитра включена' : 'Прежние настройки';
    for (const name of names) form.elements[name].value = saved.colors[name];
    paint();
    preview.hidden = false;
    onSavedMode(saved.active);
  }

  void readStaffJson(session, path, controller.signal).then(saved => {
    if (!current()) return;
    render(saved);
    fields.disabled = false;
  }).catch(error => {
    if (current()) status.textContent = `Не удалось загрузить палитру. Откройте страницу заново. (${error.message})`;
  });

  form.addEventListener('change', event => {
    if (!current() || fields.disabled) return;
    if (event.target === preset && Object.hasOwn(presets, preset.value)) {
      names.forEach((name, index) => {form.elements[name].value = presets[preset.value][index];});
      paint();
    }
    if (event.target === preset || event.target === active) status.textContent = 'Изменения не сохранены.';
  });

  form.addEventListener('input', event => {
    if (!current() || fields.disabled) return;
    const name = names.find(key => [form.elements[key], form.elements[`${key}Picker`]].includes(event.target));
    if (!name) return;
    if (event.target === form.elements[`${name}Picker`]) form.elements[name].value = event.target.value.toUpperCase();
    paint();
    status.textContent = 'Изменения не сохранены.';
  });

  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (!current() || fields.disabled) return;
    paint();
    if (!form.reportValidity()) return;
    fields.disabled = true;
    status.textContent = 'Сохранение…';
    try {
      const response = await session.protectedFetch(path, {
        method: 'PUT', headers: {'Content-Type': 'application/json'},
        signal: AbortSignal.any([controller.signal, AbortSignal.timeout(5000)]),
        body: JSON.stringify({active: active.checked, colors: draftColors()}),
      });
      if (!current()) return;
      if ([401, 403].includes(response.status)) {stop(); return;}
      if (!response.ok) throw Error(`HTTP ${response.status}`);
      const saved = await response.json();
      if (current()) {
        render(saved);
        status.textContent = 'Палитра сохранена.';
      }
    } catch (error) {
      if (current()) status.textContent = `Не удалось сохранить палитру. (${error.message})`;
    } finally {
      if (current()) fields.disabled = false;
    }
  });
  return stop;
}
