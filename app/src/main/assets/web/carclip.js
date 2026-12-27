/**
 * The recordings player on the car's own screen. The car's old WebView cannot decode our HEVC clips, so the app
 * plays them behind the page (ShomerClip, app/ClipPlayer.kt). This object speaks like a <video> element, so
 * app.js drives it with the same code as on the phone.
 */
(() => {
  const n = window.ShomerClip;
  if (!n) return;
  const on = {};
  const emit = name => (on[name] || []).forEach(f => f());
  let src = '', s = {}, timer = 0;
  const read = () => {
    const was = s;
    try { s = JSON.parse(n.state()); } catch (e) { return; }
    document.documentElement.classList.toggle('clipcam', s.frames > 0);
    if (!!s.playing !== !!was.playing) emit(s.playing ? 'play' : 'pause');
    if (was.playing && !s.playing && s.dur > 0 && s.pos >= s.dur) emit('ended');
    if (s.error && s.error !== was.error) emit('error');
  };
  window.carVideo = {
    native: true,
    addEventListener(name, f) { (on[name] = on[name] || []).push(f); },
    get src() { return src; },
    set src(url) {
      src = url; s = {};
      const r = document.getElementById('pCanvas').getBoundingClientRect(), k = window.devicePixelRatio || 1;
      n.open(url.split('?')[1], Math.round(r.left * k), Math.round(r.top * k), Math.round(r.width * k), Math.round(r.height * k));
      clearInterval(timer); timer = setInterval(read, 200);
    },
    removeAttribute() {
      clearInterval(timer); src = ''; s = {};
      document.documentElement.classList.remove('clipcam');
      n.close(); emit('pause');
    },
    load() {},
    play() { n.play(); return Promise.resolve(); },
    pause() { n.pause(); },
    show(cam, straight) { n.view(cam === 'all' ? -1 : +cam, !!straight); },
    set playbackRate(x) { if (n.speed) n.speed(x); },
    sound(yes) { n.sound(!!yes); },
    get paused() { return !s.playing; },
    get readyState() { return s.frames > 0 ? 4 : 0; },
    get duration() { return (s.dur || 0) / 1000; },
    get currentTime() { return (s.pos || 0) / 1000; },
    set currentTime(t) { s.pos = Math.round(t * 1000); n.seek(Math.round(t * 1000)); },
  };
})();
