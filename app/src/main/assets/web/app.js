{
const $ = id => document.getElementById(id);
const STATE = {RUNNING:'פועל', STARTING:'מופעל…', WAITING_RETRY:'ממתין לניסיון חוזר', FAILED_OFF:'כבוי אחרי תקלות', DISABLED:'כבוי', OFF:'כבוי'};
const NAMES = {vehicle:'נתוני רכב', health:'שומר בריאות', web:'דשבורד', recorder:'הקלטה ומצלמות', location:'מיקום', access:'קרבה ונעילה', remote:'גישה מרחוק', relay:'ריליי', cloudlog:'יומן בענן', telegram:'טלגרם', trips:'נסיעות', auto:'אוטומציות', parked:'רשת בחניה', ota:'עדכון גרסה'};
const POWER = {ON:'דולק', ACCESSORY:'אביזרים', OFF:'כבוי', UNKNOWN:'לא ידוע'};
if (typeof CSS === 'undefined' || !CSS.supports || !CSS.supports('inset', '0')) { if (document.documentElement) document.documentElement.classList.add('nogap'); }
let rec = null, timer = 0, hintT = 0, painting = false;
// No ?. or ?? anywhere in these files: the car's own WebView is older and would refuse the whole script.
const or = (v, d) => v == null ? d : v;
const IN_CAR = typeof navigator !== 'undefined' && / ShomerCar/.test(navigator.userAgent || '');
window.shomerVehicle = null;

async function api(path, body) {
  // A read that never answers must not stop the polling loop for good.
  const ctl = !body && typeof AbortController !== 'undefined' ? new AbortController() : null;
  const t = ctl && setTimeout(() => ctl.abort(), 15000);
  try {
    const r = await fetch(path, body ? {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body:JSON.stringify(body)} : ctl ? {signal: ctl.signal} : {});
    let j = {}; try { j = await r.json(); } catch (e) { if (ctl && ctl.signal.aborted) throw e; }
    j._status = r.status; return j;
  } finally { if (t) clearTimeout(t); }
}
function hint(t) {
  const h = $('hint'); h.textContent = t; h.hidden = !t;
  clearTimeout(hintT); if (t) hintT = setTimeout(() => { h.hidden = true; }, 5000);
}
window.shomerUI = {api, hint};
function show(which) {
  if (which === 'app') window.refreshClimate && window.refreshClimate();
  $('login').hidden = which !== 'login'; $('app').hidden = which !== 'app'; $('logout').hidden = which !== 'app';
  if ($('dock')) $('dock').hidden = which !== 'app';
}

/** On the car's own screen there is no PIN: ask the app for a new session, at most once in 10 s. */
function renewInCar() {
  if (!IN_CAR) return false;
  const last = +(sessionStorage.getItem('renew') || 0);
  if (Date.now() - last < 10000) return false;
  sessionStorage.setItem('renew', String(Date.now()));
  $('sub').textContent = 'מתחבר לרכב…';
  location.href = 'shomer://session';
  return true;
}
async function boot() {
  try {
    const s = await api('/api/session');
    // No answer from Shomer itself (the tunnel's own error page, the car asleep or out of signal):
    // never show the login form for that, it would look as if the phone was forgotten.
    if (s._status !== 200 || typeof s.signedIn !== 'boolean') {
      $('sub').textContent = 'הרכב לא עונה כרגע. מנסה שוב…';
      $('offline').hidden = false; $('loginForm').hidden = true; show('login');
      setTimeout(boot, 4000); return;
    }
    $('offline').hidden = true; $('loginForm').hidden = false;
    if (s.signedIn) { show('app'); poll(); loadEvents(); window.loadParks && window.loadParks(); }
    else if (renewInCar()) return;
    else {
      show('login');
      $('sub').textContent = 'מחובר לרכב';
      if (!s.hasPin) $('loginMsg').textContent = 'עוד לא נקבע קוד. קבעו קוד במסך של Shomer ברכב, בכפתור "קוד לטלפון".';
    }
  } catch (e) { $('sub').textContent = 'אין חיבור לרכב. מנסה שוב…'; $('offline').hidden = false; $('loginForm').hidden = true; show('login'); setTimeout(boot, 4000); }
}

function render(s) {
  $('sub').textContent = 'BYD Seal U';
  paintOta(s.ota);
  paintBoot(s.boot);
  paintVr(s.vrAssistant);
  paintHeader(s);
  paintHero(s);
  paintTelemetry(s);
  $('safe').hidden = !s.safeMode;
  const v = s.vehicle, h = s.health;
  window.shomerVehicle = v;
  window.shomerStatus = s;
  window.paintQuickLive && window.paintQuickLive(v);
  $('powerNow').textContent = (POWER[v.power] || 'מצב לא ידוע') + ' · ' + v.gear + ' · ' + new Date().toLocaleTimeString('he-IL');
  $('state').textContent = s.safeMode ? 'מצב בטוח' : (s.recorder && s.recorder.recording ? 'פועל ומקליט' : 'פועל');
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
  if (rec) { painting = true; $('sentryOn').checked = !!rec.sentry; if (!(document.activeElement && document.activeElement.tagName === 'INPUT' && document.activeElement.closest('#sentry'))) { $('sMinSoc').value = or(rec.sentryMinSoc, 10); $('sPre').value = or(rec.sentryPre, 5); $('sPost').value = or(rec.sentryPost, 10); window.paintSchedule && window.paintSchedule(rec.sentrySchedule || ''); } painting = false; $('sentryState').textContent = 'מצב: ' + (rec.sentryState || '—'); }
  const tg = s.telegram;
  if (tg) {
    $('tgSetup').hidden = tg.configured; $('tgLink').hidden = !tg.configured || tg.linked; $('tgDone').hidden = !tg.linked;
    $('tgPairCode').textContent = tg.code ? '/start ' + tg.code : '';
    paintAlerts(tg);
  }
  if (rec) {
    painting = true;
    $('mic').checked = !!rec.audio;
    const camsOff = rec.cameras === 'off' || rec.cameras === 'closing';
    window.shomerCamsOff = camsOff;
    $('camsOn').checked = !camsOff;
    ['saveClip', 'quickClip', 'carClip', 'mic', 'sentryOn'].forEach(id => { if ($(id)) $(id).disabled = camsOff; });
    paintQuality(rec);
    const val = {reverse: rec.reverseView, guides: rec.guides !== false, sensors: rec.sensorView !== false};
    document.querySelectorAll('[data-v]').forEach(el => { el.checked = !!val[el.dataset.v]; });
    document.querySelectorAll('#signal button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.s === (rec.signalView || 'side'))));
    paintViewWindow(rec);
    painting = false;
  }
  const up = s.uptimeS, hh = Math.floor(up / 3600), mm = Math.floor(up % 3600 / 60);
  $('foot').textContent = 'Shomer ' + s.version + ' · פועל ' + (hh ? hh + ' שע׳ ' : '') + mm + ' דק׳';
}

let seenVersion = '';
function paintHeader(s) {
  // The car was updated while this page was open: load the new page, unless a clip is being watched.
  if (seenVersion && s.version && s.version !== seenVersion && $('player').hidden) { location.reload(); return; }
  seenVersion = seenVersion || s.version || '';
  const pill = $('linkPill');
  if (!pill) return;
  const parked = s.vehicle && !s.vehicle.on;
  pill.textContent = parked ? 'חונה' : 'מחובר';
  pill.className = 'pill ' + (parked ? 'warn' : 'ok');
  if ($('verPill')) { $('verPill').hidden = false; $('verPill').textContent = s.version || ''; }
  const soc = s.car && s.car.soc;
  if ($('socPill')) {
    $('socPill').hidden = soc == null;
    if (soc != null) $('socPill').textContent = Math.round(soc) + '%';
  }
}
/** Who opened or locked the car. Every way has its own words, in the list and on the home page. */
const DOOR_BY = {dashboard:'מהאפליקציה', app:'ממסך הרכב', telegram:'מהטלגרם', phone:'אוטומטית, בקרבת הטלפון (בלוטות׳)',
  fob:'אוטומטית, בקרבת השלט', automation:'מאוטומציה', handle:'בידית הדלת', key_button:'בכפתור השלט'};
const DOOR_EV = {auto_lock:'נעילה', manual_lock:'נעילה', auto_unlock:'פתיחה', manual_unlock:'פתיחה', handle_unlock:'פתיחה', key_button_unlock:'פתיחה'};
function doorTitle(event, source) {
  return DOOR_EV[event] && DOOR_BY[source] ? DOOR_EV[event] + ' ' + DOOR_BY[source] : '';
}
/** Only when it explains what the door reads now: a lock by the original key is not ours to sign. */
function doorText(e, locked) {
  if (!e || !DOOR_EV[e.event] || !DOOR_BY[e.source] || locked == null) return '';
  const lock = DOOR_EV[e.event] === 'נעילה';
  if (lock !== locked) return '';
  const d = new Date(e.t), today = new Date().toDateString() === d.toDateString();
  const when = d.toLocaleString('he-IL', today ? {hour:'2-digit', minute:'2-digit'} : {day:'2-digit', month:'2-digit', hour:'2-digit', minute:'2-digit'});
  return (lock ? 'ננעל ' : 'נפתח ') + DOOR_BY[e.source] + ' · ' + when;
}
window.shomerDoor = {doorTitle, doorText};
function paintHero(s) {
  const b = s.body || {}, v = s.vehicle || {}, c = window.lastClimate || {};
  const setDoor = (id, open) => { const el = $(id); if (el) el.classList.toggle('open', open === true); };
  setDoor('doorFL', b.fl); setDoor('doorFR', b.fr); setDoor('doorRL', b.rl); setDoor('doorRR', b.rr);
  trunkOpen = b.trunk == null ? null : b.trunk === true;
  paintTrunk();
  if ($('trunkMark')) $('trunkMark').classList.toggle('open', b.trunk === true);
  if ($('gearPill')) $('gearPill').textContent = (v.gear || '—') + ' · ' + (v.on ? 'דולק' : 'כבוי');
  if ($('lockBadge')) $('lockBadge').textContent = b.locked === true ? 'נעול' : b.locked === false ? 'לא נעול' : 'נעילה לא ידועה';
  if ($('heroTitle')) $('heroTitle').textContent = b.locked === true ? 'הרכב נעול' : b.locked === false ? 'הרכב לא נעול' : 'מצב הנעילה לא ידוע';
  if ($('doorBy')) {
    const t = doorText(s.lastDoor, b.locked);
    $('doorBy').hidden = !t;
    $('doorBy').textContent = t;
  }
  if ($('hvPill')) {
    const charging = !!(s.car && s.car.charging);
    $('hvPill').hidden = !charging;
    $('hvPill').textContent = '⚡ בטעינה';
  }
  const hero = $('hero');
  if (hero) {
    hero.classList.toggle('cool', c.acOn === true && (c.setpoint || 22) <= 21);
    hero.classList.toggle('heat', c.acOn === true && (c.setpoint || 22) >= 24);
  }
  const car = s.car || {};
  if ($('heroSoc')) $('heroSoc').textContent = car.soc != null ? Math.round(car.soc) : '—';
  if ($('heroRange')) {
    const r = [];
    if (car.evRange >= 0) r.push(car.evRange + ' ק״מ חשמלי');
    if (car.fuel >= 0) r.push('דלק ' + car.fuel + '%');
    if (car.soc != null && !window.inCar && innerWidth < 900) r.unshift(Math.round(car.soc) + '% סוללה');
    if (car.charging) r.unshift('בטעינה');
    $('heroRange').textContent = r.join(' · ') || 'סוללה';
  }
  if (hero) hero.classList.toggle('charging', !!car.charging);
  if ($('heroState')) {
    const bits = [];
    if (b.fl || b.fr || b.rl || b.rr) bits.push('דלת פתוחה');
    if (b.trunk) bits.push('תא מטען פתוח');
    $('heroState').classList.toggle('calm', !bits.length);
    $('heroState').textContent = bits.join(' · ') || ((v.on ? 'רכב דולק' : 'רכב כבוי') + ' · ' + (v.gear || ''));
  }
}
const TRUNK = {
  open: '<path d="M4 13v6h16v-6"/><path d="M4 13 16 5.5"/><path d="M20 10.5V4M17.8 6.2 20 4l2.2 2.2"/>',
  close: '<path d="M4 13v6h16v-6"/><path d="M4 13 16 5.5"/><path d="M20 3.5V10M17.8 7.8 20 10l2.2-2.2"/>'
};
let trunkOpen = null, trunkGoal = null;
/** One button for the trunk: it offers what is possible now, and shows the movement from the first moment. */
function paintTrunk() {
  if (trunkGoal && (trunkGoal.open === trunkOpen || Date.now() > trunkGoal.until)) trunkGoal = null;
  const open = trunkOpen === true, moving = !!trunkGoal;
  document.querySelectorAll('.trunk-btn').forEach(b => {
    b.dataset.a = open ? 'tailgate_close' : 'tailgate_open';
    b.dataset.confirm = open ? 'לסגור את תא המטען? ודאו שאין יד או חפץ בדרך.' : 'לפתוח את תא המטען?';
    const text = moving ? (trunkGoal.open ? 'נפתח…' : 'נסגר…') : open ? 'סגירת תא מטען' : 'פתיחת תא מטען';
    const t = b.querySelector('span') || b;
    if (t.textContent !== text) t.textContent = text;
    const i = b.querySelector('svg');
    if (i && i.dataset.s !== String(open)) { i.dataset.s = String(open); i.innerHTML = open ? TRUNK.close : TRUNK.open; }
    b.classList.toggle('open', open);
  });
}
window.trunkMoves = open => { trunkGoal = open == null ? null : {open, until: Date.now() + 16000}; paintTrunk(); };
function paintTelemetry(s) {
  const c = s.car || {}, grid = $('telGrid');
  if (!grid) return;
  const cells = [];
  // Battery, range and fuel live in the hero; the grid keeps the rest.
  if (c.volt12 != null) cells.push(['12V', Number(c.volt12).toFixed(1) + 'V']);
  if (c.odo != null) cells.push(['מד אוץ', Math.round(c.odo).toLocaleString('he-IL') + ' ק״מ']);
  if (c.charging) cells.push(['טעינה', 'פעילה']);
  const ty = (c.tyres || []).filter(x => x > 0);
  if (ty.length) { const lo = Math.min(...ty), hi = Math.max(...ty); cells.push(['צמיגים', lo === hi ? lo + ' kPa' : lo + '–' + hi + ' kPa']); }
  grid.textContent = '';
  cells.forEach(([k, v]) => {
    const d = document.createElement('div');
    const sp = document.createElement('span'); sp.textContent = k;
    const b = document.createElement('b'); b.className = 'num'; b.textContent = v;
    d.append(sp, b); grid.append(d);
  });
  const ring = $('socRing');
  if (ring) {
    ring.hidden = c.soc == null;
    if (c.soc != null) {
      $('socTxt').textContent = Math.round(c.soc) + '%';
      const arc = $('socArc');
      if (arc) arc.style.strokeDashoffset = String(213.6 * (1 - Math.max(0, Math.min(100, c.soc)) / 100));
    }
  }
}

let silent = 0;
async function poll() {
  clearTimeout(timer);
  if (document.hidden) return;
  let answered = false;
  try {
    const s = await api('/api/status');
    answered = true; silent = 0;
    if (s._status === 401) { if (!renewInCar()) show('login'); return; }
    if (s._status !== 200 || !s.vehicle) throw Error('no status');
    render(s);
    if (window.carPaint) window.carPaint(s);
    window.diaryPaint && window.diaryPaint(s);
    if (window.activityChanged) window.activityChanged(s.activityRev);
    window.refreshClimate && window.refreshClimate();
  } catch (e) { window.diaryPaint && window.diaryPaint(null); $('powerNow').textContent = 'אין חיבור'; $('lockState').textContent = 'מצב נעילה לא ידוע'; $('sub').textContent = 'החיבור לרכב נותק, מנסה שוב…'; if ($('linkPill')) { $('linkPill').textContent = 'מנותק'; $('linkPill').className = 'pill bad'; }
    // The core is down: the app shows its start button instead of a dead page.
    if (!answered && ++silent >= 4 && / ShomerCar/.test(navigator.userAgent)) { silent = 0; location.href = 'shomer://retry'; }
  }
  timer = setTimeout(poll, 3000);
}
document.addEventListener('visibilitychange', () => { if (!document.hidden && !$('app').hidden) poll(); });

$('loginForm').addEventListener('submit', async e => {
  e.preventDefault();
  const body = {pin: $('pin').value};
  if (!$('tgCode').hidden && $('tgCode').value) body.code = $('tgCode').value;
  const r = await api('/api/login', body);
  if (r.ok) { $('pin').value = ''; $('tgCode').value = ''; $('tgCode').hidden = true; $('loginErr').hidden = true; show('app'); poll(); }
  else if (r.need === 'code') { $('tgCode').hidden = false; $('tgCode').focus(); $('loginErr').textContent = 'שלחתי לך קוד בטלגרם. הקלד אותו כאן.'; $('loginErr').hidden = false; }
  else { $('loginErr').textContent = r.error || 'הקוד לא נכון. נסו שוב.'; $('loginErr').hidden = false; }
});
$('logout').addEventListener('click', async () => { await api('/api/logout', {}); clearTimeout(timer); show('login'); });
$('saveClip').addEventListener('click', async () => {
  const r = await api('/api/recorder/save', {});
  hint(r.message || r.error || 'לא הצליח');
});
function paintQuality(rec) {
  paintRecNow(rec);
  if (rec.fps == null) return;
  let match = false;
  $('qPreset').querySelectorAll('button').forEach(b => {
    const on = +b.dataset.fps === rec.fps && +b.dataset.mbps === rec.mbps;
    if (on) match = true;
    b.setAttribute('aria-pressed', on);
  });
  $('qSeg').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', +b.dataset.s === rec.segment));
  const gbH = (rec.mbps * 3600 / 8 / 1000).toFixed(1);
  const mbFile = Math.round(rec.mbps * rec.segment / 8);
  $('qInfo').textContent = `${rec.fps} פריימים בשנייה · ${rec.mbps} Mbps · כ-${gbH} GB לשעת נסיעה · כ-${mbFile} MB לקובץ` + (match ? '' : ' · מותאם אישית');
}
$('qPreset').addEventListener('click', async e => {
  const b = e.target.closest('button'); if (!b) return;
  await api('/api/recorder/quality', {fps: +b.dataset.fps, mbps: +b.dataset.mbps}); poll();
});
$('qSeg').addEventListener('click', async e => {
  const b = e.target.closest('button'); if (!b) return;
  await api('/api/recorder/quality', {segment: +b.dataset.s}); poll();
});
function paintRecNow(rec) {
  const f = rec && rec.recording;
  const on = typeof f === 'string' && f.length > 3;
  $('recTag').hidden = !on;
  $('recNow').classList.toggle('on', on);
  if (rec.cameras === 'closing') { $('recNowTxt').textContent = 'המצלמות ייכבו כשהרכב יעמוד ב-P'; return; }
  if (!on) { $('recNowTxt').textContent = rec.cameras === 'off' ? 'המצלמות כבויות ב-Shomer' : 'לא מקליט כרגע'; return; }
  const where = f.startsWith('sd:') ? 'כרטיס SD' : 'זיכרון פנימי';
  const name = f.slice(3), m = name.match(/^(\d\d)(\d\d)(\d\d)/);
  $('recNowTxt').textContent = 'מקליט עכשיו · ' + where + (m ? ' · קובץ מ-' + m[1] + ':' + m[2] : '');
}
window.paintRecNow = paintRecNow;
const gb = x => x >= 100 ? Math.round(x) : x.toFixed(1);
async function loadStorage() {
  const j = await api('/api/recorder/storage', {});
  if (j.totalGb == null) { $('stTxt').textContent = 'המידע על האחסון לא זמין כרגע'; return; }
  const total = j.totalGb || 1, free = j.freeGb, rec = j.recGb, other = Math.max(0, total - free - rec);
  $('stUsed').style.width = (rec / total * 100) + '%';
  $('stOther').style.width = (other / total * 100) + '%';
  $('stTxt').textContent = (j.where === 'sd' ? 'כרטיס SD' : 'זיכרון פנימי (אין כרטיס)') + ' · הקלטות ' + gb(rec) + 'GB · פנוי ' + gb(free) + ' מתוך ' + gb(total) + 'GB';
  $('stWait').hidden = !j.parkedWaiting;
  $('stWait').textContent = j.parkedWaiting + ' אירועי חניה ממתינים בזיכרון הפנימי ויעברו לכרטיס בנסיעה הבאה';
  $('stMax').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', String(+b.dataset.g === j.maxGb)));
  $('stDays').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', String(+b.dataset.d === j.keepDays)));
  $('stProtect').checked = !!j.protectSaved;
}
window.loadStorage = loadStorage;
$('stMax').addEventListener('click', async e => {
  const b = e.target.closest('button'); if (!b) return;
  await api('/api/recorder/storage', {maxGb: +b.dataset.g}); loadStorage(); hint('נשמר');
});
$('stDays').addEventListener('click', async e => {
  const b = e.target.closest('button'); if (!b) return;
  await api('/api/recorder/storage', {keepDays: +b.dataset.d}); loadStorage(); hint('נשמר');
});
$('stProtect').addEventListener('change', async e => {
  await api('/api/recorder/storage', {protectSaved: e.target.checked}); loadStorage(); hint('נשמר');
});
let offPhone = null;
async function checkProx() {
  try {
    const j = await (await fetch('/api/access')).json();
    const saved = j.savedPhones || [];
    const none = (j.autoLock || j.autoUnlock) && !saved.some(p => p.enabled);
    offPhone = none && saved.length === 1 ? saved[0] : null;
    $('proxTxt').textContent = offPhone ? 'נעילה ופתיחה לפי קרבה לא יפעלו: הטלפון ' + (offPhone.name || '') + ' שמור אבל כבוי.'
      : saved.length ? 'נעילה ופתיחה לפי קרבה לא יפעלו: כל הטלפונים השמורים כבויים.'
      : 'נעילה ופתיחה לפי קרבה לא יפעלו: לא נבחר טלפון.';
    $('proxGo').textContent = offPhone ? 'הפעלה' : 'בחירה';
    $('proxWarn').hidden = !none;
  } catch (e) {}
}
checkProx(); setInterval(checkProx, 60000);
window.checkProx = checkProx;
$('proxGo').onclick = async () => {
  if (!offPhone) { if (window.shomerNav) window.shomerNav.open('v-access'); return; }
  const r = await api('/api/access', {togglePhone: {mac: offPhone.mac, enabled: true}});
  hint(r._status === 200 ? 'הטלפון פעיל לנעילה ופתיחה' : (r.error || 'לא הצליח'));
  checkProx();
};
$('camsOn').addEventListener('change', async e => {
  if (painting) return;
  const r = await api('/api/recorder/cameras', {on: e.target.checked});
  hint(r._status !== 200 ? (r.error || 'לא הצליח') : r.cameras === 'on' ? 'המצלמות מופעלות' : 'המצלמות נכבות. בנסיעה: רק אחרי מעבר ל-P');
  poll(); setTimeout(poll, 5000);
});
$('mic').addEventListener('change', async e => { if (!painting) { await api('/api/recorder/audio', {on: e.target.checked}); poll(); } });
document.querySelectorAll('[data-v]').forEach(el => el.addEventListener('change', async () => {
  if (painting) return;
  await api('/api/recorder/views', {[el.dataset.v]: el.checked}); poll();
}));
function paintViewWindow(rec) {
  const size = rec.viewSize || 'full', place = rec.viewPlace || 'right', off = rec.cameras === 'off' || rec.cameras === 'closing';
  document.querySelectorAll('#viewSize button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.z === size)));
  document.querySelectorAll('#viewPlace button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.p === place)));
  $('viewPlaceBox').hidden = size === 'full';
  $('viewTry').disabled = off;
  $('viewNote').textContent = off ? 'המצלמות של Shomer כבויות, ולכן החלון לא יופיע. הבחירה נשמרת לפעם הבאה שהן יודלקו.'
    : size === 'full' ? 'החלון יושב בדיוק על תמונת המצלמה של BYD. הקשה כפולה סוגרת אותו עד הפעם הבאה.'
    : (place === 'free' ? 'החלון במקום שאליו גררת אותו. ' : 'אפשר לגרור את החלון באצבע לכל מקום במסך. ') + 'הקשה כפולה סוגרת אותו עד הפעם הבאה.';
}
document.querySelectorAll('#viewSize button, #viewPlace button').forEach(b => b.addEventListener('click', async () => {
  b.parentElement.querySelectorAll('button').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
  await api('/api/recorder/window', b.dataset.z ? {size: b.dataset.z} : {place: b.dataset.p}); poll();
}));
$('viewTry').addEventListener('click', async () => {
  const r = await api('/api/recorder/window', {try: true});
  hint(r._status === 200 ? 'החלון מופיע במסך הרכב ל־30 שניות' : r.error || 'לא הצליח');
});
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
    else {
      const img = $('snapImg'); img.src = URL.createObjectURL(await r.blob());
      $('snapBox').hidden = false;
    }
  } finally { $('snap').textContent = 'תמונה עכשיו מכל המצלמות'; }
});
async function loadEvents() {
  const r = await api('/api/events'); const ul = $('events');
  if (!r.events || !r.events.length) return;
  ul.textContent = '';
  for (const e of r.events.slice(0, 10)) {
    const li = document.createElement('li');
    const a = document.createElement('span'); a.textContent = (e.name || '').includes('impact') || (e.cam || '') === 'מכה' ? 'מכה ברכב' : 'תנועה ליד הרכב';
    const sb = document.createElement('i');
    const sd = e.storage === 'sd';
    sb.className = 'badge store' + (sd ? ' sd' : ' in');
    sb.textContent = sd ? 'כרטיס SD' : 'אחסון פנימי';
    a.append(sb);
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
function paintAlerts(tg, force) {
  if (!$('tgAlerts')) return;
  if (!force && document.activeElement && document.activeElement.closest && document.activeElement.closest('#tgAlerts')) return;
  const notice = !!tg.notifyNotice, alert = tg.notifyAlert !== false, critical = tg.notifyCritical !== false;
  $('tgNotice').checked = notice; $('tgAlert').checked = alert; $('tgCritical').checked = critical;
  const preset = tg.alertPreset || (notice && alert && critical ? 'all' : !notice && alert && critical ? 'alert' : !notice && !alert && critical ? 'critical' : 'custom');
  document.querySelectorAll('#tgAlertPreset button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.p === preset)));
}
async function saveAlerts(body) {
  const r = await api('/api/telegram', body);
  if (r.error) hint(r.error); else { paintAlerts(r, true); hint('רמת ההתראות נשמרה'); }
}
document.querySelectorAll('#tgAlertPreset button').forEach(b => b.addEventListener('click', () => saveAlerts({preset: b.dataset.p})));
['tgNotice', 'tgAlert', 'tgCritical'].forEach(id => $(id).addEventListener('change', () => saveAlerts({
  notifyNotice: $('tgNotice').checked, notifyAlert: $('tgAlert').checked, notifyCritical: $('tgCritical').checked
})));
$('stop').addEventListener('click', () => { $('confirm').hidden = false; });
$('stopNo').addEventListener('click', () => { $('confirm').hidden = true; });
$('confirm').addEventListener('click', e => { if (e.target === $('confirm')) $('confirm').hidden = true; });
$('stopYes').addEventListener('click', async () => {
  $('confirm').hidden = true;
  await api('/api/stop', {});
  clearTimeout(timer);
  $('sub').textContent = 'Shomer נעצר. הפעלה חוזרת מהמסך ברכב.';
  $('app').hidden = true; $('logout').hidden = true;
  if (/ ShomerCar/.test(navigator.userAgent)) location.href = 'shomer://retry';
});
boot();
}

// ---------- tabs, library, live, player ----------
{
const $ = id => document.getElementById(id);
let lib = null, kind = 'all', liveT = 0;

function tab(name) {
  document.querySelectorAll('#tabs button, #dock button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.tab === name)));
  for (const t of ['home', 'lib', 'trips', 'live', 'settings']) $('tab-' + t).hidden = t !== name;
  clearTimeout(liveT);
  if (window.Live) window.Live.close();
  if (name === 'lib') loadLib();
  if (name === 'live') live();
  if (name === 'trips') window.loadTrips && window.loadTrips();
  if (name === 'settings') window.loadStorage && window.loadStorage();
  window.scrollTo(0, 0);
}
document.querySelectorAll('#tabs button, #dock button').forEach(b => b.addEventListener('click', () => tab(b.dataset.tab)));

function live() {
  if ($('tab-live').hidden || document.hidden) return;
  if (window.Live) window.Live.open();
}

async function loadLib() {
  if (lib) drawLib(); // what is known shows at once, then it is refreshed
  let next = null;
  try { const r = await fetch('/api/library'); next = r.ok ? await r.json() : null; } catch (e) {}
  if (next || !lib) lib = next; // one failed answer does not empty the list
  if (!$('tab-lib').hidden) drawLib();
}
setInterval(() => { if (lib && !document.hidden && !$('tab-lib').hidden && $('player').hidden) loadLib(); }, 120000); // a clip is two minutes
if (window.inCar) setTimeout(() => { if (!lib) loadLib(); }, 4000); // the list is ready before it is asked for
document.querySelectorAll('#libKind button').forEach(b => b.addEventListener('click', () => {
  kind = b.dataset.k;
  document.querySelectorAll('#libKind button').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
  drawLib();
}));
const fmtSize = n => n > 1e9 ? (n / 1e9).toFixed(1) + ' GB' : n > 1e6 ? Math.round(n / 1e6) + ' MB' : Math.max(1, Math.round(n / 1e3)) + ' KB';
// One formatter for all rows: building one per row is slow.
const DATE = new Intl.DateTimeFormat('he-IL', {weekday: 'short', day: 'numeric', month: 'numeric'});
const DAY_HOUR = new Intl.DateTimeFormat('he-IL', {day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit'});
const HOUR = new Intl.DateTimeFormat('he-IL', {hour: '2-digit', minute: '2-digit'});
const fmtTime = t => DAY_HOUR.format(new Date(t));
function storeBadge(storage) {
  const b = document.createElement('i');
  const sd = storage === 'sd';
  b.className = 'badge store' + (sd ? ' sd' : ' in');
  b.textContent = sd ? 'כרטיס SD' : 'אחסון פנימי';
  return b;
}
function paintStore(el, storage) {
  if (!el) return;
  if (storage !== 'sd' && storage !== 'internal') { el.hidden = true; return; }
  el.hidden = false;
  el.className = 'badge store' + (storage === 'sd' ? ' sd' : ' in');
  el.textContent = storage === 'sd' ? 'כרטיס SD' : 'אחסון פנימי';
}
// Small pictures: only for rows on the screen, one after the other, so the car is not asked for many at once.
const picQueue = []; let picBusy = false;
const picSeen = typeof IntersectionObserver === 'undefined' ? null : new IntersectionObserver(es => es.forEach(e => {
  const i = e.target;
  i.near = e.isIntersecting;
  if (i.near && !i.src && picQueue.indexOf(i) < 0) { picQueue.push(i); nextPic(); }
}), {rootMargin: '200px'});
function nextPic() {
  if (picBusy) return;
  let i = null;
  while (picQueue.length && !(i = picQueue.shift()).near) i = null; // scrolled past: skip
  if (!i) return;
  picBusy = true;
  const done = ok => {
    i.onload = i.onerror = null; picBusy = false;
    if (ok) { i.classList.add('ok'); picSeen.unobserve(i); }
    else {
      i.removeAttribute('src'); i.tries = (i.tries || 0) + 1;
      if (i.tries < 4) setTimeout(() => { if (i.near && i.isConnected) { picQueue.push(i); nextPic(); } }, 4000 * i.tries);
    }
    nextPic();
  };
  i.onload = () => done(true); i.onerror = () => done(false);
  i.src = i.dataset.src;
}
function picOf(c) {
  const i = document.createElement('img');
  i.className = 'thumb'; i.alt = '';
  i.dataset.src = (c.photo ? '/api/photo?f=' : '/api/thumb?f=') + encodeURIComponent(c.id) + '&s=' + encodeURIComponent(c.storage || '');
  if (picSeen) picSeen.observe(i);
  return i;
}
function clipLi(c) {
  const li = document.createElement('li');
  const a = document.createElement('span');
  a.textContent = HOUR.format(new Date(c.t));
  const b = document.createElement('i'); b.className = 'badge' + (c.parked ? ' p' : '');
  b.textContent = c.photo ? 'תמונה' : c.id.startsWith('events/') ? 'אירוע' : c.parked ? 'חניה' : 'נסיעה'; a.append(b);
  if (String(c.id).startsWith('saved/')) { const k = document.createElement('i'); k.className = 'badge kept'; k.textContent = '✓ שמור'; a.append(k); }
  a.append(storeBadge(c.storage));
  const d = document.createElement('span'); d.className = 'v';
  d.textContent = DATE.format(new Date(c.t)) + (c.dur ? ' · ' + c.dur + ' שנ׳' : '') + ' · ' + fmtSize(c.size);
  const w = document.createElement('div'); w.className = 'what'; w.append(a, d);
  li.append(picOf(c), w); li.addEventListener('click', () => c.photo ? openPhoto(c) : openPlayer(c)); return li;
}
let drawn = '', drawnKind = '', waiting = [];
/** The first rows now, the rest as the list is scrolled. */
function more(n) { waiting.splice(0, n).forEach(f => $('clips').append(f())); }
window.addEventListener('scroll', () => {
  if (waiting.length && !$('tab-lib').hidden && window.innerHeight + window.scrollY > document.documentElement.scrollHeight - 900) more(40);
}, {passive: true});
/** Every clip of the chosen list, newest first. */
function listOf(l, k) {
  const all = [].concat(l.events || [], l.saved || []);
  (l.days || []).forEach(d => all.push(...(d.clips || [])));
  (l.photos || []).forEach(c => all.push(Object.assign({photo: true}, c)));
  if (k === 'park') return all.filter(c => c.parked && !String(c.id).startsWith('events/'));
  if (k === 'drive') return all.filter(c => !c.photo && !c.parked && /^(rec|saved)\//.test(c.id)).sort((a, b) => b.t - a.t);
  if (k === 'all') return all.sort((a, b) => b.t - a.t);
  return l[k] || [];
}
/** The clip filmed after (1) or before (-1) this one, in the list the user is looking at. */
function beside(c, step) {
  if (!lib || !c) return null;
  const l = (kind === 'days' ? [].concat(...(lib.days || []).map(d => d.clips || [])) : listOf(lib, kind))
    .filter(x => !x.photo).sort((a, b) => a.t - b.t);
  const i = l.findIndex(x => x.id === c.id && x.storage === c.storage);
  if (i >= 0) return l[i + step] || null;
  // just kept, so it left this list: go on from its time
  return (step > 0 ? l.find(x => x.t > c.t) : l.filter(x => x.t < c.t).pop()) || null;
}
/** What there is and where, over the list. With Shomer's cameras off the list only holds old clips. */
function paintWhere() {
  const all = lib ? listOf(lib, 'all') : [], sd = all.filter(c => c.storage === 'sd').length;
  $('libWhere').hidden = !lib;
  $('libWhere').textContent = 'בכרטיס: ' + sd + ' · באחסון הפנימי: ' + (all.length - sd) + (all.length ? ' · ' + fmtSize(all.reduce((n, c) => n + (c.size || 0), 0)) : '')
    + (window.shomerCamsOff ? '. המצלמות של Shomer כבויות, ולכן לא נוספות כאן הקלטות חדשות.' : '');
}
function drawLib() {
  paintWhere();
  const sign = lib && kind + JSON.stringify(kind === 'events' || kind === 'saved' ? lib[kind] : lib);
  if (sign && sign === drawn) return; // nothing new: keep the rows and the place in the list
  const ul = $('clips'), rows = Math.max(40, drawnKind === kind ? ul.children.length : 0);
  drawn = sign || ''; drawnKind = kind; waiting = [];
  ul.textContent = '';
  if (!lib) { ul.innerHTML = '<li class="muted">אין גישה להקלטות עכשיו</li>'; return; }
  const put = c => waiting.push(() => clipLi(c));
  if (kind === 'days') {
    for (const d of lib.days) {
      waiting.push(() => {
        const h = document.createElement('li'); h.className = 'day';
        h.textContent = new Date(d.day).toLocaleDateString('he-IL', {weekday: 'long', day: 'numeric', month: 'numeric'}) + ' · ' + d.clips.length + ' קטעים';
        return h;
      });
      d.clips.forEach(put);
    }
  } else listOf(lib, kind).forEach(put);
  more(rows);
  if (!ul.children.length) ul.innerHTML = '<li class="muted">' + (kind === 'events' ? 'אין אירועים. כש-Sentry יזהה תנועה ליד הרכב, הקליפ יופיע כאן.' : kind === 'saved' ? 'עוד לא נשמרו הקלטות. בנגן לוחצים "שמירה לתמיד", והקליפ יופיע כאן.' : 'אין כאן עדיין הקלטות') + '</li>';
}

// Player: WebGL draws the 2x2 grid video, one camera, optionally straightened (fisheye removed).
const v = window.carVideo || $('pVideo'), cv = $('pCanvas');
let gl = null, prog = null, tex = null, cur = null, cam = 'all', raf = 0, dragging = false;
const VS = 'attribute vec2 p;varying vec2 uv;void main(){uv=vec2(p.x*.5+.5,.5-p.y*.5);gl_Position=vec4(p,0.,1.);}';
const FS = `precision highp float;varying vec2 uv;uniform sampler2D t;uniform vec4 tile;uniform float s;
const vec2 C=vec2(636.4,497.5);const float F=350.66;const float K1=1.9009;const float K2=-1.3351;
void main(){vec2 q=uv*vec2(1280.,960.);vec2 d=q-C;float r=length(d);vec2 src=q;
if(s>0.5&&r>0.001){float th=atan(r/(F*1.7));float rd=F*th*(1.+K1*th*th+K2*th*th*th*th);src=C+d/r*rd;}
vec2 st=src/vec2(1280.,960.);if(st.x<0.||st.y<0.||st.x>1.||st.y>1.){gl_FragColor=vec4(0.,0.,0.,1.);return;}
gl_FragColor=texture2D(t,tile.xy+st*tile.zw);}`;
function initGl() {
  gl = cv.getContext('webgl'); if (!gl) return;
  const sh = (ty, src) => { const o = gl.createShader(ty); gl.shaderSource(o, src); gl.compileShader(o); return o; };
  prog = gl.createProgram(); gl.attachShader(prog, sh(gl.VERTEX_SHADER, VS)); gl.attachShader(prog, sh(gl.FRAGMENT_SHADER, FS)); gl.linkProgram(prog);
  gl.useProgram(prog);
  const b = gl.createBuffer(); gl.bindBuffer(gl.ARRAY_BUFFER, b); gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1,1,-1,-1,1,1,1]), gl.STATIC_DRAW);
  const l = gl.getAttribLocation(prog, 'p'); gl.enableVertexAttribArray(l); gl.vertexAttribPointer(l, 2, gl.FLOAT, false, 0, 0);
  tex = gl.createTexture(); gl.bindTexture(gl.TEXTURE_2D, tex);
  for (const [k, val] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, k, val);
}
// What the car was doing at this second of the clip, from the data file beside it.
let rows = [], rowAt = -1;
async function loadData(c) {
  rows = []; rowAt = -1; $('pData').hidden = true;
  let got = [];
  try {
    const r = await fetch('/api/videodata?' + clipQuery(c));
    if (r.ok) (await r.text()).split('\n').forEach(l => { try { got.push(JSON.parse(l)); } catch (e) {} });
  } catch (e) {}
  if (cur === c) rows = got.filter(x => x && x.t);
}
/** Short facts for one line of data; [text, kind]. What the car did not report is left out. */
function facts(d) {
  const out = [];
  if (d.speed != null) out.push([d.speed + ' קמ״ש', 'big']);
  if (d.gear) out.push([d.gear, '']);
  if (d.gas != null) out.push(['גז ' + d.gas + '%', d.gas > 0 ? 'on' : '']);
  if (d.brake != null) out.push(['ברקס ' + d.brake + '%', d.brake > 0 ? 'stop' : '']);
  if (d.high === 1) out.push(['אור גבוה', 'on']);
  else if (d.low === 1) out.push(['אור נמוך', 'on']);
  else if (d.low === 0) out.push(['אורות כבויים', '']);
  if (d.fog === 1) out.push(['ערפל', 'on']);
  const turn = {LEFT: 'איתות שמאלה', RIGHT: 'איתות ימינה', HAZARD: 'אורות חירום'}[d.turn];
  if (turn) out.push([turn, 'turn']);
  if (d.belt && d.belt[0] === 1) out.push(['נהג חגור', '']);
  if (d.belt && d.belt[0] === 0) out.push(['נהג לא חגור', 'stop']);
  return out;
}
function paintData() {
  if (!rows.length) return;
  const t = rows[0].t + v.currentTime * 1000;
  let i = Math.max(0, Math.min(rows.length - 1, Math.floor(v.currentTime)));
  while (i > 0 && rows[i].t > t) i--;
  while (i < rows.length - 1 && rows[i + 1].t <= t) i++;
  if (i === rowAt) return;
  rowAt = i;
  const box = $('pData'); box.textContent = ''; box.hidden = false;
  facts(rows[i]).forEach(f => { const s = document.createElement('span'); s.className = f[1]; s.textContent = f[0]; box.append(s); });
}
function progress() {
  paintData();
  if (v.duration) { $('pSeek').value = Math.round(v.currentTime / v.duration * 1000); $('pTime').textContent = mmss(v.currentTime) + (v.native ? ' / ' + mmss(v.duration) : ''); }
}
const mmss = t => Math.floor(t / 60) + ':' + String(Math.floor(t % 60)).padStart(2, '0');
function draw() {
  raf = requestAnimationFrame(draw);
  if (v.native) { if (!dragging) progress(); return; } // the app draws the picture itself
  if (!gl || v.readyState < 2) return;
  const single = cam !== 'all', aspect = single ? 4 / 3 : v.videoWidth / v.videoHeight || 4 / 3;
  const W = cv.clientWidth * devicePixelRatio, H = cv.clientHeight * devicePixelRatio;
  let w = W, h = W / aspect; if (h > H) { h = H; w = H * aspect; }
  if (cv.width !== W || cv.height !== H) { cv.width = W; cv.height = H; }
  gl.viewport((W - w) / 2, (H - h) / 2, w, h); gl.clearColor(0.04, 0.06, 0.09, 1);
  gl.bindTexture(gl.TEXTURE_2D, tex); gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGB, gl.RGB, gl.UNSIGNED_BYTE, v);
  const i = single ? +cam : 0;
  gl.uniform4f(gl.getUniformLocation(prog, 'tile'), single ? (i % 2) * .5 : 0, single ? Math.floor(i / 2) * .5 : 0, single ? .5 : 1, single ? .5 : 1);
  gl.uniform1f(gl.getUniformLocation(prog, 's'), single && $('pStraight').checked ? 1 : 0);
  gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  progress();
}
function clipQuery(c) {
  return 'f=' + encodeURIComponent(c.id) + (c.storage ? '&s=' + encodeURIComponent(c.storage) : '');
}
const SPEEDS = [1, 1.5, 2, 0.5]; // each press takes the next
let speed = 1;
window.openClip = c => openPlayer(c);
function openPlayer(c) {
  cur = c; if (!gl && !v.native) initGl();
  $('pTitle').textContent = fmtTime(c.t) + (c.size ? ' · ' + fmtSize(c.size) : '');
  paintStore($('pStore'), c.storage);
  $('pPhoto').hidden = true; $('pPhoto').removeAttribute('src');
  cv.hidden = false;
  $('player').hidden = false; // the app's player takes its place on screen from the canvas
  $('player').classList.remove('photo');
  v.src = '/api/video?' + clipQuery(c);
  v.defaultPlaybackRate = v.playbackRate = speed;
  if (v.native) v.show(cam, $('pStraight').checked);
  $('pDl').href = v.src + '&dl=1';
  paintKeep(c); loadData(c);
  $('pPrev').disabled = !beside(c, -1); $('pNext').disabled = !beside(c, 1);
  document.querySelector('.pctl').hidden = false;
  $('player').hidden = false; v.play().catch(() => {}); cancelAnimationFrame(raf); draw();
}
function openPhoto(c) {
  cur = c;
  $('pTitle').textContent = fmtTime(c.t) + ' · ' + fmtSize(c.size);
  paintStore($('pStore'), c.storage);
  v.pause(); v.removeAttribute('src');
  cv.hidden = true; rows = []; $('pData').hidden = true;
  $('pPhoto').hidden = false;
  $('pPhoto').src = '/api/photo?' + clipQuery(c);
  $('pKeep').hidden = true;
  $('pDl').href = $('pPhoto').src + '&dl=1';
  document.querySelector('.pctl').hidden = true;
  $('player').classList.add('photo');
  $('player').hidden = false;
  cancelAnimationFrame(raf);
}
function closePlayer() {
  $('player').hidden = true; v.pause(); v.removeAttribute('src'); v.load();
  $('pPhoto').hidden = true; $('pPhoto').removeAttribute('src'); cv.hidden = false;
  document.querySelector('.pctl').hidden = false;
  cancelAnimationFrame(raf);
}
$('pClose').addEventListener('click', closePlayer);
$('pPlay').addEventListener('click', () => v.paused ? v.play() : v.pause());
v.addEventListener('play', () => $('pPlay').textContent = '❚❚'); v.addEventListener('pause', () => $('pPlay').textContent = '▶');
const go = step => { const c = beside(cur, step); if (c) openPlayer(c); };
const skip = s => { if (v.duration) v.currentTime = Math.max(0, Math.min(v.duration - 0.3, v.currentTime + s)); };
$('pPrev').addEventListener('click', () => go(-1));
$('pNext').addEventListener('click', () => go(1));
$('pSpeed').addEventListener('click', () => {
  speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.length];
  v.defaultPlaybackRate = v.playbackRate = speed; $('pSpeed').textContent = speed + '×';
});
$('pBack').addEventListener('click', () => skip(-10));
$('pFwd').addEventListener('click', () => skip(10));
v.addEventListener('ended', () => { if (!$('player').hidden) go(1); }); // runs on, like one long film
$('pSeek').addEventListener('input', e => { dragging = true; if (v.duration) v.currentTime = e.target.value / 1000 * v.duration; });
$('pSeek').addEventListener('change', () => { setTimeout(() => { dragging = false; }, 300); });
$('pStraight').addEventListener('change', () => { if (v.native) v.show(cam, $('pStraight').checked); });
document.querySelectorAll('#pCam button').forEach(b => b.addEventListener('click', () => {
  cam = b.dataset.c; document.querySelectorAll('#pCam button').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
  if (v.native) v.show(cam, $('pStraight').checked);
}));
v.addEventListener('error', () => {
  if (v.native) { window.shomerUI.hint('לא הצלחתי לנגן את ההקלטה. אפשר לנסות שוב, או קטע אחר.'); return; }
  const h = $('hint'); h.textContent = 'הדפדפן לא מצליח לנגן את הקובץ (HEVC). אפשר להוריד ולפתוח בנגן.'; h.hidden = false; });
async function act(path) {
  const r = await fetch(path, {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({f: cur.id, s: cur.storage})});
  if (r.ok) { closePlayer(); loadLib(); }
}
function paintKeep(c) {
  const kept = c.id.startsWith('saved/');
  $('pKeep').hidden = false; $('pKeep').disabled = kept;
  $('pKeep').textContent = kept ? '✓ שמור לתמיד' : 'שמירה לתמיד';
}
/** Keeps the clip and goes on playing it. */
$('pKeep').addEventListener('click', async () => {
  const c = cur, b = $('pKeep');
  b.disabled = true;
  let ok = false;
  try { ok = (await fetch('/api/library/keep', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({f: c.id, s: c.storage})})).ok; } catch (e) {}
  if (ok) {
    if (lib) {
      const rest = l => (l || []).filter(x => x !== c);
      lib.events = rest(lib.events); (lib.days || []).forEach(d => { d.clips = rest(d.clips); });
      lib.saved = [c].concat(rest(lib.saved)).sort((x, y) => y.t - x.t);
    }
    c.id = 'saved/' + c.id.slice(c.id.indexOf('/') + 1).replace('/', '_');
    drawLib();
  } else window.shomerUI.hint('השמירה לא הצליחה. אפשר לנסות שוב.');
  if (cur === c) { paintKeep(c); $('pDl').href = '/api/video?' + clipQuery(c) + '&dl=1'; }
});
$('pDel').addEventListener('click', () => { if (confirm('למחוק את הקליפ? אי אפשר לשחזר.')) act('/api/library/delete'); });
}

// ---------- car controls ----------
{
const $ = id => document.getElementById(id);
const {api, hint} = window.shomerUI;
let temp = 22, lastClimate = null;
window.b64url = b64url;
window.unb64url = unb64url;
function b64url(buf) {
  const b = btoa(String.fromCharCode(...new Uint8Array(buf)));
  return b.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}
function unb64url(s) {
  const p = s.replace(/-/g, '+').replace(/_/g, '/');
  const bin = atob(p + '==='.slice((p.length + 3) % 4));
  const o = new Uint8Array(bin.length); for (let i = 0; i < bin.length; i++) o[i] = bin.charCodeAt(i); return o;
}
async function bioAssert() {
  const opt = await (await fetch('/api/bio/assert/options', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: '{}'})).json();
  if (opt.error) throw new Error(opt.error);
  const cred = await navigator.credentials.get({publicKey: {
    challenge: unb64url(opt.challenge), rpId: opt.rpId, timeout: opt.timeout || 60000,
    userVerification: 'required',
    allowCredentials: (opt.allowCredentials || []).map(c => ({type: 'public-key', id: unb64url(c.id)}))
  }});
  return {
    id: cred.id,
    clientDataJSON: b64url(cred.response.clientDataJSON),
    authenticatorData: b64url(cred.response.authenticatorData),
    signature: b64url(cred.response.signature)
  };
}
async function control(action, value) {
  const body = {action, value};
  const send = async () => {
    const r = await fetch('/api/control', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify(body)});
    const j = await r.json().catch(() => ({}));
    return {r, j};
  };
  let {r, j} = await send();
  if (j.need === 'bio') {
    try { body.bio = await bioAssert(); ({r, j} = await send()); }
    catch (e) { j = {error: e.message || 'האישור הביומטרי בוטל'}; r = {ok: false}; }
  }
  const message = j.message || j.error || 'לא התקבל אישור מהרכב';
  hint(message);
  return {ok: r.ok && j.ok === true, message};
}
let tT = 0, readId = 0;
/**
 * What was pressed shows at once; the car's answer comes later. `want` holds the pressed values and covers the
 * readings until the car reports the same value, refuses, or 2.5 s passed after it accepted.
 */
const want = {};
let lastReal = null, seq = 0;
function merged(real) {
  const o = Object.assign({}, real || {});
  Object.keys(want).forEach(k => { o[k] = want[k].v; });
  return o;
}
function expect(values, id) {
  Object.keys(values).forEach(k => { want[k] = {v: values[k], id, until: 0}; });
  repaint();
}
function settle(id, ok) {
  Object.keys(want).forEach(k => {
    if (want[k].id !== id) return;
    if (ok) want[k].until = Date.now() + 2500; else delete want[k];
  });
  if (!ok) repaint();
}
function repaint() {
  const j = merged(lastReal);
  if (!Object.keys(j).length) return;
  lastClimate = window.lastClimate = j;
  if (j.setpoint) temp = j.setpoint;
  paintTemp(j.setpoint ? temp : null);
  $('climState').textContent = 'מזגן · ' + (j.acOn === undefined ? 'לא ידוע' : j.acOn ? 'פועל' : 'כבוי') +
    (j.fan != null ? ' · מאוורר ' + j.fan : '') + ' · ' + clock(Date.now());
  $('fanLevels').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', String(+b.textContent === j.fan)));
  paintSeats(j);
  paintQuickLive();
}
function paintQuickLive(passed) {
  const v = passed || window.shomerVehicle;
  const j = lastClimate;
  const power = v ? (v.on ? 'רכב דולק' : (v.power === 'ACCESSORY' ? 'מצב אביזרים' : v.power === 'OFF' ? 'רכב כבוי' : 'מצב לא ידוע')) : 'מצב לא ידוע';
  const lock = !lastReal || lastReal.locked === undefined ? 'נעילה לא ידועה' : lastReal.locked ? 'נעול' : 'לא נעול'; // never a guess
  let ac = 'מזגן לא ידוע';
  if (j && j.acOn === true) ac = 'מזגן פועל' + (j.setpoint ? ' · ' + j.setpoint + '°' : '') + (j.fan != null ? ' · מאוורר ' + j.fan : '');
  else if (j && j.acOn === false) ac = 'מזגן כבוי';
  $('quickLive').textContent = power + ' · ' + lock + ' · ' + ac;
  const acb = $('quickAc');
  if (acb && acb.dataset) {
    const on = !!(j && j.acOn === true);
    acb.dataset.a = on ? 'ac_off' : 'ac_on';
    acb.classList.toggle('on', on);
    $('quickAcTxt').textContent = on ? 'כיבוי מזגן' : 'הפעלת מזגן';
    $('quickAcSub').textContent = on ? (j.setpoint ? j.setpoint + '°' : 'פועל') : j && j.acOn === false ? 'כבוי' : '';
  }
  document.querySelectorAll('#app .ctl .btn[data-a="ac_on"]').forEach(b => b.classList.toggle('on', !!(j && j.acOn === true)));
  document.querySelectorAll('#app .ctl [data-a="lock"]').forEach(b => b.classList.toggle('on', !!(j && j.locked === true)));
  document.querySelectorAll('#app .ctl [data-a="power_on"]').forEach(b => b.classList.toggle('on', !!(v && v.on === true)));
}
window.paintQuickLive = paintQuickLive;
function paintSeats(j) {
  const map = {seat_heat_driver: j.heatDriver, seat_heat_passenger: j.heatPassenger, seat_vent_driver: j.ventDriver, seat_vent_passenger: j.ventPassenger};
  document.querySelectorAll('#app [data-seat]').forEach(seg => {
    const v = map[seg.dataset.seat];
    seg.querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed', String(v != null && +b.dataset.v === v)));
  });
  if (j.wheelHeat !== undefined) $('wheelHeat').checked = !!j.wheelHeat;
  if (j.mirrorsAuto !== undefined) $('mirAuto').checked = !!j.mirrorsAuto;
}
async function climate() {
  const id = ++readId;
  try {
    const j = await api('/api/climate');
    if (id !== readId) return;
    if (j._status !== 200) throw Error();
    lastReal = j;
    Object.keys(want).forEach(k => { const w = want[k]; if (w.until && (j[k] === w.v || Date.now() > w.until)) delete want[k]; });
    repaint();
    $('lockState').textContent = 'דלת הנהג · ' + (j.locked === undefined ? 'לא ידוע' : j.locked ? 'נעולה' : 'לא נעולה') + ' · ' + clock(Date.now());
  } catch (e) {
    if (id !== readId) return;
    lastReal = null;
    lastClimate = null;
    $('climState').textContent = 'אין נתוני מיזוג עדכניים';
    $('lockState').textContent = 'מצב הדלתות אינו ידוע';
    paintTemp(null);
    $('fanLevels').querySelectorAll('button').forEach(b => b.setAttribute('aria-pressed','false'));
    paintQuickLive();
  }
}
/**
 * Commands wait in a lane, one lane per device, so a slow one (unlock, trunk) never holds the others and the
 * order is kept. A newer press replaces one of the same kind that was not sent yet: the last choice wins.
 */
const lanes = {};
const laneOf = a => a.startsWith('ac_') ? 'ac' : a === 'lock' || a === 'unlock' ? 'lock' : a.startsWith('tailgate_') ? 'trunk' : a;
const kindOf = a => a === 'ac_on' || a === 'ac_off' ? 'ac_power' : a;
function issue(action, value, button, expected) {
  const name = laneOf(action), lane = lanes[name] || (lanes[name] = {next: [], now: null});
  const id = ++seq;
  if (expected) expect(expected, id);
  return new Promise(done => {
    const kind = kindOf(action);
    lane.next = lane.next.filter(c => {
      if (c.kind !== kind && kind !== 'ac_preset') return true;
      c.done({ok: true, skipped: true, message: ''});
      return false;
    });
    lane.next.push({action, value, button: expected ? null : button, id, kind, done, ac: name === 'ac'});
    if (!lane.now) runLane(lane);
  });
}
async function runLane(lane) {
  while (lane.next.length) {
    const c = lane.now = lane.next.shift();
    const mark = on => { if (c.button && c.button.classList) c.button.classList.toggle('pending', on); };
    let result;
    mark(true);
    try { result = await control(c.action, c.value); }
    catch (e) {
      result = {ok: false, message: 'החיבור נותק. יש לבדוק את מצב הרכב לפני ניסיון נוסף'};
      hint(result.message);
    }
    mark(false);
    settle(c.id, result.ok);
    if (c.ac) $('prepFeedback').textContent = result.message;
    c.done(result);
  }
  lane.now = null;
  climate();
  setTimeout(climate, 1500);
  if (window.loadActivity) window.loadActivity();
}
$('climRefresh').onclick = climate;
const PRESET = {1: [19, 5], 2: [22, 2], 3: [25, 3]};
$('prep').querySelectorAll('button').forEach(b => b.onclick = () => {
  const p = PRESET[b.dataset.mode], v = window.shomerVehicle;
  clearTimeout(tT); tT = 0;
  // The presets are refused unless the car is on, so only then they show at once.
  return issue('ac_preset', +b.dataset.mode, b, v && v.on ? {acOn: true, setpoint: p[0], fan: p[1]} : null);
});
$('fanLevels').querySelectorAll('button').forEach(b => b.onclick = () => issue('ac_fan', +b.textContent, b, {fan: +b.textContent}));
const SHOWS = {ac_on: {acOn: true}, ac_off: {acOn: false}};
const SENDS = {lock: 'נועל…', unlock: 'פותח…', windows_open: 'החלונות נפתחים…', windows_stop: 'עוצר…', windows_close: 'החלונות נסגרים…', windows_vent: 'פותח חלונות לאוורור…', mirrors_fold: 'מקפל מראות…',
  mirrors_unfold: 'פותח מראות…', tailgate_open: 'תא המטען נפתח…', tailgate_close: 'תא המטען נסגר…'};
document.querySelectorAll('#app .ctl [data-a]').forEach(b => b.addEventListener('click', () => {
  const key = b.dataset.a;
  // In the car the driver sees what moves, so one press is enough; from the phone it still asks.
  if (b.dataset.confirm && !window.inCar && !confirm(b.dataset.confirm)) return;
  const lane = lanes[laneOf(key)];
  if (!SHOWS[key] && lane && lane.now && lane.now.action === key && !lane.next.length) return; // a double tap
  const line = $('quickResult');
  if (!SHOWS[key]) { line.hidden = false; line.textContent = SENDS[key] || 'נשלח לרכב…'; }
  if (key.startsWith('tailgate_')) window.trunkMoves && window.trunkMoves(key === 'tailgate_open');
  issue(key, 0, b, SHOWS[key]).then(result => {
    if (result.skipped) return;
    if (key.startsWith('tailgate_') && !result.ok) window.trunkMoves && window.trunkMoves(null);
    if (SHOWS[key] && result.ok) { line.hidden = true; return; }
    line.hidden = false;
    line.textContent = (result.message || 'לא התקבל אישור מהרכב') + ' · ' + clock(Date.now());
    if (window.inCar && result.ok) setTimeout(() => { line.hidden = true; }, 5000);
  });
}));
function tempWord(t) { return t <= 18 ? 'קר מאוד' : t <= 21 ? 'קריר' : t <= 24 ? 'נעים' : t <= 28 ? 'חמים' : 'חם מאוד'; }
function paintTemp(t) {
  $('tVal').textContent = t == null ? '—' : t + '°';
  $('tWord').textContent = t == null ? 'הטמפרטורה לא ידועה' : tempWord(t);
  if (t != null) $('tSlider').value = String(t);
}
function pickTemp(t, wait) {
  temp = Math.max(17, Math.min(33, t));
  expect({setpoint: temp}, ++seq);
  clearTimeout(tT);
  tT = setTimeout(sendTemp, wait);
}
function sendTemp() {
  tT = 0;
  const v = window.shomerVehicle;
  if (v && v.on === false && !window.inCar && !confirm('הרכב כבוי. כיוון הטמפרטורה ידליק אותו. להמשיך?')) { delete want.setpoint; repaint(); return; }
  issue('ac_temp', temp, null, {setpoint: temp});
}
const setTemp = d => pickTemp(temp + d, 350);
$('tMinus').onclick = () => setTemp(-1);
$('tPlus').onclick = () => setTemp(1);
// Dragging only shows the degree; the car gets one command, when the finger lifts.
$('tSlider').oninput = () => pickTemp(+$('tSlider').value || 22, 5000);
$('tSlider').onchange = () => pickTemp(+$('tSlider').value || 22, 150);
const SEAT = {seat_heat_driver: 'heatDriver', seat_heat_passenger: 'heatPassenger', seat_vent_driver: 'ventDriver', seat_vent_passenger: 'ventPassenger'};
document.querySelectorAll('#app [data-seat]').forEach(seg => seg.querySelectorAll('button').forEach(b => b.onclick = () =>
  issue(seg.dataset.seat, +b.dataset.v, b, {[SEAT[seg.dataset.seat]]: +b.dataset.v})));
$('wheelHeat').onchange = e => issue('wheel_heat', +e.target.checked, null, {wheelHeat: e.target.checked});
$('mirAuto').onchange = e => issue('mirrors_auto', +e.target.checked, null, {mirrorsAuto: e.target.checked});
function clock(ms) {
  return new Date(ms).toLocaleTimeString('he-IL', {hour:'2-digit',minute:'2-digit',hour12:false});
}
let loading = false;
async function reminder(body) {
  if (loading) return;
  loading = true;
  const label = $('leaveStatus'), save = $('leaveSave'), cancel = $('leaveCancel');
  save.disabled = cancel.disabled = true;
  try {
    const j = await api('/api/departure', body);
    if (j._status !== 200 || !Number.isFinite(j.at)) throw Error(j.error || 'לא ניתן לקרוא את התזכורת');
    cancel.hidden = !j.at;
    save.textContent = j.at ? 'עדכון תזכורת' : 'קביעת תזכורת';
    label.textContent = j.at ? 'תזכורת ב־' + new Date(j.at).toLocaleDateString('he-IL') + ' בשעה ' + clock(j.at) : 'אין תזכורת פעילה';
    if (j.at) $('leaveTime').value = clock(j.at + 600000);
    if (!j.ready) label.textContent += ' · טלגרם אינו מחובר';
    save.disabled = !j.ready;
  } catch (e) {
    label.textContent = e.message;
    save.disabled = false;
  } finally { loading = false; cancel.disabled = false; }
}
$('departure').ontoggle = () => { if ($('departure').open) reminder(); };
$('leaveCancel').onclick = () => reminder({at:0});
$('leaveSave').onclick = () => {
  const time = $('leaveTime').value;
  if (!time) return $('leaveStatus').textContent = 'בחרו שעת יציאה';
  const [hour, min] = time.split(':').map(Number);
  const leave = new Date();
  leave.setHours(hour,min,0,0);
  if (leave.getTime() <= Date.now()) leave.setDate(leave.getDate()+1);
  const at = leave.getTime() - 600000;
  if (at < Date.now()+1000) return $('leaveStatus').textContent = 'בחרו יציאה בעוד יותר מ־10 דקות';
  return reminder({at});
};
window.refreshClimate = climate;
if (!$('app').hidden) climate();
}

// ---------- trips & charging ----------
{
const $ = id => document.getElementById(id);
const day = t => new Date(t).toLocaleString('he-IL', {weekday: 'short', day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit'});
const dur = ms => { const m = Math.round(ms / 60000); return m < 60 ? m + ' דק׳' : Math.floor(m / 60) + ':' + String(m % 60).padStart(2, '0') + ' שע׳'; };
function li(a, b) { const l = document.createElement('li'); const x = document.createElement('span'); x.textContent = a; const y = document.createElement('span'); y.className = 'v'; y.textContent = b; l.append(x, y); return l; }
window.loadTrips = async function () {
  const [h, s] = await Promise.all([fetch('/api/trips').then(r => r.json()).catch(() => ({})), fetch('/api/status').then(r => r.json()).catch(() => ({}))]);
  const week = Date.now() - 7 * 864e5;
  const trips = h.trips || [], charges = h.charges || [];
  const wt = trips.filter(t => t.start > week);
  $('wTrips').textContent = wt.length;
  $('wKm').textContent = Math.round(wt.reduce((a, t) => a + (t.km || 0), 0));
  $('wCost').textContent = '₪' + Math.round(charges.filter(c => c.start > week).reduce((a, c) => a + (c.cost || 0), 0));
  const c = s.car || {}, cn = $('carNow'); cn.textContent = '';
  if (c.soc != null) cn.append(li('סוללה', Math.round(c.soc) + '%' + (c.evRange >= 0 ? ' · ' + c.evRange + ' ק״מ' : '')));
  if (c.fuel >= 0) cn.append(li('דלק', c.fuel + '%'));
  if (c.odo != null) cn.append(li('מד אוץ', Math.round(c.odo).toLocaleString('he-IL') + ' ק״מ'));
  if (c.volt12 != null) cn.append(li('מצבר 12V', c.volt12.toFixed(1) + 'V' + (c.volt12 < 12.0 ? ' · נמוך' : '')));
  if (c.tyres && c.tyres.some(x => x > 0)) cn.append(li('צמיגים (ק-ש, ק-י, א-ש, א-י)', c.tyres.join(' · ')));
  if (!cn.children.length) cn.append(li('אין עדיין נתונים מהרכב', ''));
  const tl = $('tripList');
  if (trips.length) { tl.textContent = ''; trips.slice(0, 30).forEach(t => {
    const used = t.soc0 != null && t.soc1 != null ? ' · ' + Math.round(t.soc0 - t.soc1) + '% סוללה' : '';
    const card = document.createElement('li'); card.className = 'trip-card';
    const top = document.createElement('div'); top.style.display = 'flex'; top.style.justifyContent = 'space-between'; top.style.gap = '10px';
    const a = document.createElement('span'); a.textContent = day(t.start) + (t.end ? ' → ' + clockTrip(t.end) : '');
    const b = document.createElement('span'); b.className = 'v';
    b.textContent = t.km + ' ק״מ · ' + dur(t.end - t.start) + (t.avgKmh != null ? ' · ממוצע ' + t.avgKmh : '') + (t.maxKmh != null ? ' · מקס׳ ' + t.maxKmh : '') + used;
    top.append(a, b); card.append(top);
    const svg = routeSvg(t);
    if (svg) card.append(svg);
    tl.append(card);
  }); }
  const cl = $('chargeList');
  if (charges.length) { cl.textContent = ''; charges.slice(0, 20).forEach(ch => cl.append(li(day(ch.start), '+' + ch.addedPct + '% · ' + ch.kwh + ' קוט״ש · ₪' + ch.cost))); }
  $('capKwh').value = h.battery_kwh || 26.6; $('priceKwh').value = h.price_kwh || 0.64;
};
function clockTrip(ms) { return new Date(ms).toLocaleTimeString('he-IL', {hour:'2-digit', minute:'2-digit'}); }
function routeSvg(t) {
  const pts = [];
  if (Array.isArray(t.path)) t.path.forEach(p => { if (p && p.length >= 2) pts.push([+p[1], +p[0]]); });
  else {
    if (t.lon0 != null && t.lat0 != null) pts.push([+t.lon0, +t.lat0]);
    if (t.lon1 != null && t.lat1 != null) pts.push([+t.lon1, +t.lat1]);
  }
  if (pts.length < 2) return null;
  const xs = pts.map(p => p[0]), ys = pts.map(p => p[1]);
  const minX = Math.min(...xs), maxX = Math.max(...xs), minY = Math.min(...ys), maxY = Math.max(...ys);
  const dx = Math.max(1e-6, maxX - minX), dy = Math.max(1e-6, maxY - minY);
  const d = pts.map((p, i) => {
    const x = 8 + (p[0] - minX) / dx * 184;
    const y = 64 - (p[1] - minY) / dy * 56;
    return (i ? 'L' : 'M') + x.toFixed(1) + ' ' + y.toFixed(1);
  }).join(' ');
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 200 72');
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  path.setAttribute('d', d); path.setAttribute('fill', 'none'); path.setAttribute('stroke', '#2f9e6e'); path.setAttribute('stroke-width', '2.4');
  svg.append(path);
  return svg;
}
$('saveEnergy').addEventListener('click', async () => {
  await fetch('/api/energy', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({battery_kwh: +$('capKwh').value, price_kwh: +$('priceKwh').value})});
  window.loadTrips();
});
}

// ---------- automations ----------
{
const $ = id => document.getElementById(id);
const WHEN = {car_on: 'הרכב נדלק', car_off: 'הרכב כבה', gear_r: 'שילוב לרוורס', gear_d: 'שילוב ל-D', gear_p: 'שילוב ל-P', sentry_event: 'Sentry זיהה תנועה',
  low_12v: 'Sentry נעצר בגלל סוללה', auto_lock: 'הרכב ננעל כשהתרחקתי', auto_unlock: 'הרכב נפתח כשהתקרבתי', charge_start: 'טעינה התחילה', charge_end: 'טעינה הסתיימה', trip_end: 'נסיעה הסתיימה', speed_over: 'מהירות מעל…', impact: 'מכה ברכב בחניה'};
const DO = {notify: 'הודעה לטלגרם', ac_on: 'הפעלת מזגן', ac_off: 'כיבוי מזגן', ac_temp: 'טמפרטורת מזגן', seat_heat_driver: 'חימום מושב נהג',
  wheel_heat: 'חימום הגה', windows_close: 'סגירת חלונות', windows_vent: 'אוורור חלונות', mirrors_fold: 'קיפול מראות', mirrors_unfold: 'פתיחת מראות',
  save_clip: 'שמירת קליפ', lock: 'נעילת הרכב', flash: 'הבהוב אורות', sentry_on: 'הפעלת Sentry', sentry_off: 'כיבוי Sentry'};
const ARG = {notify: ['טקסט', ''], ac_temp: ['מעלות', '22'], seat_heat_driver: ['רמה 1–2', '2'], wheel_heat: ['1 = הפעלה', '1']};
const PRESETS = [
  {name: 'טלגרם כשהרכב נדלק', when: 'car_on', do: [{a: 'notify', text: 'Shomer · הרכב עבר למצב דולק'}]},
  {name: 'טלגרם כשהרכב כבה', when: 'car_off', do: [{a: 'notify', text: 'Shomer · הרכב יצא ממצב דולק'}]},
  {name: 'קיפול מראות כשהרכב כבה', when: 'car_off', do: [{a: 'mirrors_fold'}]},
  {name: 'סגירת חלונות כשהרכב כבה', when: 'car_off', do: [{a: 'windows_close'}]},
  {name: 'הודעה כשהטעינה הסתיימה', when: 'charge_end', do: [{a: 'notify', text: 'הטעינה הסתיימה ⚡'}]},
  {name: 'התראה מעל 120 קמ״ש', when: 'speed_over', value: 120, do: [{a: 'notify', text: 'נסיעה מעל 120 קמ״ש'}]},
  {name: 'שמירת קליפ על כל אירוע Sentry', when: 'sentry_event', do: [{a: 'save_clip'}]},
];
let rules = [];
for (const [k, v] of Object.entries(WHEN)) $('rWhen').append(new Option(v, k));
for (const [k, v] of Object.entries(DO)) $('rDo').append(new Option(v, k));
$('rWhen').addEventListener('change', () => $('rValRow').hidden = $('rWhen').value !== 'speed_over');
$('rDo').addEventListener('change', () => { const a = ARG[$('rDo').value]; $('rArgRow').hidden = !a; if (a) { $('rArgLbl').textContent = a[0]; $('rArg').value = a[1]; } });
function describe(r) { return (r.name || WHEN[r.when]) ; }
function draw() {
  const ul = $('ruleList'); ul.textContent = '';
  if (!rules.length) { ul.innerHTML = '<li class="muted">אין עדיין כללים</li>'; }
  rules.forEach((r, i) => {
    const li = document.createElement('li'); li.style.alignItems = 'center';
    const t = document.createElement('span'); t.textContent = describe(r);
    const right = document.createElement('span'); right.style.display = 'flex'; right.style.alignItems = 'center'; right.style.gap = '6px';
    const sw = document.createElement('input'); sw.type = 'checkbox'; sw.className = 'sw'; sw.checked = r.on !== false;
    sw.addEventListener('change', () => { r.on = sw.checked; save(); });
    const del = document.createElement('button'); del.className = 'rule-del'; del.textContent = 'מחיקה';
    del.addEventListener('click', () => { rules.splice(i, 1); save(); });
    right.append(sw, del); li.append(t, right); ul.append(li);
  });
  const pc = $('presets'); pc.textContent = '';
  PRESETS.filter(p => !rules.some(r => r.name === p.name)).forEach(p => {
    const c = document.createElement('button'); c.type = 'button'; c.className = 'chip'; c.textContent = '+ ' + p.name;
    c.addEventListener('click', () => { rules.push(JSON.parse(JSON.stringify(p))); save(); });
    pc.append(c);
  });
}
async function load() { try { rules = (await (await fetch('/api/rules')).json()).rules || []; } catch (e) {} draw(); }
async function save() {
  const r = await fetch('/api/rules', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({rules})});
  const h = $('hint'); h.textContent = r.ok ? 'נשמר' : 'השמירה נכשלה'; h.hidden = false; setTimeout(() => h.hidden = true, 3000);
  load();
}
$('rAdd').addEventListener('click', () => {
  const when = $('rWhen').value, a = $('rDo').value, act = {a};
  if (a === 'notify') act.text = $('rArg').value; else if (ARG[a]) act.value = +$('rArg').value;
  const r = {name: WHEN[when] + ' ← ' + DO[a], when, do: [act]};
  if (when === 'speed_over') { r.value = +$('rVal').value; r.name = 'מעל ' + r.value + ' קמ״ש ← ' + DO[a]; }
  if ($('rFrom').value !== '' && $('rTo').value !== '') { r.from = +$('rFrom').value; r.to = +$('rTo').value; r.name += ' (' + r.from + ':00–' + r.to + ':00)'; }
  rules.push(r); save();
});
setTimeout(load, 600);
}

// ---------- map & logs ----------
{
const $ = id => document.getElementById(id);
async function showMap() {
  const s = await fetch('/api/status').then(r => r.json()).catch(() => ({}));
  const l = s.location;
  if (!l) {
    if ($('mapAt')) $('mapAt').textContent = 'אין עדיין מיקום מהרכב';
    if ($('locFresh')) { $('locFresh').textContent = 'אין תיקון'; $('locFresh').className = 'fresh stale'; }
    return;
  }
  const age = Date.now() - l.at;
  const fresh = age < 120000;
  if ($('locFresh')) { $('locFresh').textContent = fresh ? 'תיקון טרי' : 'תיקון ישן'; $('locFresh').className = 'fresh' + (fresh ? '' : ' stale'); }
  if ($('locCoord')) $('locCoord').textContent = l.lat.toFixed(5) + ', ' + l.lon.toFixed(5);
  if ($('mapAt')) $('mapAt').textContent = 'עודכן ' + new Date(l.at).toLocaleString('he-IL', {hour: '2-digit', minute: '2-digit', day: 'numeric', month: 'numeric'}) + ' · דיוק ' + l.acc + ' מ׳';
  const q = l.lat + ',' + l.lon;
  if ($('locWaze')) $('locWaze').href = 'https://waze.com/ul?ll=' + q + '&navigate=yes';
  if ($('locGmaps')) $('locGmaps').href = 'https://maps.google.com/?q=' + q;
  if ($('locAmaps')) $('locAmaps').href = 'https://maps.apple.com/?ll=' + q;
}
if ($('locCopy')) $('locCopy').onclick = async () => {
  const t = ($('locCoord') && $('locCoord').textContent) || '';
  try { await navigator.clipboard.writeText(t); hint('המיקום הועתק'); } catch (e) { hint(t); }
};
const orig = window.loadTrips;
window.loadTrips = async function () { await orig(); showMap(); };
$('logsBox').addEventListener('toggle', async () => {
  if (!$('logsBox').open) return;
  const j = await fetch('/api/logs').then(r => r.json()).catch(() => ({lines: ['לא הצליח לקרוא']}));
  $('logs').textContent = (j.lines || []).slice().reverse().join('\n');
});
}

// ---------- Sentry settings & phone proximity ----------
{
const $ = id => document.getElementById(id);
const say = t => { const h = $('hint'); h.textContent = t; h.hidden = false; setTimeout(() => h.hidden = true, 4000); };
$('sSave').addEventListener('click', async () => {
  const r = await fetch('/api/sentry', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'},
    body: JSON.stringify({minSoc: +$('sMinSoc').value, pre: +$('sPre').value, post: +$('sPost').value, schedule: window.readSchedule()})});
  say(r.ok ? 'נשמר' : 'השמירה נכשלה');
});
const or = (v, d) => v == null ? d : v;
let aTimer = 0, accessDirty = false, accessSaving = false, justSavedUntil = 0, accessReady = false;
function doorHe(v) { return v === true ? 'סגור' : v === false ? 'פתוח' : 'לא ידוע'; }
function holdAccess() {
  return accessDirty || accessSaving || Date.now() < justSavedUntil;
}
function phoneListKey(list) {
  return (list || []).map(p => [String(p.mac || '').toUpperCase(), p.name || '', p.saved ? 1 : 0].join('~')).join('|');
}
function shouldRebuildList(prevKey, nextKey, active) {
  if (active) return false;
  if (prevKey == null) return true;
  return String(prevKey) !== String(nextKey);
}
function phoneActions(p) {
  if (!p.saved) return ['הוסף'];
  return ['פעיל', 'חבר עכשיו', 'הסר'];
}
function actOf(label) {
  if (label === 'הוסף') return 'add';
  if (label === 'הסר') return 'remove';
  if (label === 'חבר עכשיו') return 'connect';
  return 'keep';
}
function thresholdWarning(near, away) {
  near = +near; away = +away;
  if (!Number.isFinite(near) || !Number.isFinite(away)) return 'הזינו מספרים לסף קרוב ולסף רחוק';
  if (near <= away) return 'סף קרוב חייב להיות גבוה מסף רחוק. אות חזק יותר הוא מספר פחות שלילי.';
  if (near - away < 4) return 'הסף קרוב והסף רחוק קרובים מדי (פחות מ־4 dB). הרחיקו ביניהם.';
  return '';
}
function signalZone(connected, median, near, away) {
  if (!connected) return 'מנותק';
  if (median == null || median === '') return 'באמצע';
  const m = +median;
  if (m >= +near) return 'קרוב';
  if (m <= +away) return 'רחוק';
  return 'באמצע';
}
function listFocused(box) {
  const a = document.activeElement;
  if (!a || !box) return false;
  if (a === box) return true;
  if (a.tagName === 'SELECT' || a.tagName === 'INPUT') {
    return !!(box.contains && box.contains(a));
  }
  return !!(box.contains && box.contains(a));
}
function fillCard(row, p) {
  const badge = row.querySelector('.pill');
  if (badge) {
    badge.textContent = p.connected ? 'מחובר' : 'מנותק';
    badge.className = 'pill ' + (p.connected ? 'ok' : 'warn');
  }
  const sub = row.querySelector('.sub');
  if (sub) {
    const db = p.rssi != null ? p.rssi : p.median;
    sub.textContent = (p.mac || '') + (p.connected && db != null ? ' · ' + db + ' dBm' : '');
  }
  const keep = row.querySelector('[data-act="keep"]');
  if (keep) {
    keep.textContent = p.enabled ? 'פעיל · כיבוי' : 'כבוי · הפעלה';
    keep.setAttribute('aria-pressed', p.enabled ? 'true' : 'false');
  }
  if (row.classList) row.classList.toggle('focus', !!p.focus);
}
function phoneCard(p) {
  const row = document.createElement('div');
  row.className = 'phone-card' + (p.focus ? ' focus' : '');
  row.dataset.mac = p.mac;
  row.dataset.name = p.name || p.mac;
  const top = document.createElement('div');
  top.className = 'top';
  const meta = document.createElement('div');
  meta.className = 'meta';
  const name = document.createElement('b');
  name.textContent = p.name || p.mac;
  const sub = document.createElement('small');
  sub.className = 'sub';
  meta.append(name, sub);
  const badge = document.createElement('span');
  badge.className = 'pill';
  top.append(meta, badge);
  const acts = document.createElement('div');
  acts.className = 'phone-acts';
  phoneActions(p).forEach(label => {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'btn';
    b.textContent = label;
    b.dataset.act = actOf(label);
    acts.append(b);
  });
  row.append(top, acts);
  fillCard(row, p);
  return row;
}
function paintPhoneList(box, phones, emptyText) {
  if (!box) return;
  const key = phoneListKey(phones) + '~' + (emptyText || '');
  const active = listFocused(box);
  const prev = box.dataset.ready ? box.dataset.key : null;
  if (shouldRebuildList(prev, key, active)) {
    box.dataset.ready = '1';
    box.dataset.key = key;
    box.textContent = '';
    if (!phones.length) {
      const p = document.createElement('p');
      p.className = 'sec';
      p.textContent = emptyText || (box.id === 'aSaved' ? 'אין טלפונים שמורים' : 'אין טלפונים מצומדים');
      box.append(p);
    } else phones.forEach(p => box.append(phoneCard(p)));
  } else {
    phones.forEach(p => {
      const row = [...box.querySelectorAll('.phone-card')].find(r => r.dataset.mac === p.mac);
      if (row) fillCard(row, p);
    });
  }
}
function optionLabel(p) {
  return (p.name || p.mac || p.address || '') + (p.connected ? ' · מחובר' : '');
}
function paintPairedSelect(sel, paired) {
  if (!sel) return false;
  if (document.activeElement === sel) return false;
  const rows = paired || [];
  const key = rows.map(p => String(p.mac || p.address || '').toUpperCase()).join('|');
  if (sel.dataset.key === key && sel.options && sel.options.length === rows.length + 1) {
    rows.forEach(p => {
      const mac = String(p.mac || p.address || '').toUpperCase();
      const o = [...sel.options].find(x => String(x.value).toUpperCase() === mac);
      if (o) o.textContent = optionLabel(p);
    });
    return false;
  }
  const keep = sel.value;
  sel.textContent = '';
  const empty = document.createElement('option');
  empty.value = '';
  empty.textContent = 'בחרו טלפון מצומד';
  sel.append(empty);
  rows.forEach(p => {
    const o = document.createElement('option');
    o.value = p.mac || p.address;
    o.textContent = optionLabel(p);
    sel.append(o);
  });
  sel.dataset.key = key;
  if ([...sel.options].some(o => o.value === keep)) sel.value = keep;
  return true;
}
function paintRssiChart(canvas, history, near, away) {
  if (!canvas || !canvas.getContext) return {drew: false};
  const ctx = canvas.getContext('2d');
  if (!ctx) return {drew: false};
  const dpr = (window.devicePixelRatio || 1);
  const w = canvas.clientWidth || canvas.width || 320;
  const h = canvas.clientHeight || canvas.height || 150;
  const pw = Math.max(1, Math.round(w * dpr));
  const ph = Math.max(1, Math.round(h * dpr));
  if (canvas.width !== pw) canvas.width = pw;
  if (canvas.height !== ph) canvas.height = ph;
  if (ctx.setTransform) ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);
  const samples = history || [];
  const pad = {l: 8, r: 8, t: 16, b: 16};
  const nums = [];
  samples.forEach(s => { if (s && s.raw != null) nums.push(+s.raw); if (s && s.med != null) nums.push(+s.med); });
  nums.push(+near, +away);
  let yMax = Math.max.apply(null, nums);
  let yMin = Math.min.apply(null, nums);
  if (!(yMax > yMin)) { yMax += 4; yMin -= 4; }
  yMax += 3; yMin -= 3;
  const innerH = Math.max(1, h - pad.t - pad.b);
  const innerW = Math.max(1, w - pad.l - pad.r);
  const yOf = v => pad.t + (yMax - v) / (yMax - yMin) * innerH;
  const tEnd = samples.length ? +samples[samples.length - 1].t : 0;
  const span = 90000;
  const xAt = t => pad.l + ((+t - (tEnd - span)) / span) * innerW;
  function hline(v, color, label) {
    const y = yOf(v);
    ctx.save();
    ctx.setLineDash([4, 4]);
    ctx.strokeStyle = color;
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(pad.l, y);
    ctx.lineTo(w - pad.r, y);
    ctx.stroke();
    ctx.setLineDash([]);
    ctx.fillStyle = color;
    ctx.font = '12px Fredoka, sans-serif';
    ctx.textAlign = 'left';
    ctx.fillText(label + ' ' + v, pad.l + 4, Math.max(11, y - 3));
    ctx.restore();
  }
  function stroke(key, color, width) {
    ctx.beginPath();
    ctx.lineWidth = width;
    ctx.strokeStyle = color;
    ctx.setLineDash([]);
    let on = false;
    samples.forEach(s => {
      if (!s || s[key] == null) { on = false; return; }
      const x = xAt(s.t), y = yOf(+s[key]);
      if (!on) { ctx.moveTo(x, y); on = true; }
      else ctx.lineTo(x, y);
    });
    ctx.stroke();
  }
  stroke('raw', 'rgba(147,160,181,.9)', 1.25);
  stroke('med', '#2f9e6e', 2);
  hline(+near, '#5fb3a1', 'קרוב');
  hline(+away, '#e0a030', 'רחוק');
  return {drew: true, points: samples.length, near: +near, away: +away};
}
function mergedPaired(j) {
  const saved = new Map((j.savedPhones || []).map(p => [String(p.mac || '').toUpperCase(), p]));
  const focus = String(j.focus || '').toUpperCase();
  return (j.pairedPhones || j.phones || []).map(p => {
    const mac = String(p.address || p.mac || '').toUpperCase();
    const s = saved.get(mac);
    const rssi = p.rssi != null ? p.rssi : (s && s.rssi != null ? s.rssi : null);
    return {
      mac, name: (s && s.name) || p.name || mac,
      saved: !!s, enabled: s ? !!s.enabled : false,
      connected: !!(p.connected || (s && s.connected)),
      rssi, median: p.medianRssi != null ? p.medianRssi : (s && s.medianRssi),
      focus: mac === focus,
    };
  }).filter(p => p.mac);
}
function savedOnly(j) {
  const paired = new Set((j.pairedPhones || j.phones || []).map(p => String(p.address || p.mac || '').toUpperCase()));
  const focus = String(j.focus || '').toUpperCase();
  return (j.savedPhones || []).filter(p => !paired.has(String(p.mac || '').toUpperCase())).map(p => ({
    mac: String(p.mac || '').toUpperCase(),
    name: p.name || p.mac,
    saved: true,
    enabled: !!p.enabled,
    connected: !!p.connected,
    rssi: p.rssi,
    median: p.medianRssi,
    focus: String(p.mac || '').toUpperCase() === focus,
  }));
}
window.shomerAccess = {
  phoneListKey, shouldRebuildList, phoneActions, thresholdWarning, signalZone, paintRssiChart, paintPhoneList, paintPairedSelect,
};
function paintAccessLog(j) {
  const ul = $('aLog');
  const rows = j.events || [];
  const sig = rows.map(e => [e.at, e.type, e.ok, e.detail, e.rssi].join(':')).join('|');
  if (ul.dataset.sig === sig) return;
  ul.dataset.sig = sig;
  if (!rows.length) { ul.innerHTML = '<li class="muted">אין עדיין רשומות</li>'; return; }
  ul.textContent = '';
  rows.slice(0, 40).forEach(e => {
    const li = document.createElement('li');
    const when = e.at ? new Date(e.at).toLocaleString('he-IL', {hour:'2-digit', minute:'2-digit', day:'2-digit', month:'2-digit'}) : '';
    const src = doorTitle(e.type, e.source) ? '' : SRC[e.source] || e.source || '';
    li.innerHTML = '<span></span><span class="v"></span>';
    li.querySelector('span').textContent = (doorTitle(e.type, e.source) || EV[e.type] || e.type) + (e.ok === false ? ' · נכשל' : '');
    li.querySelector('.v').textContent = [src, e.rssi != null ? e.rssi + ' dBm' : '', e.detail || '', when].filter(Boolean).join(' · ');
    ul.append(li);
  });
}
function setIdle(el, value) {
  if (!el || document.activeElement === el) return;
  if (String(el.value) !== String(value)) el.value = value;
}
function paintAccessLive(j) {
  const pairedOn = (j.pairedPhones || j.phones || []).some(p => p.connected);
  const picked = (j.phonesSelected || []).length || !!j.phone || (j.savedPhones || []).some(p => p.enabled) || pairedOn || !!j.focus;
  $('aConn').textContent = !picked ? 'לא נבחר טלפון' : j.connected ? 'מחובר' : 'לא מחובר';
  $('aRssi').textContent = or(j.rawRssi, '—') + ' / ' + or(j.medianRssi, or(j.rssi, '—')) + ' dBm';
  const z = j.signalZone || signalZone(!!j.connected, j.medianRssi, j.near, j.away);
  $('aZone').textContent = z;
  const badge = $('aSignalZone');
  if (badge) {
    badge.textContent = z;
    badge.className = z === 'קרוב' ? 'pill ok' : z === 'רחוק' ? 'pill warn' : 'pill';
  }
  $('aDoors').textContent = 'דלתות ' + doorHe(j.doorsClosed) + ' · תא מטען ' + doorHe(j.trunkClosed);
  $('aCar').textContent = (j.carPower ? 'דולק' : 'כבוי') + (j.inSafeZone ? ' · באזור הבטוח' : '');
  $('aNow').textContent = (j.last ? j.last + ' · ' : '') + (j.phoneStatus || []).map(p => (p.address || '').slice(-5) + ' ' + (p.zone || '') + ' ' + or(p.medianRssi, '—')).join(' · ');
  if ($('aConnectMsg')) $('aConnectMsg').textContent = j.connectMessage || '';
  $('kNow').textContent = 'שלט: ' + (j.fob || '—') + (j.fobLast ? ' · ' + j.fobLast : '') + ' (פועל רק כשהרכב כבוי)';
  $('aSafeNow').textContent = j.safeZoneEnabled ? ('אזור בטוח פעיל · רדיוס ' + (j.safeZoneRadiusM || 100) + ' מ׳' + (j.inSafeZone ? ' · הרכב בפנים' : '')) : 'אזור בטוח כבוי';
  $('aBtBanner').hidden = j.bluetoothOn !== false;
}
function paintThresholdWarn() {
  const el = $('aThreshWarn');
  if (!el || !$('aNear') || !$('aAway')) return;
  const w = thresholdWarning($('aNear').value, $('aAway').value);
  el.hidden = !w;
  el.textContent = w || '';
}
function paintAccessToggles(j) {
  $('aLock').checked = !!j.autoLock; $('aUnlock').checked = !!j.autoUnlock;
  $('aKeepBt').checked = j.keepBluetoothParked !== false;
  setIdle($('aNear'), j.near); setIdle($('aAway'), j.away);
  if ($('aNearVal') && document.activeElement !== $('aNear')) $('aNearVal').textContent = $('aNear').value;
  if ($('aAwayVal') && document.activeElement !== $('aAway')) $('aAwayVal').textContent = $('aAway').value;
  $('kLock').checked = !!j.keyLock; $('kUnlock').checked = !!j.keyUnlock;
  $('aSafe').checked = !!j.safeZoneEnabled; setIdle($('aSafeR'), j.safeZoneRadiusM || 100);
  $('apMir').checked = !!j.approachMirrors; $('apFlash').checked = !!j.approachFlash; $('apTg').checked = j.approachTelegram !== false;
  $('lvMir').checked = !!j.leaveMirrors; $('lvWin').checked = !!j.leaveWindows; $('lvSen').checked = !!j.leaveSentry; $('lvTg').checked = j.leaveTelegram !== false;
}
async function postAccess(body) {
  const r = await fetch('/api/access', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify(body)});
  return r;
}
async function loadAccess() {
  try {
    const j = await (await fetch('/api/access')).json();
    const paired = mergedPaired(j);
    paintPhoneList($('aPhones'), paired);
    paintPhoneList($('aSaved'), savedOnly(j), (j.savedPhones || []).length ? 'הטלפונים השמורים מופיעים ברשימה למעלה' : 'אין טלפונים שמורים');
    const hint = $('aPairedHint');
    const unsaved = paired.filter(p => !p.saved);
    if (j.bluetoothOn === false) {
      hint.hidden = true;
    } else if (!paired.length && !(j.savedPhones || []).length) {
      hint.hidden = false;
      hint.textContent = 'אין טלפונים מצומדים לרכב';
    } else if (!unsaved.length && (paired.length || (j.savedPhones || []).length)) {
      hint.hidden = false;
      hint.textContent = 'כל הטלפונים המצומדים כבר שמורים';
    } else hint.hidden = true;
    paintPairedSelect($('aAddSel'), unsaved);
    paintAccessLog(j);
    if (!holdAccess()) paintAccessToggles(j);
    paintThresholdWarn();
    paintAccessLive(j);
    paintRssiChart($('aChart'), j.rssiHistory || [], +$('aNear').value, +$('aAway').value);
    accessReady = true;
  } catch (e) { if ($('aNow')) $('aNow').textContent = 'לא זמין'; }
}
async function saveAccess() {
  accessSaving = true;
  try {
    const r = await postAccess(accessBody());
    const j = await r.json().catch(() => ({}));
    say(j.thresholdWarning || (r.ok ? 'נשמר' : (j.error || 'השמירה נכשלה')));
    justSavedUntil = Date.now() + 2500;
    accessDirty = false;
  } catch (e) { say('השמירה נכשלה'); }
  accessSaving = false;
}
$('accessBox').addEventListener('toggle', () => { clearInterval(aTimer); if ($('accessBox').open) { loadAccess(); aTimer = setInterval(loadAccess, 1000); } });
$('accessBox').addEventListener('change', e => {
  if (!accessReady || !e.target) return;
  if (e.target.id === 'aNear' || e.target.id === 'aAway' || e.target.id === 'aAddSel') return;
  if (e.target.closest && (e.target.closest('#aSaved') || e.target.closest('#aPhones') || e.target.closest('.thresh'))) return;
  if (e.target.tagName !== 'INPUT') return;
  accessDirty = true;
  saveAccess();
});
async function onPhoneClick(e) {
  const btn = e.target.closest && e.target.closest('button');
  if (!btn || !btn.dataset || !btn.dataset.act) return;
  const row = btn.closest('.phone-card');
  const mac = row && row.dataset.mac;
  if (!mac) return;
  const name = row.dataset.name || mac;
  if (btn.dataset.act === 'add') {
    const r = await postAccess({addPhone: {mac, name}});
    say(r.ok ? 'הטלפון נוסף' : 'הוספה נכשלה');
  } else if (btn.dataset.act === 'remove') {
    const r = await postAccess({removePhone: mac});
    say(r.ok ? 'הטלפון הוסר' : 'ההסרה נכשלה');
  } else if (btn.dataset.act === 'keep') {
    const on = btn.getAttribute('aria-pressed') !== 'true';
    if (!on && !confirm('לכבות את ' + name + ' לקרבה? הרכב לא יינעל ולא ייפתח לפי הטלפון הזה.')) return;
    const r = await postAccess({togglePhone: {mac, enabled: on}});
    say(!r.ok ? 'השמירה נכשלה' : on ? 'הטלפון פעיל לנעילה ופתיחה' : 'הטלפון כבוי לקרבה');
    if (window.checkProx) window.checkProx();
  } else if (btn.dataset.act === 'connect') {
    const r = await fetch('/api/access/connect', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({address: mac})});
    const j = await r.json().catch(() => ({}));
    say(j.message || j.error || (r.ok ? 'נשלחה בקשת חיבור' : 'החיבור נכשל'));
  }
  loadAccess();
}
$('aPhones').addEventListener('click', onPhoneClick);
$('aSaved').addEventListener('click', onPhoneClick);
function bindThresh(inputId, minusId, plusId, valId) {
  const input = $(inputId);
  const show = () => {
    const val = $(valId);
    if (val) val.textContent = input.value;
    paintThresholdWarn();
  };
  const step = d => {
    input.value = String(Math.max(-90, Math.min(0, (+input.value || 0) + d)));
    show();
    accessDirty = true;
    saveAccess();
  };
  $(minusId).addEventListener('click', () => step(-1));
  $(plusId).addEventListener('click', () => step(1));
  input.addEventListener('input', () => { accessDirty = true; show(); });
  input.addEventListener('change', () => saveAccess());
}
bindThresh('aNear', 'aNearMinus', 'aNearPlus', 'aNearVal');
bindThresh('aAway', 'aAwayMinus', 'aAwayPlus', 'aAwayVal');
function accessBody() {
  return {
    keyLock: $('kLock').checked, keyUnlock: $('kUnlock').checked,
    autoLock: $('aLock').checked, autoUnlock: $('aUnlock').checked,
    keepBluetoothParked: $('aKeepBt').checked,
    near: +$('aNear').value, away: +$('aAway').value,
    safeZoneEnabled: $('aSafe').checked, safeZoneRadiusM: +$('aSafeR').value || 100,
    approachMirrors: $('apMir').checked, approachFlash: $('apFlash').checked, approachTelegram: $('apTg').checked,
    leaveMirrors: $('lvMir').checked, leaveWindows: $('lvWin').checked, leaveSentry: $('lvSen').checked, leaveTelegram: $('lvTg').checked
  };
}
$('aSave').addEventListener('click', async () => { await saveAccess(); loadAccess(); });
$('aAddBtn').addEventListener('click', async () => {
  const sel = $('aAddSel');
  if (!sel.value) { say('בחרו טלפון מצומד'); return; }
  const name = sel.options[sel.selectedIndex] ? sel.options[sel.selectedIndex].textContent.split(' · ')[0] : sel.value;
  const r = await postAccess({addPhone: {mac: sel.value, name}});
  say(r.ok ? 'הטלפון נוסף' : 'הוספה נכשלה');
  loadAccess();
});
$('aRefreshPhones').addEventListener('click', () => loadAccess());
$('aLogRefresh').addEventListener('click', () => loadAccess());
$('aBtOn').addEventListener('click', async () => {
  const r = await fetch('/api/access/bluetooth', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: '{}'});
  say(r.ok ? 'מנסה להדליק בלוטות׳' : 'ההדלקה נכשלה');
  loadAccess();
});
$('aCalNear').addEventListener('click', async () => {
  const r = await fetch('/api/access', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({calibrate: 'near'})});
  const j = await r.json().catch(() => ({})); say(r.ok ? (j.message || ('נשמר סף קרוב: ' + or(j.near, ''))) : (j.error || j.message || 'אין אות')); loadAccess();
});
$('aCalAway').addEventListener('click', async () => {
  const r = await fetch('/api/access', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({calibrate: 'away'})});
  const j = await r.json().catch(() => ({})); say(r.ok ? (j.message || ('נשמר סף רחוק: ' + or(j.away, ''))) : (j.error || j.message || 'אין אות')); loadAccess();
});
$('aSafeHere').addEventListener('click', async () => {
  const r = await fetch('/api/access', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify({safeZoneHere: true})});
  const j = await r.json().catch(() => ({})); say(r.ok ? 'המיקום הנוכחי הוגדר כאזור בטוח' : (j.error || 'אין מיקום')); loadAccess();
});
const EV = {ota_check:'בדיקת עדכון', ota_updated:'עודכנה גרסה', ota_install:'התקנת עדכון', ota_failed:'עדכון', approach:'התקרבות', leave:'התרחקות', auto_lock:'נעילה אוטומטית', auto_unlock:'פתיחה אוטומטית',
  manual_lock:'נעילה ידנית', manual_unlock:'פתיחה ידנית', control:'שליטה ברכב', blocked_door_open:'נעילה נחסמה: דלת פתוחה',
  blocked_door_unknown:'נעילה דולגה: מצב הדלתות לא ידוע', blocked_inside:'נעילה דולגה: הנהג ברכב',
  blocked_safe_zone:'פתיחה נחסמה: אזור בטוח', fob_near:'השלט התקרב', fob_away:'השלט התרחק',
  blocked_no_exit:'נעילה דולגה: עוד לא יצאת מהרכב', phone_auto:'טלפון נבחר אוטומטית', vr_assistant:'עוזר קולי',
  handle_unlock:'פתיחה בידית', key_button_unlock:'פתיחה בכפתור השלט'};
const SRC = {app:'מסך הרכב', system:'מערכת', phone:'קרבת הטלפון', fob:'קרבת השלט', dashboard:'האפליקציה', telegram:'טלגרם', automation:'אוטומציה', handle:'ידית', key_button:'כפתור שלט'};
let actFilter = 'all', actRev = null, actAt = 0, actId = 0;
/** Status carries a counter that moves with every new entry (every 3 s); the list reloads only then. */
window.activityChanged = rev => {
  if (rev == null ? Date.now() - actAt < 10000 : rev === actRev) return;
  loadActivity();
  if ($('accessBox').open) loadAccess();
};
async function loadActivity() {
  const id = ++actId;
  try {
    const r = await fetch('/api/activity?filter=' + actFilter, {cache: 'no-store'});
    if (!r.ok) throw Error();
    const j = await r.json();
    if (id !== actId) return;
    actRev = j.rev == null ? null : j.rev; actAt = Date.now();
    $('actFresh').textContent = 'מתעדכן לבד · עודכן ' + new Date().toLocaleTimeString('he-IL');
    const rows = (j.entries || []).slice().reverse();
    const ul = $('actList');
    if (!rows.length) { ul.innerHTML = '<li class="muted">אין עדיין רשומות</li>'; return; }
    ul.textContent = '';
    rows.slice(0, 80).forEach(e => {
      const li = document.createElement('li');
      const when = e.t ? new Date(e.t).toLocaleString('he-IL', {hour:'2-digit', minute:'2-digit', day:'2-digit', month:'2-digit'}) : '';
      li.innerHTML = '<span></span><span class="v"></span>';
      li.querySelector('span').textContent = (doorTitle(e.event, e.source) || EV[e.event] || e.event) + (e.ok === false ? ' · נכשל' : '');
      li.querySelector('.v').textContent = [doorTitle(e.event, e.source) ? '' : SRC[e.source] || e.source, e.rssi != null ? e.rssi + ' dBm' : '', e.detail || '', when].filter(Boolean).join(' · ');
      ul.append(li);
    });
  } catch (e) { if (id === actId) $('actFresh').textContent = 'אין חיבור לרכב כרגע. הרשימה תתעדכן כשהוא יחזור'; }
}
document.querySelectorAll('#actFilter .chip').forEach(b => b.addEventListener('click', () => {
  actFilter = b.dataset.f;
  document.querySelectorAll('#actFilter .chip').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
  loadActivity();
}));
$('actClear').addEventListener('click', async () => {
  if (!confirm('לנקות את יומן הפעילות?')) return;
  await fetch('/api/activity/clear', {method: 'POST', headers: {'x-shomer-req': '1'}});
  loadActivity();
});
window.loadActivity = loadActivity;
loadActivity();
}

// ---------- Sentry schedule ----------
{
const $ = id => document.getElementById(id);
const DAYS = ['א', 'ב', 'ג', 'ד', 'ה', 'ו', 'ש'];
let editing = false;
function ruleEl(days, from, to) {
  const d = document.createElement('div'); d.className = 'item sched';
  const chips = document.createElement('div'); chips.className = 'days';
  DAYS.forEach((n, i) => { const b = document.createElement('button'); b.type = 'button'; b.textContent = n; b.dataset.d = i;
    b.setAttribute('aria-pressed', String(days.includes(i))); b.addEventListener('click', () => { editing = true; b.setAttribute('aria-pressed', String(b.getAttribute('aria-pressed') !== 'true')); }); chips.append(b); });
  const t = document.createElement('div'); t.className = 'row';
  t.innerHTML = '<span><input type="time" class="txt tm" value="' + from + '"> עד <input type="time" class="txt tm" value="' + to + '"></span><button type="button" class="rule-del">מחיקה</button>';
  t.querySelector('.rule-del').addEventListener('click', () => { editing = true; d.remove(); });
  t.querySelectorAll('input').forEach(x => x.addEventListener('input', () => editing = true));
  d.append(chips, t); return d;
}
function setMode(m) {
  document.querySelectorAll('#sMode button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.m === m)));
  $('sRules').hidden = m !== 'sched'; $('sAddRule').hidden = m !== 'sched';
  if (m === 'sched' && !$('sRules').children.length) $('sRules').append(ruleEl([0, 1, 2, 3, 4, 5, 6], '22:00', '06:00'));
}
window.paintSchedule = text => {
  if (editing) return;
  $('sRules').textContent = '';
  (text ? text.split(';') : []).forEach(p => { const m = p.match(/^([0-6]+)@(\d\d:\d\d)-(\d\d:\d\d)$/); if (m) $('sRules').append(ruleEl([...m[1]].map(Number), m[2], m[3] === '24:00' ? '23:59' : m[3])); });
  setMode(text ? 'sched' : 'always');
};
window.readSchedule = () => {
  editing = false;
  if (document.querySelector('#sMode [aria-pressed="true"]').dataset.m === 'always') return '';
  return [...document.querySelectorAll('#sRules .sched')].map(r => {
    const days = [...r.querySelectorAll('.days [aria-pressed="true"]')].map(b => b.dataset.d).join('');
    const [a, b] = [...r.querySelectorAll('input')].map(x => x.value || '00:00');
    return days ? days + '@' + a + '-' + (b === '23:59' ? '24:00' : b) : '';
  }).filter(Boolean).join(';');
};
document.querySelectorAll('#sMode button').forEach(b => b.addEventListener('click', () => { editing = true; setMode(b.dataset.m); }));
$('sAddRule').addEventListener('click', () => { editing = true; $('sRules').append(ruleEl([5, 6], '00:00', '23:59')); });
}

// ---------- remote access ----------
{
const $ = id => document.getElementById(id);
const say = t => { const h = $('hint'); h.textContent = t; h.hidden = false; setTimeout(() => h.hidden = true, 4000); };
let painting = false;
/** While the owner is picking or filling a provider, the 15 s poll must not snap the tab back. */
let remoteHold = false;
let remoteWanted = null;
let remoteWantedMode = null;
function sayRemote(t, bad) {
  const m = $('rMsg');
  if (m) { m.textContent = t || ''; m.hidden = !t; m.classList.toggle('bad', !!bad); m.classList.toggle('ok', !!t && !bad); }
  if (t) say(t);
}
function paintProv(p) {
  document.querySelectorAll('#rProv button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.p === p)));
  const cf = p === 'cloudflare';
  $('rSetup').hidden = cf; $('rCf').hidden = !cf;
  if (cf) $('rCfSetup').open = true;
}
function paintCfMode(m) {
  document.querySelectorAll('#rCfMode button').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.m === m)));
  $('rCfNamed').hidden = m === 'quick';
  $('rCfQuickHint').hidden = m !== 'quick';
}
function applyRemote(j) {
  painting = true; $('rOn').checked = !!j.enabled; painting = false;
  const prov = j.provider === 'cloudflare' ? 'cloudflare' : 'zrok';
  const mode = j.cfMode === 'quick' ? 'quick' : 'named';
  if (!remoteHold) {
    paintProv(prov); paintCfMode(mode);
  } else {
    if (remoteWanted) paintProv(remoteWanted);
    if (remoteWantedMode) paintCfMode(remoteWantedMode);
    if ((!remoteWanted || prov === remoteWanted) && (!remoteWantedMode || mode === remoteWantedMode)) {
      remoteHold = false; remoteWanted = null; remoteWantedMode = null;
      paintProv(prov); paintCfMode(mode);
    }
  }
  $('rState').textContent = 'מצב: ' + (j.state || '—') + (!j.telegram ? ' · צריך קודם לחבר טלגרם' : '');
  const shown = remoteHold && remoteWanted ? remoteWanted : prov;
  if (shown === 'zrok' && !j.hasToken && !$('rSetup').open) $('rSetup').open = true;
  if (shown === 'cloudflare' && (remoteWantedMode || mode) !== 'quick' && !j.hasCfToken && !$('rCfSetup').open) $('rCfSetup').open = true;
  if (j.cfUrl && !$('rCfUrl').value) $('rCfUrl').value = j.cfUrl;
  $('rUrlBox').hidden = !j.url;
  $('rUrl').textContent = j.url || '';
  $('rUrl').href = j.url || '#';
}
// Background refresh: a single dropped request over the tunnel is normal. No pop-up for it; after three
// misses in a row a quiet line in the card says so, and the next good answer clears it.
let remoteMiss = 0;
async function loadRemote() {
  let ok = false;
  try {
    const r = await fetch('/api/remote');
    const j = await r.json().catch(() => ({}));
    if (r.ok) { ok = true; applyRemote(j); }
  } catch (e) {}
  remoteMiss = ok ? 0 : remoteMiss + 1;
  const m = $('rMsg');
  if (ok && m && m.classList.contains('bad')) { m.hidden = true; m.classList.remove('bad'); }
  if (!ok && remoteMiss >= 3 && !remoteHold && m) { m.textContent = 'החיבור לרכב לא יציב כרגע · מנסה שוב'; m.hidden = false; m.classList.add('bad'); }
}
async function post(body) {
  try {
    const r = await fetch('/api/remote', {method: 'POST', headers: {'Content-Type': 'application/json', 'x-shomer-req': '1'}, body: JSON.stringify(body)});
    const j = await r.json().catch(() => ({}));
    if (!r.ok) { sayRemote(j.error || 'לא הצליח לשמור', true); if (!remoteHold) loadRemote(); return false; }
    sayRemote('נשמר', false);
    if (j.provider) applyRemote(j); else await loadRemote();
    return true;
  } catch (e) {
    sayRemote('אין חיבור לרכב כרגע', true);
    return false;
  }
}
$('rOn').addEventListener('change', e => { if (!painting) post({enabled: e.target.checked}); });
document.querySelectorAll('#rProv button').forEach(b => b.addEventListener('click', () => {
  if (painting) return;
  remoteHold = true; remoteWanted = b.dataset.p; remoteWantedMode = null;
  paintProv(b.dataset.p);
  post({provider: b.dataset.p});
}));
document.querySelectorAll('#rCfMode button').forEach(b => b.addEventListener('click', () => {
  if (painting) return;
  remoteHold = true; remoteWanted = 'cloudflare'; remoteWantedMode = b.dataset.m;
  paintProv('cloudflare'); paintCfMode(b.dataset.m);
  post({cfMode: b.dataset.m, provider: 'cloudflare'});
}));
$('rTokSave').addEventListener('click', () => { if ($('rToken').value) post({token: $('rToken').value}).then(ok => { if (ok) $('rToken').value = ''; }); });
$('rTokClear').addEventListener('click', () => { if (confirm('לנתק את חשבון zrok? הכתובת הנוכחית תפסיק לעבוד.')) post({clearToken: true}); });
$('rCfSave').addEventListener('click', () => {
  remoteHold = true; remoteWanted = 'cloudflare'; remoteWantedMode = 'named';
  paintProv('cloudflare'); paintCfMode('named');
  const body = {provider: 'cloudflare', cfMode: 'named'};
  if ($('rCfToken').value) body.cfToken = $('rCfToken').value;
  body.cfUrl = $('rCfUrl').value || '';
  post(body).then(ok => { if (ok) $('rCfToken').value = ''; });
});
$('rCfClear').addEventListener('click', () => { if (confirm('לנתק את Cloudflare Tunnel?')) post({clearCfToken: true, cfUrl: ''}); });
$('rCopy').addEventListener('click', () => { navigator.clipboard && navigator.clipboard.writeText($('rUrl').textContent); say('הועתק'); });
['rCfToken', 'rCfUrl', 'rToken'].forEach(id => $(id).addEventListener('input', () => { remoteHold = true; }));
loadRemote(); setInterval(loadRemote, 15000);
async function loadParked() {
  try {
    const j = await (await fetch('/api/parked')).json();
    painting = true; $('pHold').checked = j.hold !== false; $('pHoldOff').hidden = j.hold !== false; $('pHoldNow').textContent = j.holdState || '—'; $('pWifi').checked = !!j.wifiKeepalive; $('pCell').checked = !!j.cellKeepalive; painting = false;
    $('pNow').textContent = [j.wifi, j.cell, j.probe].filter(Boolean).join(' · ') || '—';
  } catch (e) {}
}
$('pHold').addEventListener('change', async e => { if (!painting) { await fetch('/api/parked', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({hold: e.target.checked})}); loadParked(); } });
$('pWifi').addEventListener('change', async e => { if (!painting) { await fetch('/api/parked', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({wifiKeepalive: e.target.checked})}); loadParked(); } });
$('pCell').addEventListener('change', async e => { if (!painting) { await fetch('/api/parked', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({cellKeepalive: e.target.checked})}); loadParked(); } });
loadParked(); setInterval(loadParked, 20000);
}

// ---------- connected devices & optional biometrics ----------
{
const $ = id => document.getElementById(id);
const say = t => { const h = $('hint'); h.textContent = t; h.hidden = false; setTimeout(() => h.hidden = true, 4000); };
const when = t => t ? new Date(t).toLocaleString('he-IL', {day:'numeric', month:'numeric', hour:'2-digit', minute:'2-digit'}) : '—';
async function loadDev() {
  try {
    const j = await (await fetch('/api/sessions')).json();
    const ul = $('devList'); ul.textContent = '';
    const rows = j.devices || [];
    if (!rows.length) { ul.innerHTML = '<li class="muted">אין מכשירים מחוברים</li>'; return; }
    rows.forEach(d => {
      const li = document.createElement('li');
      const a = document.createElement('span');
      a.textContent = (d.label || 'דפדפן') + (d.current ? ' · המכשיר הזה' : '');
      const v = document.createElement('span'); v.className = 'v';
      v.textContent = 'נראה ' + when(d.lastSeen) + ' · עד ' + when(d.expires);
      const b = document.createElement('button'); b.className = 'btn'; b.type = 'button'; b.textContent = 'נתק';
      b.addEventListener('click', async () => {
        await fetch('/api/sessions/revoke', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({id: d.id})});
        if (d.current) { location.reload(); return; }
        loadDev();
      });
      const right = document.createElement('span'); right.style.display = 'flex'; right.style.gap = '8px'; right.style.alignItems = 'center';
      right.append(v, b); li.append(a, right); ul.append(li);
    });
  } catch (e) { $('devList').innerHTML = '<li class="muted">לא זמין</li>'; }
}
$('devAll').addEventListener('click', async () => {
  if (!confirm('לנתק את כל המכשירים? תצטרכו להיכנס שוב.')) return;
  await fetch('/api/sessions/revoke-all', {method:'POST', headers:{'x-shomer-req':'1'}});
  location.reload();
});
async function loadBio() {
  try {
    const j = await (await fetch('/api/bio')).json();
    $('bioOn').checked = !!j.enabled;
    const https = location.protocol === 'https:';
    $('bioHint').textContent = !https
      ? 'אישור ביומטרי דורש HTTPS. ברשת הביתית (HTTP) השליטה ממשיכה לעבוד כרגיל.'
      : (j.registered ? 'רשום במכשיר. בפתיחה ובתא מטען יתבקש אישור.' : 'אפשר לרשום Face ID או טביעת אצבע במכשיר הזה.');
    $('bioReg').hidden = !https;
  } catch (e) {}
}
$('bioOn').addEventListener('change', async e => {
  await fetch('/api/bio', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({enabled: e.target.checked})});
  loadBio();
});
$('bioReg').addEventListener('click', async () => {
  try {
    const opt = await (await fetch('/api/bio/register/options', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body:'{}'})).json();
    if (opt.error) { say(opt.error); return; }
    const cred = await navigator.credentials.create({publicKey: {
      challenge: window.unb64url(opt.challenge),
      rp: opt.rp, user: {id: window.unb64url(opt.user.id), name: opt.user.name, displayName: opt.user.displayName},
      pubKeyCredParams: opt.pubKeyCredParams, timeout: opt.timeout, attestation: 'none',
      authenticatorSelection: opt.authenticatorSelection
    }});
    const r = await fetch('/api/bio/register', {method:'POST', headers:{'Content-Type':'application/json','x-shomer-req':'1'}, body: JSON.stringify({
      clientDataJSON: window.b64url(cred.response.clientDataJSON),
      attestationObject: window.b64url(cred.response.attestationObject)
    })});
    const j = await r.json().catch(() => ({}));
    say(r.ok ? 'המכשיר נרשם' : (j.error || 'הרישום נכשל'));
    loadBio();
  } catch (e) { say(e.message || 'הרישום בוטל'); }
});
loadDev(); loadBio();
}
// The car's screen reads the files from the car itself: no offline copy that could go stale there.
if ('serviceWorker' in navigator && !/ ShomerCar/.test(navigator.userAgent)) navigator.serviceWorker.register('/sw.js').catch(() => {});

/* Read-only power check. A lost connection is never evidence of shutdown. */
{
  const byId = id => document.getElementById(id);
  const begin = byId('checkPark'), verify = byId('checkOff'), note = byId('powerFeedback');
  let expires = 0, expiry, pending;
  function reset() {
    clearTimeout(expiry);
    expires = 0;
    verify.disabled = true;
  }
  async function read(after) {
    if (pending) return;
    if (!after) reset();
    if (after && Date.now() >= expires) { reset(); note.textContent = 'חלון האימות הסתיים'; return; }
    const controller = new AbortController();
    pending = controller;
    const timeout = setTimeout(() => controller.abort(), 6000);
    begin.disabled = verify.disabled = true;
    note.textContent = 'קורא את מצב הרכב…';
    try {
      const r = await fetch('/api/power/check', {method:'POST', cache:'no-store',
        headers:{'x-shomer-req':'1'}, signal:controller.signal});
      if (!r.ok) throw Error();
      const s = await r.json();
      if (controller.signal.aborted || (after && Date.now() >= expires)) throw Error();
      const stamp = new Date().toLocaleTimeString('he-IL') + ' · ';
      let msg;
      if (s.power === 'OFF') {
        msg = after ? 'הכיבוי אומת לפי דיווח הרכב' : 'הרכב כבר כבוי';
        reset();
      } else if (s.power === 'ACCESSORY') {
        msg = 'מצב אביזרים · כיבוי מלא לא אומת';
      } else if (s.power === 'ON' && s.ready === true && s.gear === 'P' && s.speed === 0) {
        if (after) msg = 'הרכב עדיין מדווח שהוא דולק ב־P';
        else {
          expires = Date.now() + 120000;
          expiry = setTimeout(() => { reset(); note.textContent = 'חלון האימות הסתיים'; }, 120000);
          msg = 'הרכב דולק · P · 0 קמ״ש. כבו ידנית ואז לחצו על אימות כיבוי';
        }
      } else {
        reset();
        msg = 'לא ניתן לאמת חניה בעמידה · התחילו מחדש';
      }
      note.textContent = stamp + msg;
    } catch {
      note.textContent = 'אין קריאה עדכנית. הכיבוי לא אומת';
    } finally {
      clearTimeout(timeout);
      pending = null;
      begin.disabled = false;
      verify.disabled = Date.now() >= expires;
    }
  }
  begin.onclick = () => read(false);
  verify.onclick = () => read(true);
  byId('logout').addEventListener('click', () => {
    if (pending) pending.abort(); reset(); note.textContent = 'טרם בוצעה בדיקה';
  });
}

/* Phone stages a file only. Android handles approval on the car. */
{
  const el = id => document.getElementById(id);
  const picker = el('apkFile'), upload = el('apkUpload'), cancel = el('apkCancel');
  const line = el('apkStatus'), progress = el('apkProgress');
  let controller;
  cancel.onclick = () => { if (controller) controller.abort(); };
  upload.onclick = async () => {
    const file = picker.files[0];
    if (!file || !/\.apk$/i.test(file.name) || !file.size || file.size > 96*1024*1024) {
      line.textContent = 'יש לבחור קובץ APK עד 96 מגה לאחר חילוץ מהארכיון';
      return;
    }
    if (!confirm('להעביר את העדכון לרכב? קובץ קודם שממתין להתקנה יוחלף בסיום.')) return;
    upload.disabled = picker.disabled = true;
    progress.hidden = cancel.hidden = false;
    progress.value = 0;
    controller = new AbortController();
    let id = '';
    async function send(op, body, offset) {
      const headers = {'x-shomer-req':'1','x-update-id':id,'x-update-size':String(file.size),
        'x-update-offset':String(offset || 0),'Content-Type':'application/octet-stream'};
      const r = await fetch('/api/update/' + op, {method:'POST',headers,body,signal:controller.signal});
      const data = await r.json();
      if (!r.ok) throw Error(data.error || 'ההעברה נכשלה');
      return data;
    }
    try {
      line.textContent = 'בודק שהליבה פעילה…';
      id = (await send('begin')).id;
      if (!id) throw Error('לא ניתן להתחיל בהעברה');
      for (let pos=0;pos<file.size;) {
        const end = Math.min(pos+262144,file.size);
        await send('chunk',file.slice(pos,end),pos);
        pos=end;
        progress.value = Math.floor(pos*100/file.size);
        line.textContent = 'מעביר לרכב · ' + progress.value + '%';
      }
      cancel.hidden = true;
      await send('finish');
      line.textContent = 'הקובץ ממתין לבדיקה במשך 24 שעות. במסך הרכב בחרו ״עדכון גרסה״.';
    } catch(e) {
      line.textContent = controller.signal.aborted ? 'ההעברה בוטלה' : 'יש לבדוק את מצב ההעברה · ' + e.message;
      if (id) fetch('/api/update/cancel',{method:'POST',headers:{'x-shomer-req':'1','x-update-id':id}}).catch(()=>{});
    } finally {
      upload.disabled = picker.disabled = false;
      cancel.hidden = progress.hidden = true;
      controller = null;
    }
  };
}

let vrHoldUntil = 0;
function paintVr(v) {
  const sw = document.getElementById('vrOn');
  const note = document.getElementById('vrNow');
  if (!sw || !note) return;
  if (!v) { note.textContent = 'כיבוי מפנה ליבת מעבד שלמה ל־CarPlay · הפיך בכל רגע'; return; }
  if (Date.now() < vrHoldUntil) return;
  if (document.activeElement !== sw) sw.checked = !!v.enabled;
  sw.disabled = v.installed === false;
  note.textContent = v.installed === false
    ? 'המסייע הקולי של BYD לא מותקן ברכב הזה'
    : (v.detail || (v.enabled ? 'דולק · כיבוי מפנה ליבת מעבד שלמה ל־CarPlay · הפיך בכל רגע'
      : 'כבוי · אפשר להדליק שוב בכל רגע'));
}
{
  const sw = document.getElementById('vrOn');
  if (sw) sw.onchange = async () => {
    const want = sw.checked;
    vrHoldUntil = Date.now() + 8000;
    sw.disabled = true;
    const note = document.getElementById('vrNow');
    if (note) note.textContent = want ? 'מדליק את המסייע הקולי…' : 'מכבה את המסייע הקולי…';
    const ui = (typeof window !== 'undefined' && window.shomerUI) || {};
    const api = ui.api, hint = ui.hint || (() => {});
    try {
      const r = await api('/api/system/vr-assistant', {enabled: want});
      vrHoldUntil = 0;
      paintVr(r);
      if (!r.ok) { sw.checked = !want; hint(r.error || 'השינוי לא אומת'); }
    } catch (e) {
      sw.checked = !want;
      hint('אין חיבור לרכב');
    } finally {
      sw.disabled = false;
    }
  };
}

function paintBoot(b) {
  if (!b) return;
  document.getElementById('bootNow').textContent = b.lateMin > 0
    ? 'בהפעלה האחרונה של מחשב הרכב Shomer עלה רק אחרי ' + b.lateMin + ' דק׳.' + (b.checkAutostart ? ' המתג של BYD עוד לא כובה.' : ' המתג של BYD כבוי, אז זו לא הסיבה.')
    : b.checkAutostart ? 'המתג של BYD עוד לא כובה מאז העדכון האחרון' : 'תקין. המתג של BYD כבוי';
  document.getElementById('bootBanner').hidden = !(/ ShomerCar/.test(navigator.userAgent) && b.checkAutostart);
}
{
  const el = id => document.getElementById(id);
  const paint = c => {
    el('clNow').textContent = c.error && c.hasToken ? 'השליחה האחרונה נכשלה: ' + c.error
      : !c.hasToken ? 'לא מחובר. היומן נשמר רק ברכב.'
      : c.lastOk ? 'נשלח לאחרונה ' + new Date(c.lastOk).toLocaleString('he-IL', {day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit'}) : 'מחובר, עוד לא נשלח';
    el('clSend').disabled = !c.hasToken;
  };
  const send = async (b, body) => {
    b.disabled = true; el('clNow').textContent = 'שולח…';
    const r = await window.shomerUI.api('/api/cloudlog', body);
    if ('hasToken' in r) paint(r); else el('clNow').textContent = r.error || 'השליחה נכשלה';
    b.disabled = false;
    return r;
  };
  el('bootOpen').onclick = () => { location.href = 'shomer://autostart'; };
  el('clSend').onclick = () => send(el('clSend'), {});
  el('clSave').onclick = async () => {
    const t = el('clToken').value.trim();
    if (t && (await send(el('clSave'), {token: t})).ok) el('clToken').value = '';
  };
  document.addEventListener('click', e => {
    if (e.target.closest('[data-open="v-system"]')) fetch('/api/cloudlog').then(r => r.json()).then(c => 'hasToken' in c && paint(c)).catch(() => {});
  });
}
function paintOta(o) {
  const el = id => document.getElementById(id);
  if (!o || !el('otaNow')) return;
  el('otaNow').textContent = 'גרסה נוכחית ' + (o.currentName || '—');
  el('otaLatest').textContent = o.latestName ? ('גרסה זמינה ' + o.latestName) : 'גרסה זמינה —';
  el('otaStatus').textContent = o.message || 'מוכן לבדיקה';
  el('otaProgress').value = o.progress || 0;
  el('otaTokState').textContent = o.hasToken ? 'אסימון שמור' : 'אין אסימון שמור';
  const busy = ['checking','downloading','verifying','installing'].includes(o.state);
  el('otaCheck').disabled = busy;
  el('otaInstall').disabled = busy || !o.newer;
  const banner = el('otaBanner');
  if (banner) {
    banner.hidden = !o.newer;
    if (o.newer) {
      el('otaBannerTitle').textContent = 'יש גרסה חדשה ' + (o.latestName || '');
      el('otaBannerNote').textContent = busy || o.state === 'failed' ? o.message : 'עכשיו מותקנת ' + (o.currentName || '—');
      el('otaBannerGo').disabled = busy;
      el('otaBannerGo').textContent = !busy ? (o.state === 'failed' ? 'ניסיון נוסף' : 'עדכון') : o.state === 'downloading' ? (o.progress || 0) + '%' : 'מתקין…';
    }
  }
}
{
  const ui = (typeof window !== 'undefined' && window.shomerUI) || {};
  const api = ui.api, hint = ui.hint || (() => {});
  const go = document.getElementById('otaBannerGo');
  if (go) go.onclick = async () => {
    if (!confirm('לעדכן עכשיו? Shomer ייסגר לכדקה ויעלה לבד בגרסה החדשה.')) return;
    const r = await api('/api/ota/install', {});
    paintOta(r);
    hint(r.message || r.error || 'העדכון התחיל');
  };
  const check = document.getElementById('otaCheck');
  const install = document.getElementById('otaInstall');
  if (check) check.onclick = async () => {
    check.disabled = true;
    const r = await api('/api/ota/check', {});
    paintOta(r);
    if (r.error) hint(r.error);
  };
  if (install) install.onclick = async () => {
    if (!confirm('להוריד ולהתקין את העדכון עכשיו?')) return;
    install.disabled = true;
    const r = await api('/api/ota/install', {});
    paintOta(r);
    if (r.error) hint(r.error);
  };
  const save = document.getElementById('otaTokSave');
  const clear = document.getElementById('otaTokClear');
  if (save) save.onclick = async () => {
    const token = ((document.getElementById('otaToken') || {}).value || '').trim();
    const r = await api('/api/ota/conf', token ? {token} : {});
    document.getElementById('otaToken').value = '';
    paintOta(r);
    hint(r.ok ? 'האסימון נשמר' : (r.error || 'לא נשמר'));
  };
  if (clear) clear.onclick = async () => {
    const r = await api('/api/ota/conf', {clearToken:true});
    paintOta(r);
    hint(r.ok ? 'האסימון נמחק' : (r.error || 'לא נמחק'));
  };
  const picker = document.getElementById('otaApkFile');
  const upload = document.getElementById('otaApkUpload');
  const line = document.getElementById('otaApkStatus');
  const progress = document.getElementById('otaApkProgress');
  if (upload && picker) upload.onclick = () => {
    const file = picker.files && picker.files[0];
    if (!file || !/\.apk$/i.test(file.name) || !file.size || file.size > 120*1024*1024) {
      if (line) line.textContent = 'יש לבחור קובץ APK עד 120 מגה';
      return;
    }
    if (!confirm('להעלות ולהתקין את הקובץ עכשיו?')) return;
    upload.disabled = picker.disabled = true;
    if (progress) { progress.hidden = false; progress.value = 0; }
    if (line) line.textContent = 'מעלה לרכב…';
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/ota/upload');
    xhr.setRequestHeader('x-shomer-req', '1');
    xhr.setRequestHeader('Content-Type', 'application/vnd.android.package-archive');
    xhr.upload.onprogress = (ev) => {
      if (!ev.lengthComputable) return;
      const pct = Math.floor(ev.loaded * 100 / ev.total);
      if (progress) progress.value = pct;
      if (line) line.textContent = 'מעלה לרכב · ' + pct + '%';
    };
    xhr.onload = () => {
      let data = {};
      try { data = JSON.parse(xhr.responseText || '{}'); } catch (e) {}
      if (xhr.status >= 200 && xhr.status < 300 && data.ok) {
        if (line) line.textContent = data.message || 'הקובץ אומת וההתקנה התחילה';
        paintOta(data);
      } else if (line) line.textContent = data.error || data.message || 'ההעלאה נכשלה';
      upload.disabled = picker.disabled = false;
    };
    xhr.onerror = () => {
      if (line) line.textContent = 'אין חיבור לרכב';
      upload.disabled = picker.disabled = false;
    };
    xhr.send(file);
  };
}

// ---------- navigation: category menus open focused screens with a back button ----------
{
const $ = id => document.getElementById(id);
const wide = () => matchMedia('(min-width: 900px)').matches;
let current = null;
function tabOf(view) { return view.closest('.tabview'); }
function close(push) {
  if (!current) return;
  const v = $(current), t = tabOf(v);
  v.hidden = true; t.classList.remove('viewing');
  if (current === 'v-access') $('accessBox').open = false;
  document.querySelectorAll('[data-open="' + current + '"]').forEach(b => b.removeAttribute('aria-current'));
  current = null;
  if (push !== false) splitDefault();
}
function open(id, push) {
  const v = $(id); if (!v) return;
  if (current === id) return;
  const prev = current; close(false);
  const t = tabOf(v);
  if (t.hidden) tap('#dock [data-tab="' + t.id.slice(4) + '"], #tabs [data-tab="' + t.id.slice(4) + '"]');
  v.hidden = false; t.classList.add('viewing'); current = id;
  document.querySelectorAll('[data-open="' + id + '"]').forEach(b => b.setAttribute('aria-current', 'true'));
  if (id === 'v-access') $('accessBox').open = true;
  if (id === 'v-climate') window.refreshClimate && window.refreshClimate();
  if (id === 'v-energy') window.loadParks && window.loadParks();
  if (push !== false && !(prev && wide() && t.classList.contains('split'))) history.pushState({view: id}, '');
  else if (push !== false) history.replaceState({view: id}, '');
  if (!(wide() && t.classList.contains('split'))) window.scrollTo(0, 0);
}
// On a wide screen the settings tab shows its menu and one open screen side by side.
function splitDefault() {
  const t = $('tab-settings');
  if (!t.hidden && wide() && !current) open(!$('rec').hidden ? 'v-rec' : 'v-remote', false);
}
function tap(sel) { const b = document.querySelector(sel); if (b) b.click(); }
window.shomerNav = {open, close};
document.addEventListener('click', e => {
  const o = e.target.closest('[data-open]');
  if (o) { open(o.dataset.open); return; }
  const g = e.target.closest('[data-go]');
  if (g) { tap('#dock [data-tab="' + g.dataset.go + '"]'); tap('#tabs [data-tab="' + g.dataset.go + '"]'); return; }
  if (e.target.closest('[data-back]')) { if (history.state && history.state.view) history.back(); else close(); }
});
window.addEventListener('popstate', e => {
  const id = e.state && e.state.view;
  if (id) open(id, false); else close();
});
document.querySelectorAll('#tabs button, #dock button').forEach(b => b.addEventListener('click', () => {
  if (current) { close(false); if (history.state && history.state.view) history.replaceState(null, ''); }
  setTimeout(splitDefault, 0);
}));
addEventListener('resize', () => { if (!current) splitDefault(); });
// A choice in a row of buttons is marked at once; the saved value repaints it a moment later.
document.addEventListener('click', e => {
  const b = e.target.closest('.seg button[aria-pressed]');
  if (b && !b.disabled) b.parentNode.querySelectorAll('button').forEach(x => x.setAttribute('aria-pressed', String(x === b)));
}, true);
$('quickClip').addEventListener('click', () => $('saveClip').click());
// Menu rows show a live one-line summary and hide when their feature is off.
const needs = {rec: 'rec', sentry: 'sentry', views: 'views', tg: 'tg'};
function sync() {
  document.querySelectorAll('[data-mirror]').forEach(el => {
    const src = $(el.dataset.mirror); const t = src && src.textContent.trim();
    if (t && t !== '—' && el.textContent !== t) el.textContent = t;
  });
  document.querySelectorAll('[data-needs]').forEach(el => { const src = $(needs[el.dataset.needs]); el.hidden = !src || src.hidden; });
}
setInterval(sync, 1000); sync();
// Light haptic tick on the round quick actions (Android only; iOS ignores it).
document.addEventListener('pointerdown', e => { if (e.target.closest('.qa') && navigator.vibrate) try { navigator.vibrate(6); } catch (x) {} }, {passive: true});
}

// ---------- parking energy: what the car's batteries lost while it was off ----------
{
const $ = id => document.getElementById(id);
const BANNER_MS = 3.5 * 3600e3;
const hm = ms => { const m = Math.max(0, Math.round(ms / 60000)); return m < 60 ? m + ' דק׳' : Math.floor(m / 60) + ':' + String(m % 60).padStart(2, '0') + ' שע׳'; };
const when = t => new Date(t).toLocaleString('he-IL', {weekday: 'short', day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit'});
const clock = t => new Date(t).toLocaleTimeString('he-IL', {hour: '2-digit', minute: '2-digit'});
const n = v => v != null && !isNaN(v);
const v1 = v => (+v).toFixed(1);
const ltr = t => { const s = document.createElement('bdi'); s.dir = 'ltr'; s.className = 'num'; s.textContent = t; return s; };
function lastOf(p, i) { const a = p.pts || []; for (let k = a.length - 1; k >= 0; k--) if (a[k] && n(a[k][i])) return a[k][i]; return null; }
// One line, e.g. "סוללה −2% (כ-0.53 קוט״ש, ₪0.34) · 12V 12.6→12.4V". HTML with numbers only (from our own API).
const L = t => '<bdi dir="ltr">' + t + '</bdi>';
const num = v => String(+v);
function useText(p, live) {
  const parts = [];
  const s0 = p.soc0, s1 = live ? lastOf(p, 1) : p.soc1;
  if (p.charged) parts.push('הרכב נטען בזמן החניה');
  else if (n(s0) && n(s1)) {
    const used = Math.max(0, s0 - s1), kwh = !live && n(p.kwh) ? p.kwh : null;
    if (used < 0.05) parts.push('סוללה גדולה: ללא ירידה'); else parts.push('סוללה ' + L('−' + num(Math.round(used * 10) / 10) + '%') + (kwh != null ? ' (כ-' + L(num(kwh)) + ' קוט״ש, ' + L('₪' + num(p.cost)) + ')' : ''));
  }
  const a = p.volt0, b = live ? lastOf(p, 2) : p.volt1;
  if (n(a) && n(b)) parts.push('מצבר ' + L('12V ' + v1(a) + '→' + v1(b) + 'V'));
  return parts.join(' · ') || 'הרכב לא מסר נתוני סוללה';
}
function placeLink(p) {
  if (!n(p.lat) || !n(p.lon)) return null;
  const a = document.createElement('a'); a.className = 'plink'; a.target = '_blank'; a.rel = 'noopener';
  a.href = 'https://maps.google.com/?q=' + (+p.lat).toFixed(5) + ',' + (+p.lon).toFixed(5);
  a.textContent = 'מיקום במפה'; return a;
}
// Samples come every ~5 min (thinned in very long parkings): a much longer step means nobody measured then.
function gaps(p) {
  const a = (p.pts || []).filter(x => x && x.length >= 3), st = [];
  for (let k = 1; k < a.length; k++) st.push(a[k][0] - a[k - 1][0]);
  const mid = st.slice().sort((x, y) => x - y)[Math.floor(st.length / 2)] || 0, lim = Math.max(15, mid * 3);
  const at = {}; let min = 0;
  st.forEach((d, k) => { if (d > lim) { at[a[k + 1][0]] = 1; min += d; } });
  return {at: at, min: min};
}
// Small chart: big-battery % (green) and 12V (amber) over the parking. No line where nothing was measured.
function spark(p) {
  const a = (p.pts || []).filter(x => x && x.length >= 3);
  if (a.length < 3) return null;
  const end = a[a.length - 1][0] || 1, hole = gaps(p).at;
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 300 64'); svg.setAttribute('class', 'pspark'); svg.setAttribute('preserveAspectRatio', 'none');
  [[1, '#2f9e6e'], [2, '#e0a030']].forEach(([i, color]) => {
    const pts = a.filter(x => n(x[i])); if (pts.length < 2) return;
    const vs = pts.map(x => +x[i]); let lo = Math.min(...vs), hi = Math.max(...vs);
    const pad = i === 1 ? 1 : 0.1; if (hi - lo < pad) { const m = (hi + lo) / 2; lo = m - pad / 2; hi = m + pad / 2; }
    const d = pts.map((x, k) => (k && !hole[x[0]] ? 'L' : 'M') + (4 + x[0] / end * 292).toFixed(1) + ' ' + (58 - (x[i] - lo) / (hi - lo) * 52).toFixed(1)).join(' ');
    const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
    path.setAttribute('d', d); path.setAttribute('fill', 'none'); path.setAttribute('stroke', color); path.setAttribute('stroke-width', '2'); path.setAttribute('vector-effect', 'non-scaling-stroke');
    svg.append(path);
  });
  return svg;
}
function row(label, value) {
  const r = document.createElement('div'); r.className = 'row';
  const a = document.createElement('span'); a.textContent = label;
  const b = document.createElement('span'); b.className = 'v';
  if (value instanceof Node) b.append(value); else b.textContent = value;
  r.append(a, b); return r;
}
function renderNow(p) {
  const box = $('eNow'); box.textContent = '';
  if (!p) { const m = document.createElement('p'); m.className = 'muted'; m.textContent = 'הרכב דולק עכשיו. המדידה מתחילה כשהרכב נכבה.'; box.append(m); return; }
  const dur = (p.last || Date.now()) - p.start;
  box.append(row('נכבה', when(p.start)), row('זמן בחניה', hm(Date.now() - p.start)));
  const s1 = lastOf(p, 1);
  if (n(p.soc0) && n(s1)) box.append(row('סוללה גדולה', ltr(v1(p.soc0) + '% → ' + v1(s1) + '%' + (p.soc0 > s1 ? '  (−' + v1(p.soc0 - s1) + '%)' : ''))));
  const b1 = lastOf(p, 2);
  if (n(p.volt0) && n(b1)) box.append(row('מצבר 12V', ltr(v1(p.volt0) + 'V → ' + v1(b1) + 'V')));
  if (n(p.voltMin)) box.append(row('12V הכי נמוך', ltr(v1(p.voltMin) + 'V')));
  box.append(row('Shomer החזיק את הרכב ער', hm(p.awakeMs || 0)), row('Sentry צפה', hm(p.sentryMs || 0)));
  box.append(row('מדידה אחרונה', ltr(clock(p.last || p.start))));
  const pl = placeLink(p); if (pl) box.append(row('איפה', pl));
  const sp = spark(p); if (sp) { box.append(sp); box.append(legend()); }
  return dur;
}
function legend() { const l = document.createElement('p'); l.className = 'plegend'; l.innerHTML = '<i class="d b"></i>סוללה גדולה <i class="d a"></i>12V'; return l; }
function renderList(parks) {
  const ul = $('eList'); ul.textContent = '';
  if (!parks.length) { const li = document.createElement('li'); li.className = 'muted'; li.textContent = 'עוד אין חניות שמורות. החניה הראשונה תישמר כשהרכב יודלק.'; ul.append(li); return; }
  parks.slice(0, 40).forEach(p => {
    const li = document.createElement('li'); li.className = 'park-card' + (p.end - p.start >= BANNER_MS ? ' long' : '');
    const top = document.createElement('div'); top.className = 'pc-top';
    const t = document.createElement('b'); t.textContent = when(p.start) + ' → ' + clock(p.end);
    const d = document.createElement('span'); d.className = 'v'; d.textContent = hm(p.end - p.start);
    top.append(t, d);
    const use = document.createElement('div'); use.className = 'pc-use'; use.innerHTML = useText(p, false);
    const meta = document.createElement('div'); meta.className = 'pc-meta';
    const bits = ['ער בגלל Shomer ' + hm(p.awakeMs || 0)];
    if (p.sentryMs) bits.push('Sentry ' + hm(p.sentryMs));
    const off = gaps(p).min; if (off) bits.push('לא נמדד ' + hm(off * 60000));
    if (n(p.voltMin)) bits.push('12V מינ׳ ' + v1(p.voltMin) + 'V');
    meta.textContent = bits.join(' · ');
    const pl = placeLink(p); if (pl) { meta.append(' · '); meta.append(pl); }
    li.append(top, use, meta);
    const sp = spark(p); if (sp) li.append(sp);
    ul.append(li);
  });
}
function banner(parks, now) {
  const b = $('parkBanner'), p = parks[0];
  const show = p && !now && p.end - p.start >= BANNER_MS && Date.now() - p.end < 12 * 3600e3 && localStorage.getItem('parkSeen') !== String(p.start);
  b.hidden = !show; if (!show) return;
  $('pbTitle').textContent = 'חניה ארוכה: ' + hm(p.end - p.start);
  $('pbLine').innerHTML = useText(p, false) + ' · הרכב היה ער ' + hm(p.awakeMs || 0);
  b.dataset.id = String(p.start);
}
let last = null;
window.loadParks = async function () {
  let h;
  try { const r = await fetch('/api/parks', {cache: 'no-store'}); if (!r.ok) return; h = await r.json(); } catch (e) { return; }
  last = h;
  const parks = h.parks || [], now = h.now || null;
  window.parkStart = now && now.start;
  renderNow(now); renderList(parks); banner(parks, now);
  const sum = $('parkSum');
  if (now) sum.innerHTML = 'מאז הכיבוי (' + hm(Date.now() - now.start) + '): ' + useText(now, true);
  else if (parks[0]) sum.innerHTML = 'בחניה האחרונה: ' + useText(parks[0], false);
};
$('pbClose').onclick = () => { localStorage.setItem('parkSeen', $('parkBanner').dataset.id || ''); $('parkBanner').hidden = true; };
$('pbMore').onclick = () => { localStorage.setItem('parkSeen', $('parkBanner').dataset.id || ''); $('parkBanner').hidden = true; window.shomerNav && window.shomerNav.open('v-energy'); };
window.loadParks();
setInterval(() => { if (!document.hidden) window.loadParks(); }, 120000);
document.addEventListener('visibilitychange', () => { if (!document.hidden) window.loadParks(); });
}
