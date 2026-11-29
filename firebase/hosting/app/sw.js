// TransPay web app service worker: makes the app installable and open instantly.
// Only the app's own files are cached (network first, so updates show at once; the cached copy
// is used when offline). Payment data never goes through here: it lives in Firestore, encrypted.

const CACHE = "transpay-app-v3";
const SHELL = [
  "/app/", "/app/index.html", "/app/app.css", "/app/app.js", "/app/manifest.webmanifest",
  "/app/icon-192.png", "/app/icon-512.png", "/app/apple-touch-icon.png", "/config.js"
];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  const url = new URL(req.url);
  if (req.method !== "GET" || url.origin !== self.location.origin) return; // Firebase etc.: straight to the network
  event.respondWith(
    fetch(req)
      .then((res) => {
        if (res.ok) {
          const copy = res.clone();
          caches.open(CACHE).then((c) => c.put(req, copy));
        }
        return res;
      })
      .catch(() => caches.match(req, { ignoreSearch: true }).then((hit) => hit || caches.match("/app/")))
  );
});
