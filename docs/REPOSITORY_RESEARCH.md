# PocketCloud — Reference Repository Research Report

> **Purpose:** Engineering evaluation of five existing Android/Termux personal-cloud and home-server repositories to inform the custom **PocketCloud (Render Cloud Relay + Redmi 9 Power Storage Agent)** architecture.  
> **Rule of Evidence:** Every claim below is tagged as:
> - **[Verified: Source]** — directly observed in the repository's source files.
> - **[Documented: README]** — stated in repository documentation/README.
> - **[Assumption: Needs Device Test]** — hardware/OS-specific behavior on Redmi 9 Power (MIUI / Android 10–12) that must be verified on the physical phone.

---

## 1. Repository Overview

| # | Repository | Primary Stack | Target Environment | License |
|---|------------|--------------|--------------------|---------|
| 1 | `huzefdev/pocket-cloud` | Termux Bash installer + Native Android Java app (`FileBrowser`, `Syncthing`, `Jellyfin` via `proot-distro`) | Android + Termux / APK | **GPLv3** (`LICENSE`) |
| 2 | `sudiptacmd/homedroid` | Native Android Kotlin app + Rust desktop companion + Go/native helpers | Android 10+ APK | **GPLv3** (`LICENSE`) |
| 3 | `ashwithfrank/AFDrive` | Python (Flask) + SQLite + HTML/CSS/JS | Termux / Linux LAN | **No LICENSE file** (All rights reserved by default) |
| 4 | `handriss/mobile-home-server` | Termux Bash scripts + Nginx + ADB provisioning + `termux-battery-status` | Android + Termux (ADB) | **MIT** (`LICENSE`) |
| 5 | `diego-abuv/diy-mobile-server` | Termux Bash scripts + `filebrowser` + `cloudflared` + `sshd` + Discord webhook | Android + Termux | **No LICENSE file** |

---

## 2. Relevant Source Files & Implementation Details

### A. Pocket Cloud (`huzefdev/pocket-cloud`)
- **[Verified: Source]** `scripts/install.sh`:
  - Acquires `termux-wake-lock` and runs `termux-setup-storage` to mount `~/storage/shared`.
  - Installs `filebrowser` (port `8080`, root `~/storage/shared`, default credentials `admin`/`admin`), `syncthing` (port `8384`, bound to `0.0.0.0`), and `jellyfin` inside an Ubuntu `proot-distro` container (port `8096`, binding `~/storage/shared` to `/media/storage`).
  - Generates `~/start-services.sh` which detects the local `wlan0` IPv4 address and starts all daemons with `nohup ... &`.
- **[Verified: Source]** `app/src/dev/huzef/pocketcloud/service/PocketCloudService.java` & `core/HardwareTelemetry.java`:
  - Implements an Android Foreground Service (`startForeground`) holding a `PowerManager.WakeLock` and spawning `filebrowser` / `syncthing` binaries packaged in `nativeLibraryDir`.
  - Reads battery temperature, charge level, RAM usage (`ActivityManager.MemoryInfo`), and network throughput (`TrafficStats`).

### B. Homedroid (`sudiptacmd/homedroid`)
- **[Verified: Source]** `app/src/main/java/dev/homedroid/StorageCore.kt` & `Storage.kt`:
  - Uses `StorageManager.storageVolumes` plus a fallback scan of `/storage` for UUID-named directories matching `[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}` (FAT/exFAT SD cards) or standard UUIDs.
  - Explicitly distinguishes **Android < 11 (`SDK_INT < 30`)** vs **Android 11+ (`SDK_INT >= 30`)**:
    - On `SDK_INT < 30`, secondary volumes (SD cards / USB drives) are marked `appDirOnly = true` because `java.io.File` cannot write outside `Context.getExternalFilesDirs(null)` (`Android/data/<pkg>/files`) even with `WRITE_EXTERNAL_STORAGE`.
    - On `SDK_INT >= 30`, it checks `Environment.isExternalStorageManager()` (`MANAGE_EXTERNAL_STORAGE` / "All files access") and uses `StorageVolume.directory` to access arbitrary folders on both internal storage and SD cards.
  - Recomputes `Storage.volumes(ctx)` on every call rather than caching mount state, so SD card / USB insertion or removal is reflected immediately on refresh.
- **[Verified: Source]** `app/src/main/java/dev/homedroid/BootReceiver.kt`:
  - Listens for `Intent.ACTION_BOOT_COMPLETED` and `Intent.ACTION_MY_PACKAGE_REPLACED` to restart `ServerService` automatically after reboot or app update.

### C. AFDrive (`ashwithfrank/AFDrive`)
- **[Verified: Source]** `fs_utils.py`:
  - Implements `_normalize_relative()` and `safe_join_storage()` using `os.path.realpath()` containment checks (`resolved == storage_root or resolved.startswith(storage_root + os.sep)`), blocking `..`, null bytes, Windows backslashes, and **symlink escapes**.
  - Implements `sanitize_name()` (Unicode `NFC` normalization, stripping control chars & `[\/\\\x00-\x1f<>:"|?*]`, prefixing Windows/FAT reserved names `CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`, and capping filename length at `200` chars).
  - Implements `unique_destination()` (`file (1).ext`, `file (2).ext`) so uploads/creates never silently overwrite existing files.
  - Uses `os.walk(..., followlinks=False)` for directory traversal.
- **[Verified: Source]** `app.py` & `config.py`:
  - Sets `HttpOnly`, `SameSite=Lax`, and configurable `Secure` session cookies.
  - Applies strict security headers on every response (`X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: same-origin`, and `Content-Security-Policy`).
  - Auto-generates and persists a `0o600` secret key if none is provided via environment variables.

### D. Mobile Home Server (`handriss/mobile-home-server`)
- **[Verified: Source]** `home-server/scripts/battery-monitor.sh`:
  - Explicitly notes that raw `/sys` battery nodes are **SELinux-blocked** for unprivileged Termux/Android apps; uses `termux-battery-status` (Termux:API) instead.
  - Uses a state-machine pattern (alerting only on state transitions for battery temperature/health) and **atomic file writes** (`write to .tmp -> mv .tmp target`).
  - Supports dead-man's-switch heartbeat URLs and `ntfy` alerts.
- **[Verified: Source]** `home-server/scripts/termux-run.sh`:
  - Automates Termux provisioning over ADB without brittle shell escaping.

### E. DIY Mobile Server (`diego-abuv/diy-mobile-server`)
- **[Verified: Source]** `scripts/boot.sh` & `scripts/watchdog.sh`:
  - Prevents duplicate instances using `flock -n 9` on a lockfile plus stale-PID verification (`! kill -0 "$lock_pid"`).
  - Uses `termux-wake-lock` and a `watchdog.sh` script (intended for `crond`) to check service liveness and restart dead processes.
  - Exposes `filebrowser` externally via `cloudflared` quick-tunnels (random URLs posted to a Discord webhook on each restart).

---

## 3. Useful Architecture Patterns

1. **Outbound Persistent Tunneling without Port Forwarding:** Rather than `diy-mobile-server`'s ephemeral `cloudflared` URLs or `pocket-cloud`'s LAN-only IP, an **outbound authenticated WebSocket (`wss://`) from Redmi -> Render** gives one permanent public URL with zero router configuration.
2. **Defense-in-Depth Path & Filename Security (`AFDrive`):** Canonical `realpath()` containment checks + symlink rejection + `sanitize_name()` + `unique_destination()` should be implemented in our Node.js storage agent on the Redmi AND validated on the Render relay.
3. **Single-Instance Locking & Stale-PID Cleanup (`diy-mobile-server`):** Crucial on Android/Termux where `Termux:Boot` or manual restarts might otherwise launch duplicate agent processes.
4. **Dynamic Volume Re-Probing (`homedroid`):** Probing storage availability and capacity on-demand (and on every heartbeat/status check) rather than caching mount state indefinitely ensures SD card removal/remounting is detected promptly.
5. **Atomic File Finalization (`mobile-home-server`):** Writing uploads to a temporary `.part` file and atomically renaming (`fs.rename`) only after SHA-256 verification prevents corrupted/partial files from appearing in user directories.

---

## 4. Features Worth Adapting

- **From `AFDrive` (conceptually):** Strict path canonicalization, reserved-name sanitization, duplicate-safe naming, and preview categorization (image/video/PDF/text).
- **From `homedroid` (conceptually):** Independent volume modeling (`internal` vs `microsd`), UUID directory detection under `/storage`, and explicit Android version / permission-state reporting (`mounted`, `writable`, `readable`, `permission_required`, `unmounted`).
- **From `mobile-home-server` (MIT):** `termux-battery-status` telemetry integration (non-blocking optional) and atomic temp-to-final file writes.
- **From `diy-mobile-server` (conceptually):** PID/lockfile single-instance enforcement and watchdog/boot recovery scripts for Termux.

---

## 5. Features Unsuitable for PocketCloud

- **`pocket-cloud`'s `proot-distro` Ubuntu + Jellyfin + Syncthing + FileBrowser stack:** Too heavy on RAM/CPU for a 24/7 background storage agent on Redmi 9 Power, exposes LAN-only services with weak defaults (`admin`/`admin`), and duplicates Render's web UI role.
- **`diy-mobile-server`'s ephemeral `cloudflared` quick-tunnels:** URL changes on every reboot/disconnect; incompatible with Render's single stable public URL and PostgreSQL auth.
- **`AFDrive`'s local SQLite + Flask monolith:** Running the public web app directly on the phone exposes the phone's IP/tunnel directly and violates the requirement that Render hosts the web app + PostgreSQL while the Redmi is only the storage node.
- **`homedroid`'s full-phone APK monolith (AI/LLM, Wi-Fi repeater, webcam, macropads):** Out of scope and GPLv3-licensed; PocketCloud needs a focused, lightweight Node.js Termux agent + clean SAF helper where required.

---

## 6. Android & SD Card Compatibility Findings (Redmi 9 Power)

- **[Verified: Source in `homedroid` & `pocket-cloud`]** `termux-setup-storage` only symlinks **internal shared storage** (`~/storage/shared` -> `/storage/emulated/0`) and app-specific directories; it does **not** guarantee write access to arbitrary folders on a portable microSD card.
- **[Verified: Source in `homedroid/Storage.kt`]** On Android 10 (`API 29`), direct `File` writes to `/storage/<UUID>/PocketCloud` fail with `EACCES` unless using **Storage Access Framework (SAF)** (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`) or writing inside `Android/data/<pkg>/files`. On Android 11+ (`API 30+`), `MANAGE_EXTERNAL_STORAGE` ("All files access" granted to Termux in MIUI Settings) allows direct filesystem access, **or** SAF can be used.
- **[Assumption: Needs Device Test]** The Redmi 9 Power launched with Android 10 (MIUI 12) and received updates to Android 11/12 (MIUI 12.5/13). Exact behavior of `/storage/<SD-UUID>/PocketCloud` inside Termux vs. SAF bridge on the user's specific MIUI build **must be tested on the physical Redmi 9 Power**.
- **[Assumption: Needs Device Test]** MIUI aggressively kills background processes unless **MIUI Battery Saver = "No restrictions"**, **Autostart** is enabled for Termux & Termux:Boot, and `termux-wake-lock` is active.

---

## 7. Security Concerns Observed in Reference Repos

1. **Default credentials (`pocket-cloud`):** `install.sh` initializes FileBrowser with `admin`/`admin` listening on `0.0.0.0:8080`.
2. **Unencrypted/LAN-only HTTP (`pocket-cloud`, `AFDrive`):** Safe only on trusted LAN; public exposure requires HTTPS/WSS, Argon2id/strong password hashing, rate limiting, and HttpOnly/Secure cookies.
3. **Symlink & path traversal risks:** Only `AFDrive` properly mitigated both `..` and symlink escapes via `realpath()` containment; the others relied on third-party binaries (`filebrowser`).
4. **No device revocation (`diy-mobile-server`, `pocket-cloud`):** PocketCloud must support per-device revocable tokens hashed in PostgreSQL.

---

## 8. Licensing & Attribution Requirements

- **`pocket-cloud` (GPLv3)** & **`homedroid` (GPLv3):** Strong copyleft licenses. **We will NOT copy or incorporate source code from either repository**, keeping PocketCloud's codebase 100% original.
- **`AFDrive` & `diy-mobile-server` (No LICENSE file):** All rights reserved by default. **We will NOT copy source code from these repositories**; we only apply standard security engineering principles (canonical path containment, atomic writes, lockfiles) implemented from scratch in Node.js/TypeScript.
- **`mobile-home-server` (MIT):** Permissive license; if any shell snippet patterns are adapted, copyright notice is preserved, though our Termux scripts will be written cleanly for PocketCloud's agent.

---

## 9. Comparison Table

| Criterion | Pocket Cloud | Homedroid | AFDrive | Mobile Home Server | DIY Mobile Server | **PocketCloud (Ours)** |
|---|---|---|---|---|---|---|
| **Public URL** | No (LAN) | DDNS / Tailscale | No (LAN) | No (LAN/ADB) | Ephemeral `cloudflared` | **Render HTTPS/WSS** |
| **Storage Location** | Phone | Phone | Phone | Phone | Phone | **Redmi Only (Relay on Render)** |
| **SD Card Strategy** | Internal only | `StorageManager` + API<30/30+ | Single root | N/A | Single root | **Independent Internal + MicroSD (FS + SAF)** |
| **Path Security** | FileBrowser | App-managed | `realpath()` containment | N/A | FileBrowser | **`realpath()` + symlink + name sanitization** |
| **Streaming / RAM** | FileBrowser | Native HTTP | Flask `send_file` | Nginx | FileBrowser | **Bounded 4/8 MB WS chunks + SHA-256** |
| **Auth & DB** | FileBrowser BoltDB | Local token | Flask + SQLite | Basic/SSH | FileBrowser BoltDB | **Render PostgreSQL + Argon2id + Device Tokens** |

---

## 10. Final Recommended Architecture

1. **Render (Cloud Control & Relay Plane):** Express + `ws` WebSocket server + React frontend + PostgreSQL (users, sessions, paired devices, volume health, metadata cache, transfer state, audit logs). Never stores original user files permanently; streams binary chunks with backpressure between Browser and Redmi.
2. **Redmi 9 Power (Physical Storage Plane):** Lightweight `android-storage-agent/` in Node.js under Termux with:
   - Single-instance PID lockfile + `termux-wake-lock` + `Termux:Boot` autostart.
   - Outbound `wss://` connection with exponential backoff + jitter, device-token auth, and 30s heartbeats.
   - **Two independent storage adapters:** `internal` (`~/storage/shared/PocketCloud`) and `microsd` (configurable SD path + Android SAF helper bridge, verifying read/write/mount state without ever assuming writability or silently redirecting writes).
   - Strict `realpath()` path containment, atomic `.part` -> SHA-256 -> `rename()` uploads, and bounded-memory chunked streaming.
