const CACHE_NAME = 'cloudora-shell-v5';
const APP_SHELL_ASSETS = [
  '/',
  '/index.html',
  '/offline.html',
  '/manifest.webmanifest',
  '/icons/logo.png',
  '/icons/icon-192.png',
  '/icons/icon-512.png',
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) => cache.addAll(APP_SHELL_ASSETS)).catch(() => {})
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k)))
    )
  );
  self.clients.claim();
});

self.addEventListener('message', (event) => {
  if (event.data && event.data.type === 'SKIP_WAITING') {
    self.skipWaiting();
  }
});

self.addEventListener('fetch', (event) => {
  const { request } = event;
  const url = new URL(request.url);

  // Intercept progressive E2EE Range requests for <video> playback and fulfill via active window session
  if (
    request.method === 'GET' &&
    url.origin === self.location.origin &&
    url.pathname.startsWith('/__cloudora_stream/')
  ) {
    const streamId = decodeURIComponent(url.pathname.slice('/__cloudora_stream/'.length).split('/')[0] || '');
    const rangeHeader = request.headers.get('Range') || '';
    event.respondWith(
      (async () => {
        try {
          let client = event.clientId ? await self.clients.get(event.clientId) : null;
          if (!client) {
            const all = await self.clients.matchAll({ type: 'window', includeUncontrolled: false });
            client = all[0] || null;
          }
          if (!client) {
            return new Response('Streaming window unavailable', { status: 503 });
          }
          const result = await new Promise((resolve, reject) => {
            const channel = new MessageChannel();
            const timer = setTimeout(() => reject(new Error('Stream range timeout')), 25000);
            channel.port1.onmessage = (ev) => {
              clearTimeout(timer);
              resolve(ev.data);
            };
            client.postMessage(
              {
                type: 'CLOUDORA_STREAM_RANGE',
                streamId,
                range: rangeHeader,
              },
              [channel.port2]
            );
          });
          if (!result || !result.ok) {
            return new Response(result?.error || 'Stream error', { status: result?.status || 502 });
          }
          return new Response(result.body, {
            status: result.status || 206,
            headers: result.headers || {},
          });
        } catch (err) {
          return new Response(String(err?.message || 'Stream failed'), { status: 503 });
        }
      })()
    );
    return;
  }

  // NEVER cache non-GET requests, API responses, auth routes, or WebSocket upgrades
  if (
    request.method !== 'GET' ||
    url.origin !== self.location.origin ||
    url.pathname.startsWith('/api/') ||
    url.pathname.startsWith('/ws/')
  ) {
    return;
  }

  // Network-first for navigation requests with offline.html fallback
  if (request.mode === 'navigate') {
    event.respondWith(
      fetch(request).catch(async () => {
        const cache = await caches.open(CACHE_NAME);
        return (await cache.match('/offline.html')) || Response.error();
      })
    );
    return;
  }

  // Stale-while-revalidate for static UI assets (JS, CSS, icons)
  event.respondWith(
    caches.match(request).then((cached) => {
      const fetchPromise = fetch(request)
        .then((networkRes) => {
          if (networkRes && networkRes.status === 200 && networkRes.type === 'basic') {
            const clone = networkRes.clone();
            caches.open(CACHE_NAME).then((cache) => cache.put(request, clone));
          }
          return networkRes;
        })
        .catch(() => cached);
      return cached || fetchPromise;
    })
  );
});
