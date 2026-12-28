# PRESENT+ — Make Every Day Count.

**PRESENT+** is a 100% offline-first, privacy-focused personal life-management and utility platform for Android, built with Kotlin, Jetpack Compose, Material 3, Room, DataStore, and Hilt, and optimized for **Samsung Galaxy A36 5G** (Android 15+, ARM64, One UI, AMOLED 120 Hz).

No internet connectivity, no account registration, no cloud servers, no subscriptions, and zero advertisements or tracking SDKs.

---

## Feature List (18+ Integrated Modules)

1. **Home Dashboard**: Greeting, date, daily progress, upcoming reminders, screen-time summary, focus status, quick actions, and customizable card visibility.
2. **Explore & Search**: Instant search across all modules organized into *My Day*, *Wellbeing*, *My Money*, *My Space*, *My Knowledge*, and *Everyday Tools*.
3. **Unified Quick Create**: One-tap creation for Tasks, Notes, Reminders, Expenses, Habits, Events, Journal entries, and Checklists.
4. **Digital Wellbeing**: Real on-device app usage via `UsageStatsManager` and configurable daily app limits.
5. **Focus & App Blocker**: Pomodoro / Deep Work circular focus timer, session history, and configurable app block rules.
6. **Planner & Tasks**: Priority tasks, completion tracking, and scheduled calendar events.
7. **Habits & Routines**: Daily habit check-ins with automatic streak tracking.
8. **Reminders & Alarms**: Reliable offline reminders scheduled with Android `AlarmManager`.
9. **Personal Finance**: Income & expense ledger, savings goals, net balance, and CSV export via Storage Access Framework.
10. **Health & Daily Routines**: Hydration tracker, mood & energy check-in, sleep logs, and exercise logs.
11. **Files & Storage Manager**: Real internal storage breakdown (`StatFs`), app cache cleaner, and SAF folder browser.
12. **Photo & Video Gallery**: Local `MediaStore` photo browser with Coil thumbnails and full-screen preview.
13. **Privacy & Encrypted Vault**: PIN + Biometric (`BiometricPrompt`) protected vault using Android Keystore AES-256-GCM encryption.
14. **Utility Toolbox**: Expression calculator, unit converter, stopwatch with laps, and offline cryptographic password generator.
15. **Study & Career**: Subject/topic mastery tracker and job application pipeline.
16. **Notes & Knowledge**: Searchable, pinnable notes, journal entries, and checklists.
17. **Travel Utilities**: Offline trip planner with packing lists and itinerary notes.
18. **Local Sharing, Device Info, Smart Automation & Achievements**: System share sheet export, real RAM/Battery/Storage diagnostics, event-driven trigger-action routines, and gamified achievements.
19. **Insights & You**: Local analytics charts, Light/Dark/System/AMOLED themes, Battery Optimization mode, permission controls, and JSON / AES-256 encrypted backup & restore.

---

## Technology Stack

- **Language**: Kotlin 2.0.21
- **UI**: Jetpack Compose + Material 3 (*Optimistic Minimalism* semantic color system)
- **Architecture**: Multi-module Clean Architecture + MVVM
- **Async**: Kotlin Coroutines & Flow
- **Persistence**: Room (27 entities, indexed tables) + Jetpack DataStore Preferences
- **DI**: Hilt + Hilt WorkManager
- **Security**: Android Keystore (AES-256-GCM), PBKDF2-HMAC-SHA256 backup encryption, BiometricPrompt
- **Media**: Coil + MediaStore + Storage Access Framework (SAF)
- **CI/CD**: GitHub Actions (`android-ci.yml`, `build-apk.yml`, `release.yml`)

---

## Repository Structure

```text
PRESENT-PLUS/
├── .github/workflows/
│   ├── android-ci.yml
│   ├── build-apk.yml
│   └── release.yml
├── app/                     # Application shell, Navigation, CreateSheet, You, Onboarding
├── core/
│   ├── common/              # Dispatchers, DateTimeUtils, Formatters
│   ├── database/            # Room database, 27 entities, 5 DAOs
│   ├── datastore/           # User & dashboard preferences
│   ├── designsystem/        # Optimistic Minimalism theme, colors, motion, components
│   ├── notifications/       # Notification channels & AlarmManager scheduler
│   └── security/            # Keystore AES-GCM, PBKDF2 backup crypto, BiometricHelper
├── domain/                  # Serializable domain models & repository interfaces
├── data/                    # Repository implementations & Hilt bindings
└── feature/                 # 21 isolated feature modules
```

---

## Build & Installation Instructions

### Prerequisites
- JDK 21
- Android SDK Platform 35 & Build-Tools 35.0.0

### Build Debug APK
```bash
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### Run Unit Tests
```bash
./gradlew testDebugUnitTest
```

### Install on Samsung Galaxy A36 5G
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## GitHub Actions & Release Instructions

1. **CI (`android-ci.yml`)**: Runs on every push and pull request to `main` — validates Gradle, compiles debug APK, and runs unit tests.
2. **Debug APK (`build-apk.yml`)**: Builds and uploads `PRESENT-PLUS-debug.apk` artifact on `main` pushes or manual dispatch.
3. **Signed Release (`release.yml`)**: Triggered by version tags (`v*`, e.g., `v1.0.0`). Configure these GitHub Repository Secrets:
   - `ANDROID_KEYSTORE_BASE64`
   - `ANDROID_STORE_PASSWORD`
   - `ANDROID_KEY_ALIAS`
   - `ANDROID_KEY_PASSWORD`

---

## Offline Architecture & Privacy Policy

- **Zero Network Permissions**: `INTERNET` permission is intentionally omitted from `AndroidManifest.xml`.
- **On-Device Storage**: All 27 Room tables and DataStore preferences remain strictly on your device.
- **Permission-on-Demand**: Usage Access, Media, Exact Alarms, and Biometrics are only requested when you open the corresponding feature—never during onboarding.
- **Backups**: Exported via Android's Storage Access Framework in plain JSON, CSV (finance), or passphrase-encrypted AES-256-GCM format.

---

## In-App Update Center & Version Management

- **Location**: `You → About PRESENT+ → Update Center & Version History`
- **Offline-First**: Zero mandatory network calls; update checks only run when explicitly requested or when optional 24h scheduled checks are enabled. Last release metadata is cached locally.
- **Channels**: `Stable` (default), `Beta`, and `Development` (with explicit confirmation).
- **Integrity**: Downloaded APKs are verified against the release's **SHA-256** checksum before invoking Android's official `FileProvider` package installer. Existing local data and Room databases are preserved across updates.

---

## Development Roadmap

### Completed (v1.0.0)
- Multi-module Clean Architecture + MVVM (30 Gradle modules)
- Optimistic Minimalism Light / Dark / AMOLED themes
- 27 Room entities & DAOs, DataStore preferences, Keystore AES-256-GCM Vault
- All 18+ offline feature modules + In-App Update Center + GitHub Actions CI/CD

### Planned
- Room schema migration tests (`MigrationTestHelper`) for v2+
- Optional AccessibilityService companion for strict system-level app blocking
- Home screen AppWidget for daily progress & quick water logging
- Additional unit & Compose UI instrumentation tests across feature modules

