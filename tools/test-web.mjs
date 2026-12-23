import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";
import vm from "node:vm";

const app = readFileSync(new URL("../app/src/main/assets/web/app.js", import.meta.url), "utf8");
const live = readFileSync(new URL("../app/src/main/assets/web/live.js", import.meta.url), "utf8");

test("live.js exports window.Live", () => {
  assert.match(live, /window\.Live\s*=/);
  assert.doesNotMatch(live, /^const Live\s*=/m);
});

test("app.js keeps vehicle state on window and opens Live from window", () => {
  assert.match(app, /window\.shomerVehicle/);
  assert.doesNotMatch(app, /\blastVehicle\b/);
  assert.match(app, /window\.Live\) window\.Live\.open/);
  assert.match(app, /window\.paintQuickLive\(v\)/);
});

test("paintQuickLive and Live.open run without ReferenceError", () => {
  const els = new Map();
  const el = (id) => {
    if (!els.has(id)) {
      els.set(id, {
        id, hidden: false, textContent: "", value: "100", checked: false, disabled: false,
        classList: { toggle() {} },
        setAttribute() {}, getAttribute() { return null; },
        querySelectorAll() { return []; },
        querySelector() { return null; },
        closest() { return null; },
        addEventListener() {},
        append() {},
        onclick: null, oninput: null,
        pause() {}, load() {}, play() { return Promise.resolve(); },
        removeAttribute() {}, setAttribute() {},
      });
    }
    return els.get(id);
  };
  const document = {
    hidden: false,
    activeElement: null,
    getElementById: el,
    querySelectorAll: () => [],
    addEventListener() {},
  };
  const window = { shomerUI: null, paintQuickLive: null, Live: null, refreshClimate: null, shomerVehicle: null };
  const ctx = {
    window, document, console,
    fetch: async () => ({ ok: true, status: 200, json: async () => ({ acOn: false }) }),
    setTimeout, clearTimeout, setInterval, clearInterval,
    requestAnimationFrame: () => 1, cancelAnimationFrame() {},
    WebSocket: class { close() {} },
    URL, Date, Number, String, Math, Error, btoa, atob,
    location: { protocol: "https:", host: "car" },
  };
  ctx.globalThis = ctx;
  vm.createContext(ctx);
  const first = app.split("// ---------- tabs")[0].replace(/boot\(\);/, "");
  const controls = app.split("// ---------- car controls ----------")[1].split("// ---------- trips")[0];
  vm.runInContext(live + "\n" + first + "\n" + controls, ctx);
  assert.equal(typeof ctx.window.Live.open, "function");
  assert.equal(typeof ctx.window.paintQuickLive, "function");
  ctx.window.shomerVehicle = { on: true, power: "ON", gear: "P", speed: 0 };
  vm.runInContext("window.paintQuickLive(); window.paintQuickLive(window.shomerVehicle);", ctx);
  vm.runInContext("window.Live.open(); window.Live.close();", ctx);
});

test("access poll does not need document.activeElement to keep toggles", () => {
  assert.match(app, /function holdAccess/);
  assert.match(app, /justSavedUntil/);
  assert.match(app, /paintAccessLive/);
  assert.match(app, /accessBox'\)\.addEventListener\('change'/);
});

test("proximity poll does not rebuild a focused select or an unchanged phone list", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /id="aChart"/);
  assert.match(html, /id="aPhones"/);
  assert.match(html, /קבע כאן: קרוב/);
  assert.match(html, /קבע כאן: רחוק/);
  assert.match(html, /חבר עכשיו/);
  assert.match(app, /document\.activeElement === sel/);
  assert.match(app, /shouldRebuildList/);
  assert.match(app, /rssiHistory/);
  assert.match(app, /signalZone/);
  assert.match(app, /\/api\/access\/connect/);
  assert.match(app, /חבר עכשיו/);

  function createNode(tag) {
    const node = {
      tagName: String(tag || "div").toUpperCase(),
      id: "", className: "", type: "button", value: "", hidden: false, checked: false,
      dataset: {}, children: [], wipes: 0, _text: "", style: {},
      width: 320, height: 150, clientWidth: 320, clientHeight: 150,
    };
    node.classList = {
      toggle(name, on) {
        const parts = new Set(node.className.split(/\s+/).filter(Boolean));
        if (on) parts.add(name); else parts.delete(name);
        node.className = [...parts].join(" ");
      },
    };
    Object.defineProperty(node, "textContent", {
      get() { return node._text; },
      set(v) {
        if (v === "") node.wipes += 1;
        node._text = v == null ? "" : String(v);
        if (v === "") node.children = [];
      },
    });
    node.setAttribute = (k, v) => { node[k] = String(v); };
    node.getAttribute = (k) => node[k] ?? null;
    node.addEventListener = () => {};
    node.append = (...kids) => {
      node.children.push(...kids);
      if (node.tagName === "SELECT") node.options = node.children;
    };
    node.contains = (n) => n === node || node.children.some((c) => c === n || (c.contains && c.contains(n)));
    node.querySelectorAll = (sel) => {
      const out = [];
      const walk = (n) => {
        if (matchSel(n, sel)) out.push(n);
        (n.children || []).forEach(walk);
      };
      node.children.forEach(walk);
      return out;
    };
    node.querySelector = (sel) => node.querySelectorAll(sel)[0] || null;
    node.closest = () => null;
    node.getContext = () => ({
      setTransform() {}, save() {}, restore() {}, beginPath() {}, moveTo() {}, lineTo() {}, stroke() {},
      clearRect() {}, setLineDash() {}, fillText() {},
    });
    if (node.tagName === "SELECT") node.options = [];
    return node;
  }
  function matchSel(n, sel) {
    const cls = (n.className || "").split(/\s+/);
    if (sel === ".phone-card") return cls.includes("phone-card");
    if (sel === ".pill") return cls.includes("pill");
    if (sel === ".sub") return cls.includes("sub");
    if (sel === '[data-act="keep"]') return n.dataset && n.dataset.act === "keep";
    if (sel === "button") return n.tagName === "BUTTON";
    return false;
  }
  const document = {
    hidden: false,
    activeElement: null,
    getElementById: (id) => createNode(id === "aAddSel" ? "select" : "div"),
    createElement: (tag) => createNode(tag),
    querySelectorAll: () => [],
    addEventListener() {},
  };
  const window = { devicePixelRatio: 1 };
  const ctx = {
    window, document, console,
    fetch: async () => ({ ok: true, status: 200, json: async () => ({ entries: [] }) }),
    setTimeout, clearTimeout, setInterval: () => 1, clearInterval() {},
    Date, Number, String, Math, Error, Map, Set, JSON, Object, Array,
  };
  ctx.globalThis = ctx;
  vm.createContext(ctx);
  const block = app.split("// ---------- Sentry settings & phone proximity ----------")[1]
    .split("// ---------- Sentry schedule ----------")[0];
  vm.runInContext(block, ctx);
  const api = ctx.window.shomerAccess;
  assert.equal(api.phoneListKey([{ mac: "AA", name: "מאיר", saved: false, rssi: null }]),
    api.phoneListKey([{ mac: "AA", name: "מאיר", saved: false, rssi: -40, connected: true }]));
  assert.equal(api.shouldRebuildList("k", "k", false), false);
  assert.equal(api.shouldRebuildList("k", "k2", true), false);
  assert.equal(api.shouldRebuildList(null, "", false), true);
  assert.equal(api.phoneActions({ saved: false }).join("|"), "הוסף");
  assert.equal(api.phoneActions({ saved: true, connected: false }).join("|"), "פעיל|חבר עכשיו|הסר");
  assert.equal(api.phoneActions({ saved: true, connected: true }).join("|"), "פעיל|חבר עכשיו|הסר");
  assert.match(api.thresholdWarning(-18, -20), /4/);
  assert.match(api.thresholdWarning(-30, -10), /גבוה/);
  assert.equal(api.thresholdWarning(-12, -24), "");
  assert.equal(api.signalZone(false, -5, -12, -24), "מנותק");
  assert.equal(api.signalZone(true, -8, -12, -24), "קרוב");
  assert.equal(api.signalZone(true, -18, -12, -24), "באמצע");
  assert.equal(api.signalZone(true, -40, -12, -24), "רחוק");

  const phone = { mac: "68:3B:09:01:78:57", name: "מאיר", saved: false, enabled: false, connected: false, rssi: null };
  const box = createNode("div");
  box.id = "aPhones";
  api.paintPhoneList(box, [phone]);
  const wipes = box.wipes;
  api.paintPhoneList(box, [{ ...phone, connected: true, rssi: -55 }]);
  assert.equal(box.wipes, wipes);
  assert.match(box.querySelector(".sub").textContent, /-55 dBm/);
  assert.equal(box.querySelector("button").textContent, "הוסף");

  const savedBox = createNode("div");
  savedBox.id = "aSaved";
  api.paintPhoneList(savedBox, [{ ...phone, saved: true, enabled: true, connected: true, rssi: -12 }]);
  const labels = savedBox.querySelectorAll("button").map((b) => b.textContent).join("|");
  assert.equal(labels, "פעיל · כיבוי|חבר עכשיו|הסר");
  // The state of the switch, never a word that looks like a connection status (Meir switched his phone off by it).
  api.paintPhoneList(savedBox, [{ ...phone, saved: true, enabled: false, connected: true, rssi: -12 }]);
  assert.equal(savedBox.querySelector('[data-act="keep"]').textContent, "כבוי · הפעלה");

  const sel = createNode("select");
  document.activeElement = sel;
  api.paintPairedSelect(sel, [phone]);
  assert.equal(sel.wipes, 0);
  document.activeElement = null;
  api.paintPairedSelect(sel, [phone]);
  const wiped = sel.wipes;
  api.paintPairedSelect(sel, [{ ...phone, connected: true }]);
  assert.equal(sel.wipes, wiped);
  assert.equal(sel.value, "");

  const texts = [];
  const canvas = createNode("canvas");
  canvas.getContext = () => ({
    setTransform() {}, save() {}, restore() {}, beginPath() {}, moveTo() {}, lineTo() {}, stroke() {},
    clearRect() {}, setLineDash() {},
    fillText(t) { texts.push(String(t)); },
  });
  const drawn = api.paintRssiChart(canvas, [{ t: 0, raw: -40, med: -36 }, { t: 1000, raw: -20, med: -22 }], -12, -30);
  assert.equal(drawn.drew, true);
  assert.equal(drawn.points, 2);
  assert.ok(texts.some((t) => t.startsWith("קרוב")));
  assert.ok(texts.some((t) => t.startsWith("רחוק")));
});

test("proximity card manages saved phones and does not treat Bluetooth-off as unpaired", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /נעילה ופתיחה לפי קרבת הטלפון והשלט/);
  assert.match(html, /טלפונים שמורים/);
  assert.match(html, /הוסף טלפון מצומד/);
  assert.match(html, /הבלוטות׳ של הרכב כבוי כרגע/);
  assert.match(html, /הדלק בלוטות׳/);
  assert.match(html, /להשאיר בלוטות׳ דולק בחניה/);
  assert.match(html, /יומן פתיחה ונעילה \(טלפון ושלט\)/);
  assert.match(html, /id="aSaved"/);
  assert.match(html, /id="aAddSel"/);
  assert.match(html, /id="aBtOn"/);
  assert.match(html, /id="aKeepBt"/);
  assert.match(html, /id="aLog"/);
  assert.match(app, /savedPhones/);
  assert.match(app, /bluetoothOn/);
  assert.match(app, /keepBluetoothParked/);
  assert.match(app, /addPhone/);
  assert.match(app, /removePhone/);
  assert.match(app, /togglePhone/);
  assert.match(app, /\/api\/access\/bluetooth/);
  assert.doesNotMatch(app, /phones: selectedPhones\(\)/);
  assert.match(app, /אין טלפונים שמורים/);
  assert.match(app, /j\.bluetoothOn === false/);
});

test("dashboard no longer loads MapLibre from a CDN", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.doesNotMatch(html, /maplibre|unpkg/);
  assert.match(app, /paintHero/);
});

test("OTA install stays available without a Park-only prompt", () => {
  assert.match(app, /להוריד ולהתקין את העדכון עכשיו/);
  assert.doesNotMatch(app, /יותקן בחניה ב־P/);
  assert.doesNotMatch(app, /בודק את מצב החניה/);
  assert.match(app, /otaInstall'\)\.disabled = busy \|\| !o\.newer/);
});

test("remote provider click paints immediately and does not wait to show Cloudflare", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /id="rMsg"/);
  assert.match(html, /id="rProv"/);
  assert.match(app, /paintProv\(b\.dataset\.p\)/);
  assert.match(app, /remoteHold/);
  assert.match(app, /sayRemote/);
  assert.doesNotMatch(app, /setTimeout\(loadRemote, 1500\)/);
});

test("Telegram alert tiers default to approach + critical", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /כללי \/ עוברי אורח/);
  assert.match(html, /התקרבות \/ חשוד/);
  assert.match(html, /קריטי \/ פגיעה/);
  assert.match(html, /ברירת מחדל: התקרבות \+ קריטי/);
  assert.match(html, /id="tgNotice"/);
  assert.match(html, /id="tgAlert"/);
  assert.match(html, /id="tgCritical"/);
  assert.match(html, /חשוב וקריטי \(מומלץ\)/);
  assert.match(app, /function paintAlerts/);
  assert.match(app, /\/api\/telegram/);
  assert.match(app, /notifyNotice/);
});

test("recordings, events and photos show a Hebrew storage badge", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  const css = readFileSync(new URL("../app/src/main/assets/web/app.css", import.meta.url), "utf8");
  assert.match(app, /כרטיס SD/);
  assert.match(app, /אחסון פנימי/);
  assert.match(app, /function storeBadge/);
  assert.match(app, /paintStore\(\$\('pStore'\)/);
  assert.match(html, /id="pStore"/);
  assert.match(css, /\.badge\.store\.sd/);
  assert.match(css, /\.badge\.store\.in/);
});

test("BYD voice assistant toggle and direct APK upload are wired", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /המסייע הקולי של BYD/);
  assert.match(html, /כיבוי מפנה ליבת מעבד שלמה ל־CarPlay/);
  assert.match(html, /id="vrOn"/);
  assert.match(html, /id="otaApkFile"/);
  assert.match(html, /id="otaApkUpload"/);
  assert.match(app, /\/api\/system\/vr-assistant/);
  assert.match(app, /\/api\/ota\/upload/);
  assert.match(app, /120\*1024\*1024/);
  assert.match(app, /function paintVr/);
});
