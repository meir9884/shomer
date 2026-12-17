{
const $ = id => document.getElementById(id);
const STATE = {RUNNING:'פועל', STARTING:'מופעל…', WAITING_RETRY:'ממתין לניסיון חוזר', FAILED_OFF:'כבוי אחרי תקלות', DISABLED:'כבוי', OFF:'כבוי'};
const NAMES = {vehicle:'נתוני רכב', health:'שומר בריאות', web:'דשבורד', recorder:'הקלטה ומצלמות', location:'מיקום'};
const POWER = {ON:'דולק', ACCESSORY:'אביזרים', OFF:'כבוי', UNKNOWN:'לא ידוע'};
let rec = null, timer = 0, hintT = 0, painting = false;

async function api(path, body) {
  const r = await fetch(path, body ? {method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)} : {});
  let j = {}; try { j = await r.json(); } catch (e) {}
  j._status = r.status; return j;
}
function hint(t) {
  const h = $('hint'); h.textContent = t; h.hidden = !t;
  clearTimeout(hintT); if (t) hintT = setTimeout(() => { h.hidden = true; }, 5000);
}
function show(which) {
  $('login').hidden = which !== 'login'; $('app').hidden = which !== 'app'; $('logout').hidden = which !== 'app';
}

async function boot() {
  try {
    const s = await api('/api/session');
    if (s.signedIn) { show('app'); poll(); loadEvents(); }
    else {
      show('login');
      $('sub').textContent = 'מחובר לרכב';
      if (!s.hasPin) $('loginMsg').textContent = 'עוד לא נקבע קוד. קבעו קוד במסך של Shomer ברכב, בכפתור "קוד לטלפון".';
    }
  } catch (e) { $('sub').textContent = 'אין חיבור לרכב. מנסה שוב…'; setTimeout(boot, 5000); }
}

function render(s) {
  $('sub').textContent = 'מחובר · גרסה ' + s.version;
  $('safe').hidden = !s.safeMode;
  const v = s.vehicle, h = s.health;
  $('state').textContent = s.safeMode ? 'מצב בטוח' : (s.recorder ? 'פועל ומקליט' : 'פועל');
  $('drive').textContent = (POWER[v.power] || v.power) + ' · ' + v.gear + ' · ' + v.speed + ' קמ״ש';
  $('cpu').textContent = h.systemCpu < 0 ? '—' : h.systemCpu + '% · ' + h.tempC + '°C';
  const ul = $('modules'); ul.textContent = '';
  for (const m of s.modules) {
    const li = document.createElement('li');
    const a = document.createElement('span');
    const dot = document.createElement('i');
    dot.className = 'dot' + (m.state === 'RUNNING' ? '' : m.state === 'FAILED_OFF' || m.state === 'WAITING_RETRY' ? ' bad' : ' off');
    a.append(dot, (NAMES[m.id] || m.id) + (m.state === 'RUNNING' ? '' : ' · ' + (STATE[m.state] || m.state)));
    const d = document.createElement('span'); d.className = 'v'; d.textContent = m.detail || '';
    li.append(a, d); ul.append(li);
  }
  rec = s.recorder || null;
  $('rec').hidden = !rec; $('views').hidden = !rec; $('sentry').hidden = !rec; $('tg').hidden = !s.telegram;
  if (rec) { painting = true; $('sentryOn').checked = !!rec.sentry; painting = false; $('sentryState').textContent = 'מצב: ' + (rec.sentryState || '—'); }
  const tg = s.telegram;
  if (tg) {
    $('tgSetup').hidden = tg.configured; $('tgLink').hidden = !tg.configured || tg.linked; $('tgDone').hidden = !tg.linked;
    if (tg.code) $('tgCode').textContent = '/start ' + tg.code;
  }
  if (rec) {
    painting = true;
    $('mic').checked = !!rec.audio;
    const val = {reverse: rec.reverseView, guides: rec.guides !== false, sensors: rec.sensorView !== false};
    document.querySelectorAll('[data-v]').forEach(el => { el.checked = !!val[el.dataset.v]; });
    document.querySelectorAll('#signal button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.s === (rec.signalView || 'side'))));
    painting = false;
  }
  const up = s.uptimeS, hh = Math.floor(up / 3600), mm = Math.floor(up % 3600 / 60);
  $('foot').textContent = 'פועל ' + (hh ? hh + ' שע׳ ' : '') + mm + ' דק׳';
}

async function poll() {
  clearTimeout(timer);
  if (document.hidden) return;
  try {
    const s = await api('/api/status');
    if (s._status === 401) { show('login'); return; }
    render(s);
  } catch (e) { $('sub').textContent = 'החיבור לרכב נותק, מנסה שוב…'; }
  timer = setTimeout(poll, 3000);
}
document.addEventListener('visibilitychange', () => { if (!document.hidden && !$('app').hidden) poll(); });

$('loginForm').addEventListener('submit', async e => {
  e.preventDefault();
  const r = await api('/api/login', {pin: $('pin').value});
  if (r.ok) { $('pin').value = ''; $('loginErr').hidden = true; show('app'); poll(); }
  else { $('loginErr').textContent = r.error || 'הקוד לא נכון. נסו שוב.'; $('loginErr').hidden = false; }
});
$('logout').addEventListener('click', async () => { await api('/api/logout', {}); clearTimeout(timer); show('login'); });
$('saveClip').addEventListener('click', async () => {
  const r = await api('/api/recorder/save', {});
  hint(r.message || r.error || 'לא הצליח');
});
$('mic').addEventListener('change', async e => { if (!painting) { await api('/api/recorder/audio', {on: e.target.checked}); poll(); } });
document.querySelectorAll('[data-v]').forEach(el => el.addEventListener('change', async () => {
  if (painting) return;
  await api('/api/recorder/views', {[el.dataset.v]: el.checked}); poll();
}));
document.querySelectorAll('#signal button').forEach(b => b.addEventListener('click', async () => {
  document.querySelectorAll('#signal button').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
  await api('/api/recorder/views', {signal: b.dataset.s}); poll();
}));
$('sentryOn').addEventListener('change', async e => { if (!painting) { await api('/api/sentry', {on: e.target.checked}); poll(); } });
$('snap').addEventListener('click', async () => {
  $('snap').textContent = 'מצלם…';
  try {
    const r = await fetch('/api/snapshot');
    if (!r.ok) { const j = await r.json().catch(() => ({})); hint(j.error || 'לא הצליח'); }
    else { const img = $('snapImg'); img.src = URL.createObjectURL(await r.blob()); img.hidden = false; }
  } finally { $('snap').textContent = 'תמונה עכשיו מכל המצלמות'; }
});
async function loadEvents() {
  const r = await api('/api/events'); const ul = $('events');
  if (!r.events || !r.events.length) return;
  ul.textContent = '';
  for (const e of r.events.slice(0, 10)) {
    const li = document.createElement('li');
    const a = document.createElement('span'); a.textContent = 'תנועה ליד הרכב';
    const d = document.createElement('span'); d.className = 'v';
    d.textContent = new Date(e.t).toLocaleString('he-IL', {day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit'});
    li.append(a, d); ul.append(li);
  }
}
$('tgSave').addEventListener('click', async () => {
  const r = await api('/api/telegram', {token: $('tgToken').value});
  if (r.error) hint(r.error); else { $('tgToken').value = ''; poll(); }
});
$('tgTest').addEventListener('click', async () => { const r = await api('/api/telegram/test', {}); hint(r.error || 'נשלח'); });
$('tgUnlink').addEventListener('click', async () => { await api('/api/telegram', {unlink: true}); poll(); });
$('stop').addEventListener('click', () => { $('confirm').hidden = false; });
$('stopNo').addEventListener('click', () => { $('confirm').hidden = true; });
$('confirm').addEventListener('click', e => { if (e.target === $('confirm')) $('confirm').hidden = true; });
$('stopYes').addEventListener('click', async () => {
  $('confirm').hidden = true;
  await api('/api/stop', {});
  clearTimeout(timer);
  $('sub').textContent = 'Shomer נעצר. הפעלה חוזרת מהמסך ברכב.';
  $('app').hidden = true; $('logout').hidden = true;
});
boot();
}
