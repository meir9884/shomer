/** Live view. Dewarp and zoom happen here, on the phone, never on the car's GPU. */
window.Live = (() => {
  const LENS = { f: 350.6593, cx: 636.3759, cy: 497.4888, k1: 1.900855, k2: -1.335138 };
  // Recorded grid (canvas y down): front, rear / left, right — same as the clip player.
  const TILE = { front: [0, 0], rear: [1, 0], left: [0, 1], right: [1, 1] };
  const CODECS = [
    'video/mp4; codecs="hvc1.1.6.L120.90"',
    'video/mp4; codecs="hvc1.1.6.L93.B0"',
    'video/mp4; codecs="hvc1"',
  ];
  let ws = null, cam = "all", source = null, media = null, mime = "", usingVideo = false, usingSnap = false;
  let snapT = 0, raf = 0, watchT = 0, gotFrame = false, opened = false;

  function url() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    return proto + "//" + location.host + "/api/live";
  }

  function status(t) {
    const el = document.getElementById("liveAt");
    if (el) el.textContent = t;
    const q = document.getElementById("liveQuality");
    if (q) q.textContent = usingSnap ? "תמונות" : gotFrame ? "וידאו חי" : "מתחבר";
  }

  function mediaCtor() {
    return window.ManagedMediaSource || window.MediaSource || null;
  }

  function pickMime(codec) {
    const MS = mediaCtor();
    if (!MS) return "";
    const list = codec === 2 ? CODECS : ['video/mp4; codecs="avc1.640028"', 'video/mp4; codecs="avc1"'];
    for (const m of list) {
      try { if (MS.isTypeSupported(m)) return m; } catch (e) {}
    }
    return "";
  }

  function videoEl() {
    return document.getElementById("liveVideo");
  }

  function prepareVideo(video) {
    video.playsInline = true;
    video.setAttribute("playsinline", "");
    video.setAttribute("webkit-playsinline", "");
    video.muted = true;
    video.autoplay = true;
    video.disableRemotePlayback = true;
    video.controls = false;
    video.hidden = false;
    video.removeAttribute("hidden");
  }

  function simpleView() {
    const zoom = Number(document.getElementById("liveZoom").value) / 100;
    const dewarp = Number(document.getElementById("liveDewarp").value);
    return cam === "all" && zoom <= 1.001 && dewarp < 2;
  }

  function layout() {
    const video = videoEl();
    const canvas = document.getElementById("liveView");
    const img = document.getElementById("liveImg");
    const direct = usingVideo && gotFrame && simpleView() && !usingSnap;
    const snapDirect = usingSnap && simpleView();
    if (video) {
      video.hidden = usingSnap; // an empty player must not sit next to the pictures
      video.classList.toggle("live-direct", direct);
      video.classList.toggle("live-decode", usingVideo && !direct);
    }
    if (canvas) canvas.hidden = direct || snapDirect;
    if (img) img.hidden = !snapDirect;
  }

  function open() {
    close();
    opened = true;
    gotFrame = false;
    usingSnap = false;
    status("מתחבר לשידור…");
    const video = videoEl();
    if (video) {
      prepareVideo(video);
      video.onerror = () => fail("שגיאה בנגן הווידאו");
    }
    try {
      ws = new WebSocket(url());
      ws.binaryType = "arraybuffer";
      ws.onmessage = (ev) => onPacket(ev.data);
      ws.onerror = () => fail("החיבור לשידור נכשל");
      ws.onclose = () => { ws = null; if (opened && !document.getElementById("tab-live").hidden) fail("השידור נותק"); };
    } catch (e) { fail("לא ניתן לפתוח שידור"); }
    watchT = setTimeout(() => { if (opened && !gotFrame) fail("אין תמונה מהשידור"); }, 2500);
    paintLoop();
  }

  function close() {
    opened = false;
    clearTimeout(snapT);
    clearTimeout(watchT);
    cancelAnimationFrame(raf);
    if (ws) { ws.onclose = null; ws.onerror = null; ws.close(); ws = null; }
    media = null; usingVideo = false; usingSnap = false; source = null; gotFrame = false;
    const v = videoEl();
    if (v) { v.onerror = null; v.pause(); v.removeAttribute("src"); v.load(); }
    const img = document.getElementById("liveImg");
    if (img) { img.hidden = true; img.removeAttribute("src"); }
  }

  function fail(why) {
    if (!opened) return;
    if (usingSnap) { status(why); return; }
    status(why + " · עוברים לתמונות");
    fallback();
  }

  function fallback() {
    if (!opened) return;
    usingVideo = false;
    usingSnap = true;
    gotFrame = false;
    clearTimeout(watchT);
    if (ws) { ws.onclose = null; ws.close(); ws = null; }
    const v = videoEl();
    if (v) { v.pause(); v.removeAttribute("src"); }
    snap();
  }

  function snap() {
    if (!opened || document.getElementById("tab-live").hidden || document.hidden) return;
    const imgEl = document.getElementById("liveImg");
    const img = new Image();
    img.onload = () => {
      source = img;
      gotFrame = true;
      usingSnap = true;
      if (imgEl && simpleView()) {
        imgEl.src = img.src;
        imgEl.hidden = false;
      }
      status("שידור חי · תמונות (רענון אוטומטי)");
      layout();
      paint();
      snapT = setTimeout(snap, 1200);
    };
    img.onerror = () => {
      status("המצלמות לא פעילות עכשיו");
      snapT = setTimeout(snap, 1500);
    };
    img.src = "/api/snapshot?t=" + Date.now();
  }

  function onPacket(buf) {
    const view = new DataView(buf);
    if (buf.byteLength < 16 || view.getUint8(0) !== 83 || view.getUint8(1) !== 77) return;
    const type = view.getUint8(3);
    const flags = view.getUint16(4, true);
    const codec = view.getUint8(7);
    const len = view.getUint32(12, true);
    const payload = new Uint8Array(buf, 16, Math.min(len, buf.byteLength - 16));
    if (type !== 2) return;
    appendMp4(payload, flags, codec);
  }

  function appendMp4(bytes, flags, codec) {
    const next = pickMime(codec);
    const video = videoEl();
    const MS = mediaCtor();
    if (!MS || !next || !video) {
      fail("הדפדפן לא מנגן HEVC חי");
      return;
    }
    if (!media || mime !== next) {
      mime = next;
      media = new MS();
      prepareVideo(video);
      video.src = URL.createObjectURL(media);
      usingVideo = true;
      usingSnap = false;
      media.addEventListener("sourceopen", () => {
        try {
          const sb = media.addSourceBuffer(next);
          sb.mode = "segments";
          sb.addEventListener("error", () => fail("שגיאה במאגר הווידאו"));
          media._sb = sb;
          media._q = [bytes];
          pump();
        } catch (e) { fail("הדפדפן סירב לנגן את השידור"); }
      }, { once: true });
      media.addEventListener("sourceclose", () => { if (opened && !gotFrame) fail("השידור נסגר"); });
      video.play().catch(() => {});
      return;
    }
    (media._q = media._q || []).push(bytes);
    pump();
  }

  function pump() {
    const sb = media && media._sb;
    if (!sb || sb.updating || !media._q || !media._q.length) return;
    try { sb.appendBuffer(media._q.shift()); } catch { fail("הוספת פריים נכשלה"); }
    sb.onupdateend = pump;
    const video = videoEl();
    if (video && video.paused) video.play().catch(() => {});
  }

  function markVideoFrame() {
    const v = videoEl();
    if (!v || v.readyState < 2 || !(v.videoWidth > 0)) return false;
    source = v;
    if (!gotFrame) {
      gotFrame = true;
      clearTimeout(watchT);
      status("שידור חי · וידאו");
    }
    layout();
    return true;
  }

  function paintLoop() {
    raf = requestAnimationFrame(paintLoop);
    if (usingVideo && markVideoFrame()) paint();
  }

  function paint() {
    if (!source) return;
    layout();
    if (usingVideo && simpleView() && gotFrame && !usingSnap) return;
    if (usingSnap && simpleView()) return;
    const canvas = document.getElementById("liveView");
    if (!canvas || canvas.hidden) return;
    const w = canvas.clientWidth || 640;
    const h = canvas.clientHeight || 480;
    if (canvas.width !== w) { canvas.width = w; canvas.height = h; }
    const ctx = canvas.getContext("2d");
    const strength = Number(document.getElementById("liveDewarp").value) / 100;
    const zoom = Number(document.getElementById("liveZoom").value) / 100;
    const sw0 = source.videoWidth || source.width;
    const sh0 = source.videoHeight || source.height;
    const tile = TILE[cam];
    if (!tile || cam === "all") {
      drawRegion(ctx, source, 0, 0, sw0, sh0, w, h, 0, zoom);
      return;
    }
    const tw = sw0 / 2, th = sh0 / 2;
    drawRegion(ctx, source, tile[0] * tw, tile[1] * th, tw, th, w, h, strength, zoom);
  }

  function drawRegion(ctx, bmp, sx, sy, sw, sh, dw, dh, strength, zoom) {
    if (strength < 0.02) {
      const zw = sw / zoom, zh = sh / zoom;
      ctx.drawImage(bmp, sx + (sw - zw) / 2, sy + (sh - zh) / 2, zw, zh, 0, 0, dw, dh);
      return;
    }
    const off = document.createElement("canvas");
    off.width = Math.min(480, dw);
    off.height = Math.min(360, dh);
    const o = off.getContext("2d");
    o.drawImage(bmp, sx, sy, sw, sh, 0, 0, off.width, off.height);
    const raw = o.getImageData(0, 0, off.width, off.height);
    const out = o.createImageData(off.width, off.height);
    const f = LENS.f / 1280 * off.width;
    for (let y = 0; y < off.height; y++) {
      for (let x = 0; x < off.width; x++) {
        const xn = (x - off.width / 2) / (f * zoom);
        const yn = (y - off.height / 2) / (f * zoom);
        const r = Math.hypot(xn, yn);
        let th = r;
        for (let i = 0; i < 5; i++) {
          const th2 = th * th;
          const rd = th * (1 + LENS.k1 * th2 + LENS.k2 * th2 * th2);
          const d = 1 + 3 * LENS.k1 * th2 + 5 * LENS.k2 * th2 * th2;
          th -= (rd - r) / (d || 1);
        }
        const scale = r < 1e-6 ? 1 : (th * (1 + LENS.k1 * th * th + LENS.k2 * th ** 4)) / r;
        const mx = (1 - strength) + strength * scale;
        const u = off.width / 2 + xn * f * mx;
        const v = off.height / 2 + yn * f * mx;
        const ix = Math.max(0, Math.min(off.width - 1, u | 0));
        const iy = Math.max(0, Math.min(off.height - 1, v | 0));
        const si = (iy * off.width + ix) * 4;
        const di = (y * off.width + x) * 4;
        out.data[di] = raw.data[si];
        out.data[di + 1] = raw.data[si + 1];
        out.data[di + 2] = raw.data[si + 2];
        out.data[di + 3] = 255;
      }
    }
    o.putImageData(out, 0, 0);
    ctx.drawImage(off, 0, 0, dw, dh);
  }

  document.getElementById("liveCams").onclick = (e) => {
    const btn = e.target.closest("button");
    if (!btn) return;
    cam = btn.dataset.c;
    document.querySelectorAll("#liveCams button").forEach((b) => b.setAttribute("aria-pressed", String(b === btn)));
    layout();
    paint();
  };
  document.getElementById("liveDewarp").oninput = () => { layout(); paint(); };
  document.getElementById("liveZoom").oninput = () => { layout(); paint(); };
  const recon = document.getElementById("liveReconnect");
  if (recon) recon.onclick = () => { if (opened) open(); };
  const full = document.getElementById("liveFull");
  if (full) full.onclick = () => {
    const stage = document.querySelector(".live-stage");
    if (!stage) return;
    if (document.fullscreenElement) document.exitFullscreen && document.exitFullscreen();
    else stage.requestFullscreen && stage.requestFullscreen();
  };
  const snapBtn = document.getElementById("liveSnap");
  if (snapBtn) snapBtn.onclick = async () => {
    try {
      const r = await fetch("/api/snapshot");
      if (!r.ok) return;
      const blob = await r.blob();
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = "Shomer_live.jpg";
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 2000);
    } catch (e) {}
  };

  return { open, close };
})();
