# PocketCloud Security Design

## 1. Threat Model & Boundaries
- **Public Surface:** Render HTTPS/WSS endpoint exposed to the internet.
- **Private Storage Node:** Redmi 9 Power on home Wi-Fi; no open inbound ports, no public IP exposure, outbound-only `wss://` connection.

## 2. Authentication & Session Security
- **User Passwords:** Hashed with **Argon2id** (`memoryCost: 19456`, `timeCost: 2`, `parallelism: 1`).
- **Sessions:** `express-session` backed by PostgreSQL (`connect-pg-simple`), `HttpOnly`, `SameSite=Lax`, `Secure` in production (`NODE_ENV=production` behind `TRUST_PROXY=1`).
- **Device Credentials:** One-time pairing codes (`PC-XXXX-YYYY`, 10-minute TTL) exchange for a 256-bit random `deviceToken` stored as an Argon2id hash in PostgreSQL. Devices can be revoked at any time, immediately closing their WebSocket.
- **No Public Access:** All file, folder, transfer, and device APIs require an authenticated user session (except explicit, revocable, time-limited `shared_links` tokens if created by the owner).

## 3. Filesystem & Path Security (Redmi Agent + Render Validation)
- **Canonical Containment:** Every relative path is normalized (null bytes rejected, `\` converted to `/`, `..` segments rejected) and resolved with `fs.realpathSync()` against the volume's canonical root (`rootReal`). Any resolved path not equal to `rootReal` and not starting with `rootReal + path.sep` is rejected with `UNSAFE_PATH`.
- **Symlink Escape Prevention:** `lstat` checks reject symlinks pointing outside the volume root, and directory scans use `withFileTypes` without following symlinks.
- **Filename Sanitization:** Strips control characters and `[\/\\<>:"|?*]`, normalizes Unicode NFC, prefixes Windows/FAT reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`), and caps component length at 200 characters.
- **No Arbitrary Shell Execution:** Neither Render nor the WebSocket protocol accepts shell commands. All operations are typed RPCs.

## 4. Transport, Rate Limiting & Integrity
- **HTTPS / WSS:** Enforced on Render; Helmet security headers (`X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: same-origin`).
- **Rate Limiting:** Strict limits on `/api/auth/*`, `/api/devices/pair`, and general `/api/*` routes.
- **Integrity:** Uploads stream to `.pocketcloud-tmp/<transferId>.part`, verify SHA-256 on completion, and atomically rename to the final destination.
- **Audit Logs:** Logins, failed logins, pairing, device online/offline, revocations, file mutations, and share link creation are recorded in PostgreSQL `audit_logs`.
