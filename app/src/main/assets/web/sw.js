const CACHE = "shomer-0.33.2";
const FILES = [
  "/", "/index.html", "/app.css", "/car.css", "/car.js", "/carlive.js", "/carclip.js", "/app.js", "/live.js", "/theme.js",
  "/manifest.webmanifest", "/icon.svg",
  "/font/heebo_regular.ttf", "/font/heebo_medium.ttf", "/font/heebo_bold.ttf",
];

self.addEventListener("install", (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(FILES)).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (e) => {
  e.waitUntil(caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k)))));
  self.clients.claim();
});

self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  if (url.origin !== location.origin) return;
  if (url.pathname.startsWith("/api/")) return;
  e.respondWith(caches.match(e.request).then((hit) => hit || fetch(e.request)));
});
