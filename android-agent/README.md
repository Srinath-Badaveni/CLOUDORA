# PocketCloud Agent (Native Android APK)

- **Application Name:** PocketCloud Agent
- **Package Name:** `com.pocketcloud.agent`
- **Minimum Android SDK:** API 29 (Android 10)
- **Target Android SDK:** API 34 (Android 14)

## Features
- Zero Termux, Node.js, or root required.
- Encrypted credential storage (`EncryptedSharedPreferences` + Android Keystore).
- Outbound HTTPS pairing + WSS WebSocket relay to your Render PocketCloud server.
- Independent **Internal Storage** and **Portable microSD** via Android Storage Access Framework (`OpenDocumentTree` + `takePersistableUriPermission`) with real write-probe verification.
- Bounded-memory 4 MB chunked upload/download streaming with SHA-256 verification.
- Foreground Service (`dataSync`), `ConnectivityManager.NetworkCallback` Wi-Fi recovery, and `WorkManager` periodic health checks.

## Cloud Build (No Android Studio Needed)
See [BUILD_AND_TEST.md](file:///d:/Users/Srinath/Programing/New%20folder%20(2)/android-agent/BUILD_AND_TEST.md) for the complete GitHub Actions APK build and Redmi installation guide.
