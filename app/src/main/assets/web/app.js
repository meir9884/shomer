{
const $ = id => document.getElementById(id);
const STATE = {RUNNING:'פועל', STARTING:'מופעל…', WAITING_RETRY:'ממתין לניסיון חוזר', FAILED_OFF:'כבוי אחרי תקלות', DISABLED:'כבוי', OFF:'כבוי'};
const NAMES = {vehicle:'נתוני רכב', health:'שומר בריאות', web:'דשבורד', recorder:'הקלטה', location:'מיקום'};
let rec = null;
const POWER = {ON:'דולק', ACCESSORY:'אביזרים', OFF:'כבוי', UNKNOWN:'לא ידוע'};
let timer = 0;

async function api(path, body) {
  const r = await fetch(path, body ? {method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)} : {});
  let j = {}; try { j = await r.json(); } catch (e) {}
  j._status = r.status; return j;
}

function show(which) { $('login').hidden = which !== 'login'; $('app').hidden = which !== 'app'; }

async function boot() {
  try {
    const s = await api('/api/session');
    if (s.signedIn) { show('app'); poll(); }
    else {
      show('login');
      $('sub').textContent = 'מחובר לרכב';
      if (!s.hasPin) { $('loginMsg').textContent = 'עוד לא נקבע קוד. קבעו קוד במסך של Shomer ברכב, בכפתור "קוד לטלפון".'; }
    }
  } catch (e) { $('sub').textContent = 'אין חיבור לרכב'; setTimeout(boot, 5000); }
}

function render(s) {
  $('sub').textContent = 'מחובר · גרסה ' + s.version;
  const b = $('banner');
  b.className = 'banner' + (s.safeMode ? ' safe' : '');
  b.textContent = s.safeMode ? 'מצב בטוח: Shomer נפל כמה פעמים ברצף, ולכן רק הרכיבים החיוניים פועלים.' : 'Shomer פועל';
  const v = s.vehicle, h = s.health;
  $('power').textContent = POWER[v.power] || v.power;
  $('drive').textContent = 'הילוך ' + v.gear + ' · ' + v.speed + ' קמ״ש';
  $('cpu').textContent = h.systemCpu < 0 ? '—' : h.systemCpu + '%';
  $('cpuMore').textContent = h.systemCpu < 0 ? 'נמדד אחרי הדגימה הראשונה' : 'Shomer ' + h.ownCpu + '% · ' + h.tempC + '°C · ' + h.rssMb + 'MB';
  const ul = $('modules'); ul.textContent = '';
  for (const m of s.modules) {
    const li = document.createElement('li');
    const a = document.createElement('span');
    const dot = document.createElement('i');
    dot.className = 'dot' + (m.state === 'RUNNING' ? '' : m.state === 'FAILED_OFF' || m.state === 'WAITING_RETRY' ? ' bad' : ' off');
    a.append(dot, (NAMES[m.id] || m.id) + ' · ' + (STATE[m.state] || m.state));
    const d = document.createElement('span'); d.className = 'v'; d.textContent = m.detail || '';
    li.append(a, d); ul.append(li);
  }
  rec = s.recorder || null;
  $('rec').hidden = !rec;
  if (rec) {
    $('mic').textContent = 'מיקרופון: ' + (rec.audio ? 'פועל' : 'כבוי');
    $('rev').textContent = 'רוורס מלא: ' + (rec.reverseView ? 'פועל' : 'כבוי');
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
  else { $('loginErr').textContent = r.error || 'לא הצליח'; $('loginErr').hidden = false; }
});
$('logout').addEventListener('click', async () => { await api('/api/logout', {}); clearTimeout(timer); show('login'); });
function recMsg(t) { const m = $('recMsg'); m.textContent = t; m.hidden = !t; }
$('saveClip').addEventListener('click', async () => {
  const r = await api('/api/recorder/save', {});
  recMsg(r.message || r.error || 'לא הצליח');
});
$('mic').addEventListener('click', async () => { if (rec) { await api('/api/recorder/audio', {on: !rec.audio}); poll(); } });
$('rev').addEventListener('click', async () => { if (rec) { await api('/api/recorder/reverse', {on: !rec.reverseView}); poll(); } });
$('stop').addEventListener('click', () => { $('confirm').hidden = false; });
$('stopNo').addEventListener('click', () => { $('confirm').hidden = true; });
$('stopYes').addEventListener('click', async () => {
  $('confirm').hidden = true;
  await api('/api/stop', {});
  clearTimeout(timer);
  $('sub').textContent = 'Shomer נעצר. הפעלה חוזרת מהמסך ברכב.';
  $('app').hidden = true;
});

boot();
}
