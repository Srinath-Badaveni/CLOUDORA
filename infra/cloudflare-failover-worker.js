/**
 * Cloudora Multi-Backend Auto-Failover Proxy (Cloudflare Workers — Free Tier: 100k req/day)
 *
 * Environment Variables to set in Cloudflare Dashboard -> Workers -> Settings -> Variables:
 *   BACKENDS = "https://cloudora-primary.onrender.com,https://cloudora-backup.onrender.com"
 *
 * All backends MUST share the same MONGODB_URI, SESSION_SECRET, and CLOUD_CREDENTIALS_SECRET.
 * Supports both HTTP (/api/*) and WebSocket upgrades (/ws/agent, /ws/client).
 */

const FAILOVER_STATUSES = new Set([429, 500, 502, 503, 504]);

export default {
  async fetch(request, env) {
    const backends = String(env.BACKENDS || env.PRIMARY_BACKEND || '')
      .split(',')
      .map((u) => u.trim().replace(/\/+$/, ''))
      .filter(Boolean);

    if (backends.length === 0) {
      return new Response(
        JSON.stringify({ error: 'No BACKENDS configured in Cloudflare Worker environment' }),
        { status: 500, headers: { 'Content-Type': 'application/json' } }
      );
    }

    const incomingUrl = new URL(request.url);
    const isWebSocket = (request.headers.get('Upgrade') || '').toLowerCase() === 'websocket';

    // Clone body once for non-GET/HEAD retries
    let bodyBuf = null;
    if (!isWebSocket && request.method !== 'GET' && request.method !== 'HEAD' && request.body) {
      bodyBuf = await request.arrayBuffer();
    }

    let lastResponse = null;
    let lastError = null;

    for (let i = 0; i < backends.length; i++) {
      const targetBase = backends[i];
      const targetUrl = `${targetBase}${incomingUrl.pathname}${incomingUrl.search}`;

      const fwdHeaders = new Headers(request.headers);
      fwdHeaders.set('X-Forwarded-Host', incomingUrl.host);
      fwdHeaders.set('X-Forwarded-Proto', incomingUrl.protocol.replace(':', ''));
      fwdHeaders.delete('host');

      try {
        const init = {
          method: request.method,
          headers: fwdHeaders,
          redirect: 'manual',
          ...(bodyBuf !== null ? { body: bodyBuf } : {}),
        };

        const resp = await fetch(targetUrl, init);

        // WebSocket upgrades return status 101 directly on success
        if (isWebSocket && resp.status === 101) {
          return resp;
        }

        // If healthy or a normal 4xx client response (400/401/403/404/409), return immediately
        if (!FAILOVER_STATUSES.has(resp.status) || i === backends.length - 1) {
          const outHeaders = new Headers(resp.headers);
          outHeaders.set('X-Cloudora-Backend', targetBase);
          return new Response(resp.body, {
            status: resp.status,
            statusText: resp.statusText,
            headers: outHeaders,
          });
        }

        lastResponse = resp;
      } catch (err) {
        lastError = err;
      }
    }

    if (lastResponse) return lastResponse;
    return new Response(
      JSON.stringify({
        error: 'All Cloudora backends are currently unavailable',
        detail: lastError?.message || 'Unknown upstream failure',
      }),
      { status: 503, headers: { 'Content-Type': 'application/json' } }
    );
  },
};
