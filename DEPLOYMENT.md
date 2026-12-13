# Cloudora Deployment Guide (Netlify frontend + independent API)

## API service

| Variable | Required | Description |
|---|---|---|
| `PORT` | Set by host | HTTP & WebSocket server port (defaults to `3000` locally). |
| `NODE_ENV` | Yes (`production`) | Enables secure cookies and production settings. |
| `MONGODB_URI` | Yes | MongoDB connection string. |
| `SESSION_SECRET` | Yes | Secret for signing HTTP-only sessions. |
| `TRUST_PROXY` | Yes (`1`) | Required behind a TLS reverse proxy for `req.ip` and secure cookies. |
| `FRONTEND_ORIGINS` | Yes | Comma-separated exact web app origin(s). Required for the authenticated WebSocket ticket flow. |
| `GOOGLE_REDIRECT_URI` | Recommended | Exact Google OAuth callback URI, `https://<API-origin>/api/cloud/google-drive/callback`. Register this API URI in Google Cloud Console; do not register the Netlify frontend URL as the callback. |
| `MAX_RENDER_FILE_RELAY_BYTES` | `0` in `render.yaml` | Maximum payload relayed through the API. Keep `0` to disable file relay. |
| `HEARTBEAT_TIMEOUT_MS` | Optional (`90000`) | Marks device offline if no heartbeat arrives within 90 seconds. |
| `PAIRING_CODE_TTL_MS` | Optional (`600000`) | One-time pairing code expiration (10 minutes). |

The API service is HTTP/WebSocket-only. It does not install or serve the frontend bundle.

## Netlify frontend

1. Connect the repository to Netlify. The checked-in `netlify.toml` uses `frontend/` as the base and publishes `frontend/dist`.
2. Set `VITE_API_BASE_URL` to the API's HTTPS origin. For automatic failover, use the stable load-balancer hostname (for example, `https://api.example.com`), not an individual backend origin.
3. Deploy the site, then add its exact HTTPS origin to each API backend's `FRONTEND_ORIGINS`.
4. Create the initial owner account on the Netlify site and pair the storage agent.

Netlify proxies `/api/*` to `VITE_API_BASE_URL`, keeping browser API requests and session cookies same-origin. WebSocket connections use the same hostname over `wss://` and authenticate with short-lived, single-use tickets.

## Automatic backend failover

Put a health-checking load balancer in front of two or more API/WebSocket deployments and point a stable DNS name such as `api.example.com` at it. Configure an HTTPS monitor for `GET /api/health` (healthy response: `200`) and route both HTTP and WebSocket traffic through the same load-balancer hostname. Use the load balancer's health-based failover policy for the primary and standby pools; backend deployment changes then require no frontend rebuild.

All backend instances must use the same MongoDB cluster and database, `SESSION_SECRET`, `FRONTEND_ORIGINS`, cloud-provider configuration, and compatible application version. MongoDB-backed sessions and atomic, expiring WebSocket tickets are shared across instances. Keep Redis configuration consistent when Redis is enabled. Never use per-instance/in-memory sessions for a failover deployment.

Failover affects new HTTP requests and new WebSocket connections; an established WebSocket cannot be moved between servers. On backend failure, web and agent clients must reconnect through the stable hostname. A connected storage agent may appear offline until its reconnect succeeds. The existing Render origin remains usable for a single-instance deployment, but does not provide automatic failover.

For Netlify builds, `VITE_API_BASE_URL` is used both for the `/api/*` proxy and the WebSocket hostname. Set it in Netlify's build environment to the stable load-balancer origin, and set each backend's `FRONTEND_ORIGINS` to the exact deployed web origin(s).

## File-transfer routing

- Upload/download file bytes directly between clients, the storage agent, and configured cloud providers.
- Keep API-provider WebSocket traffic for control messages and progress only.
- Direct cloud upload failures are reported; they do not silently retry through Render.
- Direct downloads should use `/api/transfers/resolve-source` and the returned provider URL. The API `/api/transfers/download` relay is disabled when `MAX_RENDER_FILE_RELAY_BYTES=0`.
- Same-Wi-Fi client-to-agent LAN HTTP and browser WebRTC transfers are not implemented yet; agent-only files need cloud staging to be available.

See [docs/REDMI_SETUP.md](./docs/REDMI_SETUP.md) for pairing details.
