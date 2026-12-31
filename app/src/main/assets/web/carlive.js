/**
 * The camera page on the car's own screen (replaces live.js there). The picture is real video that the core draws
 * behind this page (ShomerPanel, app/LivePanel.kt); the page only says which camera and which part of it to show.
 * Until the video runs, or where it cannot (a computer preview), it shows quick stills with the same controls.
 */
(() => {
  if (!/ ShomerCar/.test(navigator.userAgent) && !/[?&]car\b/.test(location.search)) return;
  const CAMS = {all: 'כל המצלמות', front: 'קדמית', rear: 'אחורית', left: 'שמאל', right: 'ימין'};
  const TILE = {front: [0, 0], rear: [1, 0], left: [0, 1], right: [1, 1]}; // where each one sits in the 2x2 picture
  const ROUND = ['front', 'right', 'rear', 'left'];
  const MAX = 6;
  const icon = d => '<svg viewBox="0 0 24 24" aria-hidden="true">' + d + '</svg>';
  const tool = (id, text, d) => '<button type="button" class="cl-tool" id="' + id + '">' + icon(d) + '<span>' + text + '</span></button>';
  const cone = (cam, d, x, y) => '<g class="cone" data-cam="' + cam + '" role="button" aria-label="' + CAMS[cam] + '"><path d="' + d + '"/><text x="' + x + '" y="' + y + '">' + CAMS[cam] + '</text></g>';

  const el = document.createElement('div');
  el.className = 'cl';
  el.innerHTML =
    '<aside class="cl-side">' +
      '<div class="cl-head"><b id="clName"></b><span class="cl-live" id="clState"></span></div>' +
      '<svg class="cl-map" viewBox="0 0 330 316">' +
        cone('front', 'M128 78L66 16Q165 -12 264 16L202 78Q165 66 128 78Z', 165, 42) +
        cone('rear', 'M128 238L66 300Q165 328 264 300L202 238Q165 250 128 238Z', 165, 284) +
        cone('left', 'M116 92L52 28Q-18 158 52 288L116 224Q106 158 116 92Z', 62, 164) +
        cone('right', 'M214 92L278 28Q348 158 278 288L214 224Q224 158 214 92Z', 268, 164) +
        '<g class="cl-car" data-cam="all"><rect class="b" x="124" y="84" width="82" height="148" rx="32"/>' +
          '<path class="g" d="M134 126Q165 110 196 126L189 146Q165 138 141 146Z"/><rect class="r" x="140" y="149" width="50" height="40" rx="10"/>' +
          '<path class="g" d="M141 193Q165 200 189 193L195 209Q165 220 135 209Z"/><path class="f" d="M136 96Q142 89 151 87M194 96Q188 89 179 87"/><path class="t" d="M136 222Q142 228 151 229M194 222Q188 228 179 229"/></g>' +
      '</svg>' +
      '<button type="button" class="cl-all" data-cam="all">' + icon('<rect x="4" y="4" width="7" height="7" rx="1.5"/><rect x="13" y="4" width="7" height="7" rx="1.5"/><rect x="4" y="13" width="7" height="7" rx="1.5"/><rect x="13" y="13" width="7" height="7" rx="1.5"/>') + '<span>כל המצלמות</span></button>' +
      '<div class="cl-tools">' +
        tool('clFlat', 'תמונה ישרה', '<path d="M4 6q8-4 16 0v12q-8 4-16 0z"/><path d="M4 12h16"/>') +
        tool('clMirror', 'כמו במראה', '<path d="M12 4v16M9 8l-5 8h5zM15 8l5 8h-5z"/>') +
        tool('clWide', 'תמונה רחבה', '<path d="M8 8l-4 4 4 4M16 8l4 4-4 4M4 12h16"/>') +
        tool('clSave', 'שמירת קליפ', '<rect x="3" y="6" width="13" height="12" rx="2.5"/><path d="m16 11 5-3v8l-5-3z"/>') +
      '</div>' +
    '</aside>' +
    '<div class="cl-stage" id="clStage">' +
      '<div class="cl-clip"><img id="clImg" alt="" draggable="false" hidden></div>' +
      '<div class="cl-names">' + Object.keys(TILE).map(c => '<span style="left:' + TILE[c][0] * 50 + '%;top:' + TILE[c][1] * 50 + '%">' + CAMS[c] + '</span>').join('') + '</div>' +
      '<p class="cl-wait" id="clWait">מתחבר למצלמות…</p>' +
      '<button type="button" class="cl-back" id="clBack">' + icon('<path d="m9 5 7 7-7 7"/>') + '<span></span></button>' +
      '<div class="cl-zoom" id="clZoom"><button type="button" data-z="1" aria-label="הגדלה">+</button><b class="num"></b><button type="button" data-z="-1" aria-label="הקטנה">−</button></div>' +
      '<div class="cl-bar">' + ROUND.map(c => '<button type="button" data-cam="' + c + '">' + CAMS[c] + '</button>').join('') + '</div>' +
    '</div>';
  document.getElementById('tab-live').append(el);
  const $ = id => document.getElementById(id);
  const stage = $('clStage'), clip = el.querySelector('.cl-clip'), img = $('clImg');

  let saved = {};
  try { saved = JSON.parse(localStorage.getItem('carlive') || '{}') || {}; } catch (e) {}
  const flat = saved.flat || {}, mirror = saved.mirror || {};
  let cam = 'all', wide = false, z = 1, cx = .5, cy = .5;
  let opened = false, alive = false, frames = -1, grewAt = 0, askedAt = 0, openedAt = 0, tickT = 0, snapT = 0, sendT = 0, stillAt = 0;
  const single = () => cam !== 'all';

  /** The part of the picture on screen, as fractions of it. In the wide view the top and bottom are cut to fill. */
  function crop() {
    const a = stage.clientWidth / Math.max(1, stage.clientHeight), base = Math.min(1, (4 / 3) / a);
    const w = 1 / z, h = base / z;
    cx = Math.max(w / 2, Math.min(1 - w / 2, cx));
    cy = Math.max(h / 2, Math.min(1 - h / 2, cy));
    return {x: cx - w / 2, y: cy - h / 2, w, h};
  }
  function paint() {
    $('clName').textContent = single() ? 'מצלמה ' + CAMS[cam] : CAMS.all;
    el.classList.toggle('single', single());
    el.classList.toggle('wide', wide);
    el.querySelectorAll('[data-cam]').forEach(b => b.classList.toggle('on', b.getAttribute('data-cam') === cam));
    ['clFlat', 'clMirror', 'clWide'].forEach(id => { $(id).disabled = !single(); });
    $('clFlat').classList.toggle('on', single() && !!flat[cam]);
    $('clMirror').classList.toggle('on', single() && !!mirror[cam]);
    $('clBack').querySelector('span').textContent = wide ? 'סגירת התמונה הרחבה' : CAMS.all;
    $('clZoom').querySelector('b').textContent = '×' + (Math.round(z * 10) / 10);
    const text = alive ? 'שידור חי' : Date.now() - stillAt < 4000 ? 'תמונות' : 'ממתין';
    $('clState').textContent = text;
    $('clState').className = 'cl-live' + (alive ? ' ok' : '');
    $('clWait').hidden = alive || Date.now() - stillAt < 4000;
    document.documentElement.classList.toggle('livecam', opened && alive);
    img.hidden = alive || !img.getAttribute('src');
    if (!alive) placeStill();
  }
  function placeStill() {
    const c = crop(), n = single() ? 2 : 1, t = single() ? TILE[cam] : [0, 0], m = single() && mirror[cam];
    const W = stage.clientWidth / c.w, H = stage.clientHeight / c.h, x = m ? 1 - c.x - c.w : c.x;
    clip.style.transform = m ? 'scaleX(-1)' : '';
    img.style.width = W * n + 'px'; img.style.height = H * n + 'px';
    img.style.left = -(t[0] + x) * W + 'px'; img.style.top = -(t[1] + c.y) * H + 'px';
  }
  function show() { paint(); send(); }

  // ---------- video ----------
  const headers = {'Content-Type': 'application/json', 'x-shomer-req': '1'};
  async function push() {
    const c = crop();
    try {
      const r = await fetch('/api/recorder/panel', {method: 'POST', headers, body: JSON.stringify(
        {cam, x: c.x, y: c.y, w: c.w, h: c.h, mirror: !!mirror[cam], flat: !!flat[cam]})});
      const j = await r.json();
      return typeof j.frames === 'number' ? j.frames : -1;
    } catch (e) { return -1; }
  }
  function send() { if (opened && window.ShomerPanel && !sendT) sendT = setTimeout(() => { sendT = 0; push(); }, 30); }
  /** Leaves the hole for the video exactly where the stage is. */
  function place() {
    if (!window.ShomerPanel) return;
    askedAt = Date.now();
    const r = stage.getBoundingClientRect(), k = window.devicePixelRatio || 1;
    window.ShomerPanel.show(Math.round(r.left * k), Math.round(r.top * k), Math.round(r.width * k), Math.round(r.height * k));
  }
  /** Where the picture will be, computed while the page is still closed (car.css: 4:3, full height, on the left). */
  function ready(how) {
    if (!window.ShomerPanel || opened) return;
    const k = window.devicePixelRatio || 1, h = document.documentElement.clientHeight;
    window.ShomerPanel[how](0, 0, Math.round(h * 4 / 3 * k), Math.round(h * k));
  }
  setTimeout(() => ready('prepare'), 2500);
  // The finger is on the button: start the picture now, it is there when the page opens.
  addEventListener('load', () => {
    const b = document.querySelector('#dock [data-tab="live"]');
    if (b) b.addEventListener('pointerdown', () => { ready('show'); setTimeout(() => { if (!opened && window.ShomerPanel) { window.ShomerPanel.hide(); } }, 900); });
  });
  async function tick() {
    clearTimeout(tickT);
    if (!opened) return;
    if (window.ShomerPanel && !document.hidden) {
      const f = await push();
      if (!opened) return;
      if (f >= 0 && frames >= 0 && f > frames) grewAt = Date.now();
      frames = f;
      const now = Date.now(), was = alive;
      alive = now - grewAt < 2000;
      if (!alive && now - askedAt > 3000) place();
      if (was !== alive) paint();
      if (was && !alive) still();
    }
    tickT = setTimeout(tick, alive ? 1000 : Date.now() - openedAt < 2500 ? 40 : 250);
  }

  // ---------- stills, only while there is no video ----------
  function still() {
    clearTimeout(snapT);
    if (!opened || alive) return;
    if (document.hidden) { snapT = setTimeout(still, 1000); return; }
    const next = new Image();
    next.onload = () => { if (!opened) return; stillAt = Date.now(); img.src = next.src; paint(); snapT = setTimeout(still, 400); };
    next.onerror = () => { if (!opened) return; $('clWait').textContent = window.shomerCamsOff ? 'המצלמות כבויות בהגדרות של Shomer' : 'המצלמות לא פעילות עכשיו'; paint(); snapT = setTimeout(still, 1500); };
    next.src = '/api/snapshot?t=' + Date.now();
  }

  // ---------- choices ----------
  function pick(c) {
    cam = c; z = 1; cx = cy = .5;
    if (!single() && wide) { wide = false; paint(); place(); }
    show();
  }
  function setWide(on) { wide = on; z = 1; cx = cy = .5; paint(); place(); send(); }
  function zoomTo(next, px, py) {
    if (!single()) return;
    const c = crop(), ax = c.x + px * c.w, ay = c.y + py * c.h; // the point under the finger stays there
    z = Math.max(1, Math.min(MAX, next));
    const w = 1 / z, h = c.h * (c.w ? w / c.w : 1);
    cx = ax + (.5 - px) * w; cy = ay + (.5 - py) * h;
    show();
  }
  function store() { try { localStorage.setItem('carlive', JSON.stringify({flat, mirror})); } catch (e) {} }
  el.addEventListener('click', e => {
    const b = e.target.closest('[data-cam]');
    if (b) pick(b.getAttribute('data-cam'));
  });
  $('clFlat').onclick = () => { flat[cam] = !flat[cam]; store(); show(); };
  $('clMirror').onclick = () => { mirror[cam] = !mirror[cam]; store(); show(); };
  $('clWide').onclick = () => setWide(true);
  $('clSave').onclick = () => $('saveClip').click();
  $('clBack').onclick = () => back();
  $('clZoom').addEventListener('click', e => { const b = e.target.closest('button'); if (b) zoomTo(z * (b.dataset.z === '1' ? 1.5 : 1 / 1.5), .5, .5); });
  /** One step back: the wide view, then the zoom, then all cameras. False when there is nothing to leave. */
  function back() {
    if (wide) setWide(false);
    else if (z > 1) { z = 1; show(); }
    else if (single()) pick('all');
    else return false;
    return true;
  }

  // ---------- fingers: tap a camera to open it, pinch / double tap to zoom, drag to look around, swipe to the next ----------
  const fingers = new Map();
  let start = null, lastTap = 0;
  const at = p => { const r = stage.getBoundingClientRect(); return [(p.x - r.left) / r.width, (p.y - r.top) / r.height]; };
  const spread = () => { const f = Array.from(fingers.values()); return {d: Math.hypot(f[0].x - f[1].x, f[0].y - f[1].y), x: (f[0].x + f[1].x) / 2, y: (f[0].y + f[1].y) / 2}; };
  stage.addEventListener('pointerdown', e => {
    if (e.target.closest('button')) return;
    try { stage.setPointerCapture(e.pointerId); } catch (err) {}
    fingers.set(e.pointerId, {x: e.clientX, y: e.clientY});
    start = fingers.size === 1 ? {x: e.clientX, y: e.clientY, t: Date.now(), z, moved: false} : Object.assign(start || {}, {moved: true, pinch: spread().d, z});
  });
  stage.addEventListener('pointermove', e => {
    const p = fingers.get(e.pointerId);
    if (!p || !start) return;
    const dx = e.clientX - p.x, dy = e.clientY - p.y;
    p.x = e.clientX; p.y = e.clientY;
    if (Math.hypot(p.x - start.x, p.y - start.y) > 12) start.moved = true;
    if (!single()) return;
    if (fingers.size === 2 && start.pinch) { const s = spread(), c = at(s); zoomTo(start.z * s.d / start.pinch, c[0], c[1]); }
    else if (start.moved && (z > 1 || wide)) {
      const c = crop();
      cx -= dx / stage.clientWidth * c.w; cy -= dy / stage.clientHeight * c.h;
      show();
    }
  });
  const lift = e => {
    if (!fingers.delete(e.pointerId) || fingers.size) return;
    const s = start; start = null;
    if (!s || e.type === 'pointercancel') return;
    const p = at({x: e.clientX, y: e.clientY}), dx = e.clientX - s.x;
    if (!s.moved) {
      if (!single()) { pick(Object.keys(TILE).find(c => TILE[c][0] === (p[0] >= .5 ? 1 : 0) && TILE[c][1] === (p[1] >= .5 ? 1 : 0))); return; }
      const now = Date.now();
      if (now - lastTap < 350) { lastTap = 0; zoomTo(z > 1 ? 1 : 2.5, p[0], p[1]); } else lastTap = now;
    } else if (single() && z === 1 && !s.pinch && Math.abs(dx) > 90 && Date.now() - s.t < 600) {
      const i = ROUND.indexOf(cam);
      pick(ROUND[(i + (dx < 0 ? 1 : 3)) % 4]);
    }
  };
  stage.addEventListener('pointerup', lift);
  stage.addEventListener('pointercancel', lift);
  addEventListener('resize', () => { if (opened) { paint(); place(); send(); } });

  window.Live = {
    open() { opened = true; openedAt = Date.now(); alive = false; frames = -1; grewAt = 0; stillAt = 0; img.removeAttribute('src'); paint(); place(); tick(); still(); },
    close() {
      if (!opened) return;
      opened = alive = false;
      clearTimeout(tickT); clearTimeout(snapT);
      fingers.clear(); wide = false; z = 1; cam = 'all';
      document.documentElement.classList.remove('livecam');
      if (window.ShomerPanel) window.ShomerPanel.hide();
    },
    back,
  };
})();
