const CACHE_NAME = "cammonitor-viewer-v22";
const MEDIAPIPE_CACHE_NAME = "cammonitor-mediapipe-0.10.35";
const APP_SHELL_URLS = [
  "./",
  "./index.html",
  "./styles.css",
  "./manifest.webmanifest",
  "./icons/icon-180.png",
  "./icons/icon-192.png",
  "./icons/icon-512.png",
  "./vendor/mqtt.min.js?v=5.16.1",
  "./vendor/jsQR.js?v=1.4.0",
  "./src/config.js",
  "./src/app.js",
  "./src/crypto.js",
  "./src/storage.js",
  "./src/signaling.js",
  "./src/pairing.js",
  "./src/webrtc.js",
  "./src/tracker.js",
  "./src/i18n.js",
  "./src/ui.js",
  "./src/logger.js"
];

function isVersionPinnedAsset(url) {
  return url.includes("/vendor/") || url.includes("/icons/");
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(CACHE_NAME)
      .then((cache) =>
        Promise.all(
          APP_SHELL_URLS.map((u) => {
            const req = isVersionPinnedAsset(u) ? u : new Request(u, { cache: "no-cache" });
            return cache.add(req);
          })
        )
      )
      .then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(
          keys
            .filter((k) => k !== CACHE_NAME && k !== MEDIAPIPE_CACHE_NAME)
            .map((k) => caches.delete(k))
        )
      )
      .then(() => self.clients.claim())
  );
});

function isAppCodeRequest(url) {
  return (
    url.pathname.endsWith("/styles.css") ||
    url.pathname.endsWith("/manifest.webmanifest") ||
    url.pathname.includes("/src/")
  );
}

self.addEventListener("fetch", (event) => {
  const { request } = event;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;

  if (request.mode === "navigate") {
    event.respondWith(
      fetch(new Request(request, { cache: "no-cache" }))
        .then((resp) => {
          if (resp && resp.ok) {
            const copy = resp.clone();
            caches.open(CACHE_NAME).then((c) => c.put("./index.html", copy)).catch(() => {});
          }
          return resp;
        })
        .catch(() => caches.match("./index.html"))
    );
    return;
  }

  // Network-first (bypassing stale HTTP max-age cache via ETag revalidation) for app ES modules & CSS
  if (isAppCodeRequest(url)) {
    event.respondWith(
      fetch(new Request(request, { cache: "no-cache" }))
        .then((resp) => {
          if (resp && resp.ok) {
            const copy = resp.clone();
            caches.open(CACHE_NAME).then((c) => c.put(request, copy)).catch(() => {});
          }
          return resp;
        })
        .catch(() => caches.match(request))
    );
    return;
  }

  // Lazy-loaded MediaPipe WASM & model assets: cache separately so app shell bumps don't re-download ~15 MB
  if (url.pathname.includes("/vendor/mediapipe/")) {
    event.respondWith(
      caches.open(MEDIAPIPE_CACHE_NAME).then((cache) =>
        cache.match(request).then((cached) => {
          if (cached) return cached;
          return fetch(request).then((resp) => {
            if (resp && resp.ok) {
              cache.put(request, resp.clone()).catch(() => {});
            }
            return resp;
          });
        })
      )
    );
    return;
  }

  // Cache-first (with background revalidate) for version-pinned vendor bundles & icons
  event.respondWith(
    caches.match(request).then((cached) => {
      const networkFetch = fetch(request)
        .then((resp) => {
          if (resp && resp.ok) {
            const copy = resp.clone();
            caches.open(CACHE_NAME).then((c) => c.put(request, copy)).catch(() => {});
          }
          return resp;
        })
        .catch(() => cached);
      return cached || networkFetch;
    })
  );
});
