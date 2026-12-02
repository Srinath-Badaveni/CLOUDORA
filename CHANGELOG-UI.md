# Cloudora UI Redesign — Changelog & Design System Guide

## 1. Design System Tokens ("Ink Violet + Aurora")

| Token | Dark Theme | Light Theme | Usage |
| :--- | :--- | :--- | :--- |
| `bg` | `#0C0A14` | `#F7F6FD` | Root canvas background |
| `surface` | `#14111F` | `#FFFFFF` | Cards, navigation rail/bar, sheets, top bar |
| `surface-2` | `#1C1830` | `#EEEBFA` | Inputs, pills, segmented controls, secondary buttons |
| `surface-3` | `#251F3D` | `#E4DFF7` | Hover, pressed, and selected states |
| `border` | `#2E2750` | `#DDD8F2` | 1px hairline borders |
| `accent` | `#7C6CFF` | `#5B4BEA` | Primary interactive brand accent, active indicators |
| `accent-2` | `#22D3EE` | `#0891B2` | Highlights, progress accents, links |
| `accent-grad` | `135deg, #7C6CFF -> #22D3EE` | `135deg, #5B4BEA -> #0891B2` | Primary FAB/CTAs, storage rings, progress bars only |
| `text` | `#F4F2FF` | `#17142B` | Primary text |
| `muted` | `#9A94B8` | `#5E5980` | Secondary labels & metadata (>= 4.5:1 on surface) |
| `ok` | `#34D399` | `#059669` | Online / writable / verified states |
| `warn` | `#FBBF24` | `#B45309` | Stale / permission-required banners |
| `danger` | `#FB7185` | `#E11D48` | Offline / error / destructive actions |

### Shape, Typography & Spacing
- **Radii:** `20px / 20dp` for cards & sheets, `14px / 14dp` for buttons & inputs, `999px / 999dp` pill for chips & segmented controls.
- **Typography:** `Inter` on Web (with system fallback), system sans-serif on Android; scale `12 / 14 / 16 / 20 / 28`, weights `400 / 500 / 600`, tabular numbers (`tabular-nums` / `tnum`) for byte sizes, percentages, and transfer speeds.
- **Spacing & Motion:** 4pt spacing grid; `150–220ms` ease-out transitions with reduced-motion support.

### How to Tweak the Accent Color in One Place
- **Web:** Edit `--accent`, `--accent-hover`, and `--accent-2` in `frontend/src/index.css` (and mirror in `frontend/src/tokens.ts` for meta `theme-color` / JS references).
- **Cloudora Client (Android):** Edit `AccentDark`, `AccentLight`, `Accent2Dark`, and `Accent2Light` in `android-client/app/src/main/java/com/cloudora/client/ui/theme/Color.kt`.
- **Cloudora Agent (Android):** Edit `AccentDark`, `AccentLight`, `Accent2Dark`, and `Accent2Light` in `android-agent/app/src/main/java/com/pocketcloud/agent/ui/theme/Color.kt`.

---

## 2. Changes Per App & Screen

### Web App (`frontend/`)
- **Shell & Navigation (`App.tsx`, `CommandPalette.tsx`):**
  - Replaced static 236px sidebar with a collapsible icon rail (`72px` collapsed / `248px` expanded) with glowing accent pill active states and Install App, Theme toggle, and Sign Out pinned to the bottom.
  - Added `Ctrl/Cmd + K` global Command Palette (`CommandPalette.tsx`) for tab jumping, recent file search, Upload, New Folder, and theme switching.
  - Added route-level `React.lazy` code splitting with skeleton fallbacks.
  - Redesigned mobile bottom nav (`Home`, `Files`, `Uploads`, `Shared`, `Profile`) with floating pill indicator and safe-area padding.
- **Sign-In (`AuthPage.tsx`):** Single card with Aurora gradient wordmark, 6-box 2FA OTP input (auto-focus + paste), full-width primary CTA, and theme toggle.
- **Dashboard (`DashboardPage.tsx`):** Device health card, radial `StorageRing` per volume (Internal / microSD), horizontal recent files strip, and active transfers card with gradient `ProgressBar`.
- **My Files (`FilesPage.tsx`):** Unified single-row toolbar (`SearchField` debounced 250ms, segmented Internal/SD & category controls, sort popover with Auto-retry toggle, Grid/List segmented toggle, Refresh, New Folder, Backup Folder, gradient Upload CTA). Toolbar morphs into a selection bar when items are checked. Added `VirtualList` windowing, memoized `FileCard` (4:3 lazy thumbnails, IntersectionObserver, video play overlay, hover-reveal actions) & `FileRow` (52px dense rows, sticky header), drag-and-drop overlay, skeleton loaders, empty states, and accessible `BottomSheet` forms replacing `prompt`/`confirm`/`alert`.
- **Transfers, Shares, Devices, Settings (`TransfersPage.tsx`, `SharesPage.tsx`, `DevicesPage.tsx`, `SettingsPage.tsx`):** Rebuilt using `Card`, `StatusPill`, `ProgressBar`, `EmptyState`, `BottomSheet` confirmations, `ToastProvider`, and System/Dark/Light theme switcher.
- **PWA (`index.html`, `manifest.webmanifest`, `offline.html`):** Updated `theme_color` and `background_color` to `#0C0A14` and redesigned offline shell.

### Cloudora Client Android (`android-client/`)
- **Theme & Components (`ui/theme/`, `ui/components/`):** Created `CloudoraTheme` (`dynamicColor = false`), `CloudoraPalette`, `CloudoraTypography`, `CloudoraShapes`, `CloudoraSpacing`, and reusable components (`CloudoraButton`, `CloudoraIconButton`, `CloudoraCard`, `StatusPill`, `CloudoraChip`, `SegmentedControl`, `SearchField`, `StorageRing`, `CloudoraProgressBar`, `EmptyState`, `ShimmerBox`, `CloudoraBottomSheet`, `FileGridCard`, `FileListRow`).
- **Sign-In (`NativeCloudScreens.kt`):** Single card with logo + gradient wordmark, 6-box OTP input with auto-focus, backspace navigation, and paste support, and `52.dp` gradient CTA.
- **Cloud Tab (`NativeCloudScreens.kt`, `ui/CloudViewModel.kt`):** Hoisted state into `CloudViewModel` with `collectAsStateWithLifecycle`; added Coil `ImageLoader` with memory + disk cache, 150ms crossfade, shimmer placeholder, and session cookie interceptor; added collapsing device header with `StorageRing`, sticky search & filter chips, scroll-shrinking `ExtendedFloatingActionButton`, long-press multi-select contextual bar, and file action `CloudoraBottomSheet`.
- **Auto-Backup (`MainActivity.kt`):** Redesigned into 3-step stepper cards (`1 Destination`, `2 Sources`, `3 Schedule & Run`) with `StatusPill`, 15-min switch explanation, and full-width `Backup Now` CTA.
- **Server (`MainActivity.kt`):** Grouped settings sections (`Server Connection`, `Appearance` System/Dark/Light toggle, `Downloads`, `App Updates`) plus `Sign Out` danger button.
- **App Update (`AppUpdateDialog.kt`):** Converted from `AlertDialog` to `ModalBottomSheet` (`CloudoraBottomSheet`) with version transition pills, collapsible release notes, and gradient download + SHA-256 verification progress.

### Cloudora Agent Android (`android-agent/`)
- **Theme & Components (`ui/theme/`, `ui/components/`):** Replaced default `darkColorScheme()` with `CloudoraTheme` and shared components matching Web and Client.
- **Pair (`Screens.kt`):** Rebuilt pairing card with logo + gradient wordmark, `52.dp` gradient CTA, and danger reset button.
- **Dash (`Screens.kt`):** Hero connection card with large status dot, heartbeat, tabular battery/temp metrics, and `StorageRing` cards for Internal and microSD.
- **Storage (`Screens.kt`):** `VolumeCard`s with `StorageRing` + SAF picker and redesigned Auto-Backup card.
- **Service (`Screens.kt`):** Prominent Start/Stop toggle button, MIUI reliability checklist with live ticks (pairing, service, battery optimization exemption) and single `Fix` button, Appearance theme selector, and App Updates card.
- **Transfers (`Screens.kt`):** Transfer cards with gradient `CloudoraProgressBar`, live speed + ETA calculation, SHA-256 snippet, Cancel action, and `EmptyState`.
- **App Update (`update/AppUpdateDialog.kt`):** Converted to `CloudoraBottomSheet` matching Cloudora Client.

---

## 3. New Files & Renames
- **No existing exported screen names or route props were broken.**
- **Web additions:** `frontend/src/tokens.ts`, `frontend/src/components/{Button,Chip,SearchField,Card,StorageRing,BottomSheet,EmptyState,Skeleton,Toast,FileCard,FileRow,VirtualList,CommandPalette}.tsx`.
- **Android Client additions:** `ui/theme/{Color,Type,Shape,Theme}.kt`, `ui/components/{CloudoraComponents,FileComponents}.kt`, `ui/CloudViewModel.kt`.
- **Android Agent additions:** `ui/theme/{Color,Type,Shape,Theme}.kt`, `ui/components/CloudoraComponents.kt`.
