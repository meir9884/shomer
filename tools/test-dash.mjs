import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";

const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
const css = readFileSync(new URL("../app/src/main/assets/web/app.css", import.meta.url), "utf8");
const app = readFileSync(new URL("../app/src/main/assets/web/app.js", import.meta.url), "utf8");
const live = readFileSync(new URL("../app/src/main/assets/web/live.js", import.meta.url), "utf8");
const car = readFileSync(new URL("../app/src/main/assets/web/car.js", import.meta.url), "utf8");
const carLive = readFileSync(new URL("../app/src/main/assets/web/carlive.js", import.meta.url), "utf8");
const carCss = readFileSync(new URL("../app/src/main/assets/web/car.css", import.meta.url), "utf8");
const sw = readFileSync(new URL("../app/src/main/assets/web/sw.js", import.meta.url), "utf8");

test("dashboard is local-only: no CDN map or unpkg", () => {
  assert.doesNotMatch(html, /unpkg|maplibre|openfreemap/);
  assert.doesNotMatch(app, /maplibre|openfreemap/);
  assert.match(html, /viewport-fit=cover/);
  assert.match(html, /id="hero"/);
  assert.match(html, /id="carSvg"/);
  assert.match(html, /id="dock"/);
  assert.match(html, /id="otaBanner"/);
  assert.match(html, /id="locWaze"/);
  assert.match(html, /id="tSlider"/);
});

test("hero, telemetry and optimistic controls are wired", () => {
  assert.match(app, /function paintHero/);
  assert.match(app, /function paintTelemetry/);
  assert.match(app, /function expect\(values, id\)/);
  assert.match(app, /\/api\/ota\/install/);
  assert.match(css, /safe-area-inset-bottom/);
  assert.match(css, /--bg:#0[0-9a-f]{5}/);
});

test("live view keeps iPhone fallback and adds reconnect tools", () => {
  assert.match(live, /ManagedMediaSource/);
  assert.match(live, /liveReconnect/);
  assert.match(live, /liveSnap/);
  assert.match(live, /video\.hidden = usingSnap/);
  assert.match(live, /\/api\/snapshot/);
  const ver = readFileSync(new URL("../app/build.gradle.kts", import.meta.url), "utf8").match(/versionName = "([^"]+)"/)[1];
  assert.ok(sw.includes(`shomer-${ver}`), "service-worker cache name follows versionName");
  assert.match(html, /id="vrOn"/);
  assert.match(html, /id="otaApkUpload"/);
  assert.match(app, /XMLHttpRequest/);
});

test("scripts avoid syntax the car's WebView cannot parse", () => {
  for (const [name, src] of [["app.js", app], ["live.js", live], ["sw.js", sw], ["car.js", car], ["carlive.js", carLive], ["carclip.js", readFileSync(new URL("../app/src/main/assets/web/carclip.js", import.meta.url), "utf8")]]) {
    const code = src.replace(/^\s*(\/\/|\/?\*).*$/gm, "");
    assert.doesNotMatch(code, /\?\.[A-Za-z_([]|\?\?|\|\|=|&&=/, name);
  }
});

test("home starts with lock, unlock and climate; power-off also locks", () => {
  const hero = html.slice(html.indexOf('id="hero"'));
  const at = (s) => { const i = hero.indexOf(s); assert.ok(i > 0, s); return i; };
  assert.ok(at('data-a="lock"') < at('data-a="unlock"'));
  assert.ok(at('data-a="unlock"') < at('id="quickAc"'));
  assert.ok(at('id="quickAc"') < at('id="heroSoc"'));
  assert.equal(html.match(/data-a="power_off" data-confirm="לכבות ולנעול/g).length, 2);
});

test("activity list reloads on a new entry and the climate slider sends on release", () => {
  assert.match(app, /window\.activityChanged\(s\.activityRev\)/);
  assert.match(app, /rev === actRev/);
  assert.match(app, /\$\('tSlider'\)\.onchange/);
  assert.match(html, /id="tSlider"[^>]*min="17" max="33"/);
});

test("the car screen has its own layout and leaves out what is set from the phone", () => {
  assert.ok(html.indexOf('src="/car.js"') < html.indexOf('src="/app.js"'), "car.js moves the controls before app.js binds them");
  assert.match(sw, /"\/car\.css", "\/car\.js", "\/carlive\.js"/);
  assert.match(html, /id="proxWarn" data-nocar/);
  for (const v of ["v-auto", "v-remote", "v-parked", "v-tg", "v-devices", "v-activity"])
    assert.match(html, new RegExp(`data-nocar data-open="${v}"`), v);
  assert.doesNotMatch(car, /v-access|power_off/);
  for (const a of ["windows_open", "windows_close", "windows_vent", "mirrors_fold", "mirrors_unfold", "tailgate_open"]) assert.ok(car.includes(`'${a}'`), a);
  // Chrome 74 does not know these
  assert.doesNotMatch(carCss, /\binset:|aspect-ratio|clamp\(|\bmin\(|(?:margin|padding)-inline:/);
  // every rule is scoped, so the phone never changes
  for (const line of carCss.split("\n")) if (/^[.#a-z]/.test(line)) assert.ok(/^\.car[ .]/.test(line), line);
});

test("camera page in the car: always a way back, and the picture is released on leaving", () => {
  assert.ok(html.indexOf('src="/live.js"') < html.indexOf('src="/carlive.js"') && html.indexOf('src="/carlive.js"') < html.indexOf('src="/app.js"'));
  assert.match(carLive, /id="clBack"/);
  assert.match(carLive, /ShomerPanel\.hide\(\)/);
  assert.match(car, /window\.carBack/);
});

test("the trunk button follows the real state", () => {
  assert.match(html, /class="btn trunk-btn"/);
  assert.match(app, /open \? 'tailgate_close' : 'tailgate_open'/);
});

test("who opened or locked the car is told apart: app, Telegram, Bluetooth", () => {
  const from = app.indexOf("const DOOR_BY"), to = app.indexOf("window.shomerDoor");
  const { doorTitle, doorText } = new Function(app.slice(from, to) + "; return {doorTitle, doorText};")();
  const titles = ["dashboard", "telegram", "phone", "app", "fob"].map(s => doorTitle("manual_unlock", s));
  assert.equal(new Set(titles).size, 5);
  assert.match(doorTitle("auto_unlock", "phone"), /אוטומטית.*בלוטות/);
  assert.match(doorTitle("manual_unlock", "telegram"), /טלגרם/);
  assert.equal(doorTitle("control", "phone"), "");
  const e = {event: "auto_lock", source: "phone", t: Date.now()};
  assert.match(doorText(e, true), /^ננעל אוטומטית/);
  assert.equal(doorText(e, false), ""); // opened since, by something else
  assert.equal(doorText(null, true), "");
});

test("light look: theme is chosen before the page draws and covers cameras and player too", () => {
  const css = readFileSync(new URL("../app/src/main/assets/web/app.css", import.meta.url), "utf8");
  assert.ok(html.indexOf('src="/theme.js"') < html.indexOf("<body>"));
  assert.match(sw, /"\/theme\.js"/);
  assert.match(css, /:root\{--pic/);
  assert.match(css, /\.light\{--pic/);
  for (const m of css.matchAll(/var\((--[a-z0-9-]+)\)/g)) assert.ok(css.includes(m[1] + ":"), "undefined " + m[1]);
});

test("player: next and previous follow the time order of the chosen list", () => {
  const src = readFileSync(new URL("../app/src/main/assets/web/app.js", import.meta.url), "utf8");
  const code = src.slice(src.indexOf("function listOf("), src.indexOf("function drawLib("));
  const clip = (id, t, x) => Object.assign({id, t, storage: "sd"}, x);
  const lib = {events: [clip("events/b_p.mp4", 2, {parked: true})], saved: [], photos: [clip("events/x.jpg", 2.5)],
    days: [{day: "2", clips: [clip("rec/2/c.mp4", 3)]}, {day: "1", clips: [clip("rec/1/a.mp4", 1)]}]};
  const run = kind => new Function("lib", "kind", code + ";return {listOf, beside}")(lib, kind);
  const id = c => c && c.id, all = run("all"), drive = run("drive"), days = run("days");
  assert.equal(id(all.beside(lib.days[1].clips[0], 1)), "events/b_p.mp4");
  assert.equal(id(all.beside(lib.events[0], 1)), "rec/2/c.mp4"); // the photo is skipped
  assert.equal(id(drive.beside(lib.days[1].clips[0], 1)), "rec/2/c.mp4");
  assert.equal(id(days.beside(lib.days[0].clips[0], -1)), "rec/1/a.mp4");
  assert.equal(all.beside(lib.days[0].clips[0], 1), null);
  assert.equal(all.listOf(lib, "all").length, 4);
  const keptLib = Object.assign({}, lib, {saved: [clip("saved/2_d.mp4", 4), clip("saved/2_d_p.mp4", 5, {parked: true})]});
  assert.deepEqual(drive.listOf(keptLib, "drive").map(id), ["saved/2_d.mp4", "rec/2/c.mp4", "rec/1/a.mp4"]); // a kept drive stays in the drives
  const kept = clip("saved/1_a.mp4", 1); // left the drives list, still knows what comes next
  assert.equal(id(drive.beside(kept, 1)), "rec/2/c.mp4");
  assert.equal(drive.beside(kept, -1), null);
});

test("player: driving data is shown in words, and unknown values are left out", () => {
  const src = readFileSync(new URL("../app/src/main/assets/web/app.js", import.meta.url), "utf8");
  const facts = new Function(src.slice(src.indexOf("function facts("), src.indexOf("function paintData(")) + ";return facts")();
  const words = d => facts(d).map(f => f[0]);
  assert.deepEqual(words({speed: 90, gear: "D"}), ["90 קמ״ש", "D"]); // clips from before
  assert.deepEqual(words({speed: 0, gear: "D", gas: 0, brake: 35, low: 1, high: 0, turn: "LEFT", belt: [0, null, null, null, 0]}),
    ["0 קמ״ש", "D", "גז 0%", "ברקס 35%", "אור נמוך", "איתות שמאלה", "נהג לא חגור"]);
  assert.ok(!words({belt: [null, null]}).some(w => w.includes("חגור")));
});
