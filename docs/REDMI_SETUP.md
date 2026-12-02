# Redmi 9 Power + Termux Setup Guide

## 1. Prerequisites on Redmi 9 Power
1. Install **Termux** from **F-Droid** or GitHub Releases (do **not** use the outdated Google Play Store version).
2. Install **Termux:API** and **Termux:Boot** from F-Droid.
3. Open **Android Settings -> Apps -> Termux -> Battery** -> set to **No restrictions** (disable MIUI Battery Saver).
4. Open **Android Settings -> Apps -> Termux -> Autostart** -> **Enable**.
5. Open **Termux:Boot** once so Android registers its boot receiver.

## 2. Install the Storage Agent
In Termux:
```bash
pkg update && pkg upgrade -y
pkg install -y git nodejs-lts termux-api
git clone <your-pocketcloud-repo-url> ~/pocketcloud
cd ~/pocketcloud/android-storage-agent
bash scripts/install-termux.sh
```

## 3. Storage Permissions (Internal + 256 GB microSD)
1. **Internal Storage:** `termux-setup-storage` creates `~/storage/shared`. The agent automatically creates `~/storage/shared/PocketCloud`.
2. **Portable microSD (256 GB):**
   - On **Android 11+ (MIUI 12.5/13)**: Go to **Android Settings -> Apps -> Termux -> Permissions -> Files and media -> Allow management of all files**. The agent will auto-detect `/storage/<SD-UUID>/PocketCloud`.
   - On **Android 10 (MIUI 12)** or if `/storage/<SD-UUID>` reports `permission_required`:
     - Either set `MICROSD_STORAGE_PATH` to Termux's app-specific SD card directory (`/storage/<SD-UUID>/Android/data/com.termux/files/PocketCloud`), **OR**
     - Configure a native Android SAF DocumentTree helper and set `SAF_HELPER_URL=http://127.0.0.1:8765` in `.env`.
   - The dashboard will always report the real `writable` / `readable` / `unmounted` status of your microSD card.

## 4. Pair & Start
1. Open your Render PocketCloud URL -> **Device Management** -> **Generate Pairing Code**.
2. In Termux (`~/pocketcloud/android-storage-agent`):
   ```bash
   npm run pair -- --server https://your-pocketcloud-app.onrender.com --code PC-XXXX-YYYY
   npm start
   ```
3. To verify boot automation, reboot the Redmi and confirm the device comes back **Online** in the Render Dashboard within ~30 seconds.
