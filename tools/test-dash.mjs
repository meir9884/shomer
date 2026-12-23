import { readFileSync } from "node:fs";
import { test } from "node:test";
import assert from "node:assert/strict";

const html = readFileSync(new URL("../app/src/main/assets/web/index.html", import.meta.url), "utf8");
const css = readFileSync(new URL("../app/src/main/assets/web/app.css", import.meta.url), "utf8");
const app = readFileSync(new URL("../app/src/main/assets/web/app.js", import.meta.url), "utf8");
const live = readFileSync(new URL("../app/src/main/assets/web/live.js", import.meta.url), "utf8");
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
  assert.match(app, /pendingUntil/);
  assert.match(app, /holdClimate/);
  assert.match(app, /\/api\/ota\/install/);
  assert.match(css, /safe-area-inset-bottom/);
  assert.match(css, /--bg:#0[0-9a-f]{5}/);
});

test("live view keeps iPhone fallback and adds reconnect tools", () => {
  assert.match(live, /ManagedMediaSource/);
  assert.match(live, /liveReconnect/);
  assert.match(live, /liveSnap/);
  assert.match(live, /\/api\/snapshot/);
  const ver = readFileSync(new URL("../app/build.gradle.kts", import.meta.url), "utf8").match(/versionName = "([^"]+)"/)[1];
  assert.ok(sw.includes(`shomer-${ver}`), "service-worker cache name follows versionName");
  assert.match(html, /id="vrOn"/);
  assert.match(html, /id="otaApkUpload"/);
  assert.match(app, /XMLHttpRequest/);
});

test("scripts avoid syntax the car's WebView cannot parse", () => {
  for (const [name, src] of [["app.js", app], ["live.js", live], ["sw.js", sw]]) {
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
