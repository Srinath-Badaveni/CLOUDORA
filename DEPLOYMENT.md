# PocketCloud Deployment Guide (Render + Custom Domain)

## 1. Environment Variables (Render Web Service)

| Variable | Required | Description |
|---|---|---|
| `PORT` | Auto by Render | HTTP & WebSocket server port (defaults to `3000` locally). |
| `NODE_ENV` | Yes (`production`) | Enables `Secure` cookies and production PostgreSQL SSL. |
| `DATABASE_URL` | Yes | PostgreSQL connection string from Render Managed PostgreSQL. |
| `SESSION_SECRET` | Yes | 64-char random hex secret for signing HTTP-only sessions. |
| `TRUST_PROXY` | Yes (`1`) | Required behind Render's TLS reverse proxy for `req.ip` and `Secure` cookies. |
| `HEARTBEAT_TIMEOUT_MS` | Optional (`90000`) | Marks device offline if no heartbeat arrives within 90 seconds. |
| `PAIRING_CODE_TTL_MS` | Optional (`600000`) | One-time pairing code expiration (10 minutes). |

## 2. Deploy via Render Blueprint (`render.yaml`)
1. Push this repository to GitHub.
2. In the Render Dashboard, click **New -> Blueprint** and select your repository.
3. Render will provision:
   - `pocketcloud` (Node Web Service running `npm run build` then `npm start`)
   - `pocketcloud-db` (Managed PostgreSQL)
4. In **Settings -> Custom Domains**, attach your custom domain (Render automatically provisions Let's Encrypt HTTPS + WSS).
5. Open your public URL, create the initial **Owner** account, and pair your Redmi 9 Power using [docs/REDMI_SETUP.md](file:///d:/Users/Srinath/Programing/New%20folder%20(2)/docs/REDMI_SETUP.md).
