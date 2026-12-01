import assert from 'node:assert/strict';
import test from 'node:test';

const endpoint = '/api/v1/obs/palette';
const names = ['background', 'text', 'caption', 'firstTeamAccent', 'secondTeamAccent'];
const pine = {background:'#1B3028', text:'#FCF8EA', caption:'#D1DBCB', firstTeamAccent:'#A3CA84', secondTeamAccent:'#E3A97A'};
const dark = ['#172A36', '#F5FAFB', '#BED1D5', '#6EDAC6', '#FFC181'];
const light = ['#F3F6F4', '#162D36', '#475C65', '#007264', '#A94A16'];
const tick = () => new Promise(resolve => setImmediate(resolve));

test('draft preview, presets, strict local validation, explicit save and reversible mode', async () => {
  const {mountObsPalette} = await import('../../main/resources/static/obs/palette-admin.mjs');
  const form = new EventTarget();
  const fields = {disabled:true};
  const preview = new Map();
  const nodes = {
    fieldset:fields,
    '#palette-mode':{},
    '#palette-status':{},
    '#palette-contrast':{},
    '#palette-preview':{style:{setProperty:(key, value) => preview.set(key, value)}},
  };
  form.querySelector = selector => nodes[selector];
  form.elements = {active:{}, preset:{}};
  for (const key of names) {
    form.elements[key] = {setCustomValidity(message) {this.validation = message;}};
    form.elements[`${key}Picker`] = {};
  }
  form.reportValidity = () => names.every(key => !form.elements[key].validation);
  const requests = [];
  const savedModes = [];
  let saved = {active:false, colors:pine}, valid = true, changed, rejectSave = false;
  const session = {
    capture: () => 'this page',
    isCurrent: captured => captured === 'this page' && valid,
    subscribe: callback => {changed = callback; return () => {};},
    protectedFetch: async (path, init) => {
      assert.equal(path, endpoint);
      requests.push(init.method ?? 'GET');
      if (init.method === 'PUT') {
        if (rejectSave) return new Response(null, {status:500});
        saved = JSON.parse(init.body);
      }
      return new Response(JSON.stringify(saved));
    },
  };
  const fire = (type, target) => {
    const event = new Event(type);
    Object.defineProperty(event, 'target', {value:target});
    form.dispatchEvent(event);
  };
  const values = () => names.map(name => form.elements[name].value.toUpperCase());
  const stop = mountObsPalette(session, form, mode => savedModes.push(mode));
  await tick();
  assert.deepEqual(savedModes, [false]);
  assert.equal(fields.disabled, false);
  assert.deepEqual(values(), Object.values(pine));
  assert.equal(form.elements.active.checked, false);
  assert.match(nodes['#palette-mode'].textContent, /Прежние/);
  for (const [preset, expected] of [['dark', dark], ['light', light], ['pine', Object.values(pine)]]) {
    form.elements.preset.value = preset;
    fire('change', form.elements.preset);
    assert.deepEqual(values(), expected);
  }
  assert.equal(preview.get('--palette-first-accent'), '#A3CA84');
  form.elements.firstTeamAccent.value = '#abc';
  fire('input', form.elements.firstTeamAccent);
  fire('submit', form);
  await tick();
  assert.deepEqual(requests, ['GET']);
  form.elements.firstTeamAccentPicker.value = '#123456';
  fire('input', form.elements.firstTeamAccentPicker);
  assert.equal(preview.get('--palette-first-accent'), '#123456');
  form.elements.active.checked = true;
  assert.match(nodes['#palette-mode'].textContent, /Прежние/);
  assert.deepEqual(requests, ['GET']);
  rejectSave = true;
  fire('submit', form);
  await tick();
  assert.match(nodes['#palette-status'].textContent, /Не удалось/);
  assert.deepEqual(savedModes, [false]);
  rejectSave = false;
  fire('submit', form);
  await tick();
  assert.deepEqual(savedModes, [false, true]);
  assert.deepEqual(saved, {active:true, colors:{...pine, firstTeamAccent:'#123456'}});
  assert.match(nodes['#palette-mode'].textContent, /Общая палитра/);
  form.elements.active.checked = false;
  fire('submit', form);
  await tick();
  assert.deepEqual(savedModes, [false, true, false]);
  assert.deepEqual(saved, {active:false, colors:{...pine, firstTeamAccent:'#123456'}});
  valid = false;
  changed();
  fire('submit', form);
  assert.deepEqual(requests, ['GET', 'PUT', 'PUT', 'PUT']);
  assert.deepEqual(savedModes, [false, true, false]);
  assert.equal(fields.disabled, true);
  stop();
});
