# Changelog

All notable changes to **PRESENT+** will be documented in this file.

The format is based on Semantic Versioning (`MAJOR.MINOR.PATCH`).

## [1.0.0] - 2026-12-28

### Added
- Initial production architecture of **PRESENT+** (*Make Every Day Count.*) across 30 Gradle modules.
- **Optimistic Minimalism** Material 3 design system with Light, Dark, System, and AMOLED black themes.
- 27-entity Room database (`PresentDatabase` v1) + Jetpack DataStore preferences.
- All 18+ offline-first feature modules: Home, Explore, Unified Create, Insights, You, Digital Wellbeing, Focus & App Blocker, Planner & Tasks, Habits, Reminders & Alarms, Personal Finance, Health & Routines, Files & Storage, Photo & Video Gallery, Encrypted Vault (Android Keystore AES-256-GCM + Biometrics), Utility Toolbox, Study & Career, Notes & Knowledge, Travel, Local Sharing, Device Info, Smart Routines, and Achievements.
- **In-App Update Center** (`You → About PRESENT+ → Update Center`) with GitHub Releases integration, Release Channels (Stable / Beta / Development), SHA-256 checksum verification, official Android APK installer flow, and configurable update notifications.
- GitHub Actions CI/CD workflows (`android-ci.yml`, `build-apk.yml`, `release.yml`) with automated signing verification, `.sha256` checksums, and `release-manifest.json`.
