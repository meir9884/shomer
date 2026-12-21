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

test("proximity card manages saved phones and does not treat Bluetooth-off as unpaired", () => {
  const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
  assert.match(html, /נעילה ופתיחה לפי קרבת הטלפון והשלט/);
  assert.match(html, /טלפונים שמורים/);
  assert.match(html, /הוסף טלפון מצומד/);
  assert.match(html, /הבלוטות׳ של הרכב כבוי כרגע/);
  assert.match(html, /הדלק בלוטות׳/);
  assert.match(html, /שמור בלוטות׳ דולק בחניה/);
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
