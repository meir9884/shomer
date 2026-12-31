/** The diary on the home page: what Shomer did, in words, newest first. It joins the activity log
 *  (locks, climate, windows) with the parked events, which bring a picture and open the player.
 *  Runs on the car's WebView 74 too: no optional chaining, no flex gap. */
(() => {
  const D = {
    lock: '<rect x="5" y="11" width="14" height="10" rx="2.5"/><path d="M8 11V8a4 4 0 0 1 8 0v3"/>',
    unlock: '<rect x="5" y="11" width="14" height="10" rx="2.5"/><path d="M8 11V8a4 4 0 0 1 7.500-2"/>',
    eye: '<path d="M12 4l9 16H3zM12 10v4M12 17v.5"/>',
    air: '<path d="M12 3v18M4.200 7.500l15.600 9M4.200 16.500l15.600-9"/>',
    car: '<path d="M5 17h14M6.500 17l1.400-5.200A2 2 0 0 1 9.800 10.300h4.400a2 2 0 0 1 1.900 1.500L17.500 17M6 17v2.500M18 17v2.500"/>',
    shield: '<path d="M12 3 5 6v5c0 4.500 3 8.300 7 10 4-1.700 7-5.500 7-10V6z"/>',
    up: '<path d="M12 19V6M6 12l6-6 6 6"/>'
  };
  const BY = {dashboard: 'מהאפליקציה', app: 'ממסך הרכב', telegram: 'מהטלגרם', automation: 'מאוטומציה'};
  const DOOR = {auto_lock: 1, manual_lock: 1, auto_unlock: 0, manual_unlock: 0, handle_unlock: 0, key_button_unlock: 0};
  const HOW = {phone: 'אוטומטית, לפי הטלפון', fob: 'אוטומטית, לפי השלט', handle: 'בידית הדלת', key_button: 'בכפתור השלט'};
  const BLOCKED = {blocked_door_open: 'לא נעלתי: דלת פתוחה', blocked_inside: 'לא נעלתי: יש מישהו ברכב',
    blocked_door_unknown: 'לא נעלתי: מצב הדלתות לא ידוע', blocked_safe_zone: 'לא פתחתי: אזור בטוח'};
  const EVENT_GAP = 10 * 60000, SAME_GAP = 2 * 60000;

  /** One log line in words, or null when it is not worth telling (signal readings, update checks). */
  function line(e) {
    if (DOOR[e.event] != null) {
      const lock = DOOR[e.event] === 1;
      if (e.ok === false) return {t: e.t, icon: 'eye', hot: true, text: lock ? 'הנעילה לא הצליחה' : 'הפתיחה לא הצליחה', by: HOW[e.source] || BY[e.source] || ''};
      return {t: e.t, icon: lock ? 'lock' : 'unlock', text: lock ? 'הרכב ננעל' : 'הרכב נפתח', by: HOW[e.source] || BY[e.source] || ''};
    }
    if (BLOCKED[e.event]) return {t: e.t, icon: 'shield', text: BLOCKED[e.event], by: ''};
    if (e.event === 'ota_updated') return {t: e.t, icon: 'up', text: 'שומר עודכן', by: e.detail || ''};
    if (e.event === 'control' && e.detail) {
      if (e.ok === false) return {t: e.t, icon: 'eye', hot: true, text: 'פעולה לא הצליחה', by: [e.detail, BY[e.source]].filter(Boolean).join(' · ')};
      return {t: e.t, icon: /מזגן|קירור|חימום|מעלות|מאוורר/.test(e.detail) ? 'air' : 'car', text: e.detail, by: BY[e.source] || ''};
    }
    return null;
  }

  /** Log entries and parked clips as one list: repeats and bursts become one line with a count. */
  function build(entries, events, limit) {
    const all = (entries || []).map(line).filter(Boolean);
    (events || []).forEach(v => { if (/\.mp4$/.test(v.name)) all.push({t: v.t, icon: 'eye', hot: true, motion: true, text: 'תנועה ליד הרכב', by: '', clip: v}); });
    all.sort((a, b) => b.t - a.t);
    const out = [];
    for (const x of all) {
      const p = out[out.length - 1];
      if (p && p.text === x.text && p.by === x.by && p.last - x.t < (x.motion ? EVENT_GAP : SAME_GAP)) { p.n++; p.last = x.t; continue; }
      if (out.length >= limit) break;
      out.push(Object.assign({n: 1, last: x.t}, x));
    }
    return out;
  }

  const HM = new Intl.DateTimeFormat('he-IL', {hour: '2-digit', minute: '2-digit'});
  const DM = new Intl.DateTimeFormat('he-IL', {day: 'numeric', month: 'numeric'});
  function when(t, now) {
    const d = new Date(t), y = new Date(now); y.setDate(y.getDate() - 1);
    if (d.toDateString() === new Date(now).toDateString()) return HM.format(d);
    return (d.toDateString() === y.toDateString() ? 'אתמול' : DM.format(d)) + ', ' + HM.format(d);
  }

  /** The strip on top: what Shomer is doing now. Never says "guarding" when it is not known. */
  function strip(s, parkStart, now) {
    if (!s || !s.vehicle) return {text: 'אין קשר לרכב', sub: 'מנסה שוב', bad: true};
    const rec = s.recorder, file = rec && rec.recording, on = typeof file === 'string' && file.length > 3;
    const off = !!rec && rec.cameras === 'off', OFF = 'המצלמות כבויות ב-Shomer';
    if (s.vehicle.on) return on ? {text: 'מקליט', sub: s.vehicle.gear === 'P' ? 'הרכב דולק' : 'בנסיעה'} : {text: 'הרכב דולק', sub: off ? OFF : 'לא מקליט'};
    if (s.vehicle.power !== 'OFF' && s.vehicle.power !== 'ACCESSORY') return {text: 'מצב הרכב לא ידוע', sub: '', bad: true};
    const min = parkStart ? Math.max(0, Math.floor((now - parkStart) / 60000)) : 0;
    const time = !min ? '' : min < 60 ? min + ' דק׳' : Math.floor(min / 60) + ':' + String(min % 60).padStart(2, '0') + ' שע׳';
    if (off) return {text: 'הרכב חונה', sub: OFF};
    const guard = String(rec && rec.sentry && rec.sentryState || '');
    if (guard === 'שומר' || guard.indexOf('אירוע') === 0) return {text: 'שומר על הרכב', sub: time};
    if (guard.indexOf('נעצר') === 0) return {text: 'השמירה נעצרה', sub: guard.replace(/^נעצר:\s*/, ''), bad: true};
    return {text: 'הרכב חונה', sub: guard === 'מתחיל…' ? 'השמירה מתחילה' : guard && guard !== 'כבוי' ? guard : 'השמירה כבויה'};
  }
  window.shomerDiary = {line, build, when, strip};
  if (typeof document === 'undefined') return;

  const $ = id => document.getElementById(id);
  const make = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text) e.textContent = text; return e; };
  let entries = null, events = [], drawn = '', rev = null, at = 0;

  function draw() {
    const box = $('diary');
    if (!box || !entries) return;
    const list = build(entries, events, window.inCar ? 2 : 5), sign = new Date().toDateString() + JSON.stringify(list);
    if (sign === drawn) return;
    drawn = sign;
    box.textContent = '';
    if (!list.length) { box.append(make('p', 'sec', 'עוד לא קרה כלום. כל נעילה, פתיחה או תנועה ליד הרכב תופיע כאן.')); return; }
    list.forEach(x => {
      const li = make('div', 'li' + (x.hot ? ' hot' : '')), i = make('i'), d = make('div');
      i.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true">' + D[x.icon] + '</svg>';
      d.append(make('b', '', x.text + (x.motion && x.n > 1 ? ', ' + x.n + ' פעמים' : '')), make('small', '', [when(x.t, Date.now()), x.by].filter(Boolean).join(' · ')));
      if (x.clip && !window.inCar) {
        const c = {id: 'events/' + x.clip.name, t: x.clip.t, storage: x.clip.storage, parked: true, size: 0};
        const b = make('button', 'chp'); b.type = 'button';
        const pic = make('img'); pic.alt = ''; pic.onerror = () => pic.remove();
        pic.src = '/api/thumb?f=' + encodeURIComponent(c.id) + '&s=' + encodeURIComponent(c.storage || '');
        b.append(pic, make('span', '', 'צפייה בסרטון'));
        b.addEventListener('click', () => window.openClip && window.openClip(c));
        d.append(b);
      }
      li.append(i, d); box.append(li);
    });
  }
  async function load() {
    at = Date.now();
    try {
      const a = await fetch('/api/activity?filter=all', {cache: 'no-store'});
      if (a.ok) entries = (await a.json()).entries || [];
      const v = await fetch('/api/events', {cache: 'no-store'});
      if (v.ok) events = (await v.json()).events || [];
    } catch (e) {}
    draw();
  }
  /** Called with every status answer (3 s): the lists are fetched only after a change, or every two minutes. */
  window.diaryPaint = s => {
    const x = strip(s, window.parkStart, Date.now()), box = $('strip');
    if (box) {
      box.classList.toggle('bad', !!x.bad);
      $('stripTxt').textContent = x.text; $('stripSub').textContent = x.sub;
    }
    if (!s || $('tab-home').hidden) return;
    if (s.activityRev !== rev || Date.now() - at > 120000) { rev = s.activityRev; load(); }
  };
})();
