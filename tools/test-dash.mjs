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
