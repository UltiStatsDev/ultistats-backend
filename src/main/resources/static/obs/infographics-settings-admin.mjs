import {readStaffJson} from './staff-reader.mjs';
const path = '/api/v1/obs/infographics/settings';
const gridsPath = '/api/v1/obs/infographics/grids/';
export function mountInfographicsSettings(session, form = document.querySelector('#infographics-settings'), status = document.querySelector('#infographics-status')) {
  const captured = session.capture(), controller = new AbortController();
  const fields = ['rosterPageSeconds','pointPageSeconds','leaderPageSeconds','statsSeconds'];
  const fieldset = form.querySelector('fieldset');
  let stopped = false, unsubscribe = () => {};
  const current = () => !stopped && session.isCurrent(captured);
  const end = () => {
    if (stopped) return;
    stopped = true; controller.abort(); unsubscribe(); fieldset.disabled = true;
    fields.forEach(name => {form.elements[name].value = '';});
    status.textContent = 'Сессия изменилась. Откройте страницу заново';
  };
  unsubscribe = session.subscribe(() => {if (!current()) end();});
  addEventListener('pagehide', end, {once:true});
  const render = value => fields.forEach(name => {form.elements[name].value = value[name];});
  void readStaffJson(session, path, controller.signal).then(value => {
    if (current()) {render(value); fieldset.disabled = false;}
  }).catch(error => {if (current()) status.textContent = error.message;});
  form.addEventListener('submit', async event => {
    event.preventDefault(); if (!current() || fieldset.disabled) return;
    const body = Object.fromEntries(fields.map(name => [name, Number(form.elements[name].value)]));
    if (fields.some(name => form.elements[name].value === '' || !Number.isInteger(body[name]) || body[name] < Number(form.elements[name].min) || body[name] > Number(form.elements[name].max))) {
      status.textContent = 'Проверьте диапазон значений'; return;
    }
    fieldset.disabled = true;
    try {
      const response = await session.protectedFetch(path, {method:'PUT', headers:{'Content-Type':'application/json'},
        signal:AbortSignal.any([controller.signal, AbortSignal.timeout(5000)]), body:JSON.stringify(body)});
      if (!current()) return;
      if ([401,403].includes(response.status)) {end(); return;}
      if (!response.ok) throw Error(`HTTP ${response.status}`);
      const saved = await response.json();
      if (current()) {render(saved); status.textContent = 'Сохранено. Интервалы действуют со следующего показа';}
    } catch (error) {if (current()) status.textContent = error.message;}
    finally {if (current()) fieldset.disabled = false;}
  });
  return end;
}

export function mountPlayerGrids(session, onSaved) {
  const captured = session.capture();
  const status = document.getElementById('player-grid-status');
  const fields = [...document.querySelectorAll('#player-grid-settings fieldset')];
  let matchId, scope, saved;
  const current = request => !request.signal.aborted && session.isCurrent(captured);
  const enable = allowed => fields.forEach(field => {field.disabled=!allowed;});
  function render(value) {
    saved=value;
    fields.forEach(field => field.querySelectorAll('button').forEach(button => {
      button.setAttribute('aria-pressed',String(value?.[field.dataset.gridKind] === button.value));
    }));
  }
  async function save(kind,value) {
    const request=scope, id=matchId;
    if (!request || !current(request) || !saved) return;
    enable(false);status.textContent='Сохранение…';
    try {
      const response=await session.protectedFetch(gridsPath+id,{
        method:'PUT',headers:{'Content-Type':'application/json'},
        signal:AbortSignal.any([request.signal,AbortSignal.timeout(5000)]),body:JSON.stringify({[kind]:value}),
      });
      if (!current(request)) return;
      if ([401,403].includes(response.status)) {end();return;}
      if (!response.ok) throw Error(`HTTP ${response.status}`);
      const next=await response.json();
      if (current(request)) {render(next);status.textContent='Сохранено для следующего показа';onSaved(kind);}
    } catch (error) {if (current(request)) status.textContent=error.message;}
    finally {if (current(request)) enable(true);}
  }
  for (const field of fields) for (const value of ['1x5','2x5','1x7','2x7']) {
    const button=document.createElement('button');
    button.type='button';button.value=value;button.textContent=value.replace('x','×');button.setAttribute('aria-pressed','false');
    button.onclick=()=>void save(field.dataset.gridKind,value);
    field.querySelector('div').append(button);
  }
  function select(id) {
    if (id===matchId) return;
    matchId=id;scope?.abort();enable(false);render(null);
    if (!id) {status.textContent='Выберите матч';return;}
    const request=new AbortController();scope=request;status.textContent='Загрузка настроек матча…';
    void readStaffJson(session,gridsPath+id,request.signal).then(value=>{
      if (current(request)) {render(value);enable(true);status.textContent='';}
    }).catch(error=>{if (current(request)) status.textContent=error.message;});
  }
  let unsubscribe=()=>{};
  const end=()=>{scope?.abort();enable(false);render(null);unsubscribe();};
  unsubscribe=session.subscribe(()=>{if (!session.isCurrent(captured)) end();});
  return {select,end};
}
