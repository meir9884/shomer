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
