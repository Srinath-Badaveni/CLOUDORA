# PocketCloud Agent — Cloud Build & Redmi Installation Guide

This guide is designed for a **VS Code-only Windows laptop** (no Android Studio, no local Android SDK, and no local Gradle required).

## 1. Push Code to GitHub
```powershell
git add .
git commit -m "Add PocketCloud native Android agent and APK workflow"
git push origin main
```

## 2. Trigger the APK Build
The workflow [.github/workflows/android-apk.yml](file:///d:/Users/Srinath/Programing/New%20folder%20(2)/.github/workflows/android-apk.yml) runs automatically whenever you push changes in `android-agent/` to `main`.
To trigger it manually:
1. Open your repository on GitHub.
2. Click the **Actions** tab.
3. Select **Build PocketCloud Android APK** on the left.
4. Click **Run workflow** -> **Run workflow**.

## 3. Locate the GitHub Actions Run & Download the APK
1. In **Actions**, click the latest workflow run (`Build PocketCloud Android APK`).
2. Wait for the `build-apk` job to show a green checkmark.
3. Scroll down to **Artifacts** at the bottom of the run summary.
4. Download **`pocketcloud-agent-debug-apk`** (and optionally `pocketcloud-agent-reports` for JUnit & Lint reports).
5. Extract the zip file to obtain `app-debug.apk`.

## 4. Transfer & Install on Redmi 9 Power
1. Transfer `app-debug.apk` to your Redmi 9 Power (via USB cable, Nearby Share, or Telegram/Drive).
2. Tap `app-debug.apk` on your phone.
3. If prompted, enable **Install from unknown sources** for your file manager.
4. Tap **Install** and open **PocketCloud Agent**.

## 5. Configure Render & Pair the Phone
1. Open your Render PocketCloud web app on your laptop and sign in.
2. Go to **Device Management** -> **Generate Pairing Code**.
3. On your Redmi in **PocketCloud Agent -> Pair** tab:
   - Enter your Render URL (e.g., `https://pocketcloud-xxxx.onrender.com`).
   - Enter the pairing code (`PC-XXXX-YYYY`).
   - Tap **Connect & Pair Device**.
4. Grant **Notifications** permission when prompted.

## 6. Configure Internal & microSD Storage (SAF)
1. Open the **Storage** tab in PocketCloud Agent.
2. Tap **Select Internal Storage Folder (SAF)** -> navigate to or create `PocketCloud` on Internal Storage -> tap **Use this folder** -> **Allow**.
3. Tap **Select Portable microSD Folder (SAF)** -> open the top-left drawer -> choose your **SD card** -> create/select `PocketCloud` -> tap **Use this folder** -> **Allow**.
4. Tap **Verify** and confirm both cards show `writable: true` and real GB capacities.

## 7. Enable MIUI Background Reliability
1. Open **Service** tab -> tap **Disable Battery Optimization**.
2. In **MIUI Settings -> Apps -> PocketCloud Agent**:
   - **Battery saver:** `No restrictions`
   - **Autostart:** `Enabled`

## 8. Test Real Operations
1. On your laptop **Dashboard**, confirm **Redmi 9 Power** is **Online** and both volumes show real capacity.
2. Open **My Files**, browse both volumes, create a folder, upload a file, and download it back to verify checksum integrity.

## 9. Debugging Errors
- Check **Dash -> Last Error** and **Transfers** tab in the Android app.
- Check GitHub Actions `pocketcloud-agent-reports` if a cloud build fails.
- Re-run `npm run test:milestone1` locally to verify backend relay health.
