// TinyASR Offline PWA service worker.
// Keep the application shell and WebAssembly runtime available offline.
// Model files in ../models/ are cached separately by index.html (outside this worker's scope).
const SHELL_CACHE = "tinyasr-app-shell-v1";
const SHELL_FILES = [
  "./",
  "./index.html",
  "./manifest.webmanifest",
  "./icon.svg",
  "./tinyasr.wasm",
  "./tinyasr-relaxed.wasm",
  "./tinyasr-mt.wasm",
  "./tinyasr-mt-relaxed.wasm",
  "./tinylid.wasm"
];

self.addEventListener("install", event => {
  event.waitUntil((async () => {
    const cache = await caches.open(SHELL_CACHE);
    await cache.addAll(SHELL_FILES);
    await self.skipWaiting();
  })());
});

self.addEventListener("activate", event => {
  event.waitUntil((async () => {
    const keys = await caches.keys();
    await Promise.all(keys.filter(k => k.startsWith("tinyasr-app-shell-") && k !== SHELL_CACHE).map(k => caches.delete(k)));
    await self.clients.claim();
  })());
});

function withIsolationHeaders(response) {
  if (!response || response.type === "opaque" || response.status === 0) return response;
  const headers = new Headers(response.headers);
  headers.set("Cross-Origin-Opener-Policy", "same-origin");
  headers.set("Cross-Origin-Embedder-Policy", "require-corp");
  headers.set("Cross-Origin-Resource-Policy", "cross-origin");
  return new Response(response.body, { status: response.status, statusText: response.statusText, headers });
}

self.addEventListener("fetch", event => {
  const request = event.request;
  const url = new URL(request.url);
  if (request.method !== "GET" || url.origin !== self.location.origin) return;
  if (request.cache === "only-if-cached" && request.mode !== "same-origin") return;

  event.respondWith((async () => {
    const cache = await caches.open(SHELL_CACHE);
    const cached = await cache.match(request, { ignoreSearch: true });

    // Navigation: prefer the latest page, but use the saved shell without a connection.
    if (request.mode === "navigate") {
      try {
        const fresh = withIsolationHeaders(await fetch(request));
        if (fresh && fresh.ok) await cache.put("./index.html", fresh.clone());
        return fresh;
      } catch {
        return cached || await cache.match("./index.html");
      }
    }

    // Runtime assets: cache-first; update the cache when the network is available.
    if (cached) {
      event.waitUntil(fetch(request).then(response => {
        if (response && response.ok) return cache.put(request, withIsolationHeaders(response));
      }).catch(() => {}));
      return withIsolationHeaders(cached);
    }

    const response = withIsolationHeaders(await fetch(request));
    if (response && response.ok) await cache.put(request, response.clone());
    return response;
  })());
});
