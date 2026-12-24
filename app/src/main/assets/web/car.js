/** The car's own screen: one landscape page for the people inside the car. Runs before app.js, so its
 *  buttons are bound like all others. It moves the existing pieces, so there is one source for each control.
 *  Proximity, calibration, remote access, Telegram and phones are set from the phone (data-nocar). */
(() => {
  const inCar = / ShomerCar/.test(navigator.userAgent) || /[?&]car\b/.test(location.search);
  if (!inCar) return;
  window.inCar = true;
  document.documentElement.classList.add('car');
  const $ = id => document.getElementById(id);
  const make = (cls, html) => { const e = document.createElement('div'); e.className = cls; e.innerHTML = html || ''; return e; };
  const icon = d => '<svg viewBox="0 0 24 24" aria-hidden="true">' + d + '</svg>';
  const act = (a, text, d, cls) => '<button type="button" class="ct' + (cls || '') + '" data-a="' + a + '">' + icon(d) + '<span>' + text + '</span></button>';

  const home = make('root car-home ctl');
  home.id = 'carHome';
  const col = [make('cc cc-car'), make('cc cc-air'), make('cc cc-act')];
  col.forEach(c => home.append(c));
  $('tab-home').insertBefore($('safe'), $('tab-home').firstChild);
  $('tab-home').querySelector('.root').before(home);

  // 1. the car: battery, range, doors
  col[0].append($('hero'));

  // 2. air: everything about heat and cold in one place
  const top = make('air-top');
  const wheel = $('wheelHeat').closest('label');
  top.append($('quickAc'), wheel);
  const seats = make('seats');
  document.querySelectorAll('#v-climate [data-seat]').forEach(s => seats.append(s.closest('.row')));
  const fan = $('fanLevels').closest('.row');
  col[1].append(top, document.querySelector('#v-climate .temp'), fan, $('prep'), seats);
  [['1', 'קירור', '19°'], ['2', 'נוחות', '22°'], ['3', 'חימום', '25°']].forEach(([m, t, deg]) => {
    const b = $('prep').querySelector('[data-mode="' + m + '"]');
    b.firstChild.textContent = t; b.querySelector('small').textContent = deg;
  });
  fan.firstElementChild.textContent = 'מאוורר';
  [['seat_heat_driver', 'חימום נהג'], ['seat_vent_driver', 'אוורור נהג'], ['seat_heat_passenger', 'חימום נוסע'], ['seat_vent_passenger', 'אוורור נוסע']]
    .forEach(([k, t]) => { seats.querySelector('[data-seat="' + k + '"]').previousElementSibling.textContent = t; });

  // 3. actions
  const grid = make('car-acts',
    act('windows_open', 'פתיחת חלונות', '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M12 8v7M9 12.5l3 3 3-3"/>', ' win') +
    act('windows_vent', 'אוורור חלונות', '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M7.5 10c1.5-1.5 3 1.5 4.5 0s3 1.5 4.5 0M7.5 14c1.5-1.5 3 1.5 4.5 0s3 1.5 4.5 0"/>', ' win') +
    act('windows_close', 'סגירת חלונות', '<rect x="4" y="4" width="16" height="16" rx="3"/><path d="M12 16V9M9 11.5 12 8.5l3 3"/>', ' win') +
    act('mirrors_fold', 'קיפול מראות', '<path d="M5 8h9a4 4 0 0 1 4 4v3H9a4 4 0 0 1-4-4z"/><path d="M20 19l-4-2"/>') +
    act('mirrors_unfold', 'פתיחת מראות', '<path d="M3 8h10a4 4 0 0 1 4 4v3H7a4 4 0 0 1-4-4z"/><path d="M17 13h4"/>') +
    act('tailgate_open', 'פתיחת תא מטען', '', ' trunk-btn') +
    '<button type="button" class="ct" id="carClip">' + icon('<rect x="3" y="6" width="13" height="12" rx="2.500"/><path d="m16 11 5-3v8l-5-3z"/>') + '<span>שמירת קליפ</span></button>');
  const sentry = make('', '<button type="button" class="car-row" data-open="v-sentry" data-needs="sentry">' + icon('<path d="M12 3 5 6v5c0 4.500 3 8.300 7 10 4-1.700 7-5.500 7-10V6z"/>') +
    '<span><b>שמירה בחניה</b><small data-mirror="sentryState">—</small></span></button>').firstChild;
  col[2].append($('quickRow'), $('quickResult'), grid, make('car-note', 'מראות ותא מטען פועלים רק ב-P'), sentry);
  // While the windows move, the button that moved them stops them (app.js reads data-a on the same click, so wait for it).
  let undo = null, undoT = 0;
  grid.querySelectorAll('.win').forEach(b => b.addEventListener('click', () => setTimeout(() => {
    const stop = b.dataset.a === 'windows_stop';
    if (undo) undo();
    if (stop || b.dataset.a === 'windows_vent') return; // vent stops by itself
    const a = b.dataset.a, t = b.querySelector('span'), text = t.textContent;
    b.dataset.a = 'windows_stop'; t.textContent = 'עצירה'; b.classList.add('go');
    undo = () => { clearTimeout(undoT); undo = null; b.dataset.a = a; t.textContent = text; b.classList.remove('go'); };
    undoT = setTimeout(() => undo && undo(), 7000);
  }, 0)));
  $('carClip').addEventListener('click', () => $('saveClip').click());

  // the car folds and opens its own mirrors: a one-time choice, next to the camera views
  const mir = $('mirAuto').closest('label');
  const box = make('group ctl'); box.append(mir); $('v-views').append(box);
  $('v-views').querySelector('h2').textContent = 'מצלמות ומראות';
  document.querySelector('[data-open="v-views"] b').textContent = 'מצלמות ומראות';
  // consumption while parked sits with the trips
  const week = $('tab-trips').querySelector('.me');
  week.append(make('', '<button type="button" class="btn" data-open="v-energy">צריכה בחניה</button>').firstChild);

  // side rail instead of the header and tabs
  const rail = $('dock');
  const order = ['home', 'live', 'lib', 'trips', 'settings'];
  order.forEach(t => rail.append(rail.querySelector('[data-tab="' + t + '"]')));
  rail.querySelector('[data-tab="live"]').lastChild.textContent = 'מצלמות';
  rail.append($('linkPill'));

  // the player: a back arrow like everywhere else, a drawn play button, and sound on request
  $('pClose').innerHTML = icon('<path d="m9 5 7 7-7 7"/>');
  $('pClose').setAttribute('aria-label', 'חזרה להקלטות');
  const clip = window.carVideo;
  if (clip) {
    const face = () => { $('pPlay').innerHTML = icon(clip.paused ? '<path d="M8 5.5v13l11-6.5z"/>' : '<rect x="6.5" y="5.5" width="4" height="13" rx="1"/><rect x="13.5" y="5.5" width="4" height="13" rx="1"/>'); };
    window.addEventListener('load', () => { clip.addEventListener('play', face); clip.addEventListener('pause', face); face(); });
    const line = make('', '<label class="row"><span>קול</span><input type="checkbox" class="sw" id="pSound"></label>').firstChild;
    $('pStraight').closest('label').after(line);
    $('pStraight').previousElementSibling.textContent = 'תמונה ישרה';
    $('pSound').addEventListener('change', e => clip.sound(e.target.checked));
    // touching a camera in the picture opens it, touching again returns to all four
    $('pCanvas').addEventListener('click', e => {
      const r = e.target.getBoundingClientRect(), all = $('pCam').querySelector('[data-c="all"]');
      const i = (e.clientX - r.left > r.width / 2 ? 1 : 0) + (e.clientY - r.top > r.height / 2 ? 2 : 0);
      (all.getAttribute('aria-pressed') === 'true' ? $('pCam').querySelector('[data-c="' + i + '"]') : all).click();
    });
  }
  rail.addEventListener('click', e => { if (e.target.closest('[data-tab]') && !$('player').hidden) $('pClose').click(); }, true);

  // start, stop and maintenance live on the app's own screen
  if (/ ShomerCar/.test(navigator.userAgent)) $('bootBox').append(make('', '<a class="btn" href="shomer://autostart">פתיחת הרשימה של BYD</a>').firstChild);
  if (/ ShomerCar/.test(navigator.userAgent)) $('stop').before(make('', '<a class="btn car-sys" href="shomer://system">מסך תחזוקה</a>').firstChild);

  /** The car's back button: one step back inside the page. False lets the screen close. */
  window.carBack = () => {
    if (!$('player').hidden) { $('pClose').click(); return true; }
    if (!$('tab-live').hidden && window.Live.back()) return true;
    if ($('tab-home').hidden) { rail.querySelector('[data-tab="home"]').click(); return true; }
    if (history.state && history.state.view) { history.back(); return true; }
    return false;
  };

  /** Moving parts work only in P: show it before the press, not only as an error after it. */
  let wasPark = false;
  window.carPaint = s => {
    const park = !!s.vehicle && s.vehicle.gear === 'P';
    if (wasPark && !park && clip && !clip.paused) clip.pause(); // no film for the driver, and the decoder is free
    wasPark = park;
    grid.classList.toggle('off', !park);
    home.querySelector('.car-note').hidden = park;
    const b = s.body || {};
    $('heroState').hidden = !(b.fl || b.fr || b.rl || b.rr || b.trunk);
  };
})();
