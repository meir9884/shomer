/** Live view. Dewarp and zoom happen here, on the phone, never on the car's GPU. */
const Live = (() => {
  const LENS = { f: 350.6593, cx: 636.3759, cy: 497.4888, k1: 1.900855, k2: -1.335138 };
  // Recorded grid (canvas y down): front, rear / left, right — same as the clip player.
  const TILE = { front: [0, 0], rear: [1, 0], left: [0, 1], right: [1, 1] };
  let ws = null, cam = "all", source = null, media = null, mime = "", usingVideo = false, snapT = 0, raf = 0;

  function url() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    return proto + "//" + location.host + "/api/live";
  }

  function open() {
    close();
    try {
      ws = new WebSocket(url());
      ws.binaryType = "arraybuffer";
      ws.onmessage = (ev) => onPacket(ev.data);
      ws.onerror = () => fallback();
      ws.onclose = () => { ws = null; if (!document.getElementById("tab-live").hidden) fallback(); };
    } catch (e) { fallback(); }
    paintLoop();
  }

  function close() {
    clearTimeout(snapT);
    cancelAnimationFrame(raf);
    if (ws) { ws.onclose = null; ws.close(); ws = null; }
    media = null; usingVideo = false; source = null;
    const v = document.getElementById("liveVideo");
    if (v) { v.pause(); v.removeAttribute("src"); }
  }

  function fallback() {
    if (usingVideo) return;
    snap();
  }

  function snap() {
    if (document.getElementById("tab-live").hidden || document.hidden) return;
    const img = new Image();
    img.onload = () => {
      source = img;
      document.getElementById("liveAt").textContent = new Date().toLocaleTimeString("he-IL") + " · תמונה";
      paint();
      snapT = setTimeout(snap, 2000);
    };
    img.onerror = () => {
      document.getElementById("liveAt").textContent = "המצלמות לא פעילות עכשיו";
      snapT = setTimeout(snap, 5000);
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
    clearTimeout(snapT);
    appendMp4(payload, flags, codec);
  }

  function appendMp4(bytes, flags, codec) {
    const next = codec === 2 ? 'video/mp4; codecs="hvc1.1.6.L120.90"' : 'video/mp4; codecs="avc1.640028"';
    const video = document.getElementById("liveVideo");
    if (!window.MediaSource || !MediaSource.isTypeSupported(next)) {
      document.getElementById("liveAt").textContent = "הדפדפן לא מנגן HEVC חי — עוברים לתמונות";
      fallback();
      return;
    }
    if (!media || mime !== next) {
      mime = next;
      media = new MediaSource();
      video.src = URL.createObjectURL(media);
      usingVideo = true;
      media.addEventListener("sourceopen", () => {
        const sb = media.addSourceBuffer(next);
        sb.mode = "segments";
        media._sb = sb;
        media._q = [bytes];
        pump();
      }, { once: true });
      return;
    }
    (media._q = media._q || []).push(bytes);
    pump();
  }

  function pump() {
    const sb = media && media._sb;
    if (!sb || sb.updating || !media._q || !media._q.length) return;
    try { sb.appendBuffer(media._q.shift()); } catch { fallback(); }
    sb.onupdateend = pump;
    const video = document.getElementById("liveVideo");
    if (video.paused) video.play().catch(() => {});
    document.getElementById("liveAt").textContent = "חי";
  }

  function paintLoop() {
    raf = requestAnimationFrame(paintLoop);
    if (usingVideo) {
      const v = document.getElementById("liveVideo");
      if (v.readyState >= 2) { source = v; paint(); }
    }
  }

  function paint() {
    if (!source) return;
    const canvas = document.getElementById("liveView");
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
    paint();
  };
  document.getElementById("liveDewarp").oninput = paint;
  document.getElementById("liveZoom").oninput = paint;

  return { open, close };
})();
