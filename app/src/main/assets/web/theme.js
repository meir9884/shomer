/* Light, dark or like the system. Runs in <head>, before anything is drawn.
   The car's WebView (74) does not know prefers-color-scheme, so there the app answers for the system. */
(function () {
  var root = document.documentElement, KEY = 'theme';
  var mq = window.matchMedia ? window.matchMedia('(prefers-color-scheme: light)') : null;
  function choice() {
    try { var v = localStorage.getItem(KEY); return v === 'light' || v === 'dark' ? v : 'auto'; } catch (e) { return 'auto'; }
  }
  function systemLight() {
    try { if (window.ShomerTheme) return !!window.ShomerTheme.systemLight(); } catch (e) {}
    return !!(mq && mq.matches);
  }
  function apply() {
    var c = choice(), light = c === 'light' || (c === 'auto' && systemLight());
    root.classList.toggle('light', light);
    var m = document.querySelector('meta[name="theme-color"]');
    if (m) m.setAttribute('content', light ? '#f2f4f8' : '#000000');
    try { if (window.ShomerTheme) window.ShomerTheme.shown(light); } catch (e) {}
    var seg = document.getElementById('themeSeg');
    if (seg) Array.prototype.forEach.call(seg.querySelectorAll('button'), function (b) {
      b.setAttribute('aria-pressed', String(b.getAttribute('data-theme') === c));
    });
  }
  window.shomerTheme = {
    apply: apply,
    choice: choice,
    set: function (v) { try { localStorage.setItem(KEY, v); } catch (e) {} apply(); }
  };
  if (mq) { if (mq.addEventListener) mq.addEventListener('change', apply); else if (mq.addListener) mq.addListener(apply); }
  document.addEventListener('DOMContentLoaded', function () {
    var seg = document.getElementById('themeSeg');
    if (seg) seg.addEventListener('click', function (e) {
      var b = e.target.closest('button');
      if (b) window.shomerTheme.set(b.getAttribute('data-theme'));
    });
    apply();
  });
  apply();
})();
