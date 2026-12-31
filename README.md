# Ember TV — Launcher & Web Remote

**Ember TV** (`com.serban.hearthlauncher` v1.0.0) is a calm, zero-ad, 60fps Android TV home launcher designed for **Chromecast with Google TV** — paired with **Ember Remote** (`web-remote/`), a local browser companion for live screen preview, remote control, and two-way dashboard sync.

It replaces the ad-heavy stock Google TV home screen with a warm editorial dashboard inspired by Apple TV's spatial focus elevation and Anthropic's calm typography, built with native Android Views (`RecyclerView` + `ViewPropertyAnimator` + bundled **Source Serif 4** and **Manrope** fonts).

---

## Features

### Ember TV Launcher (`app/`)
- **Unified Living-Room Dashboard:** Stacks a dynamic Hero Spotlight, focusable Weather module, **Continue Watching** rail, **Upcoming Shows** rail, and a 4-column **Your Apps** grid under a persistent ambient top bar (date, app count, Wi-Fi status, Bluetooth & System shortcuts, temperature, and tabular serif clock).
- **Local Weather & 4-Day Forecast:** Powered by Open-Meteo with WMO weather icons, feels-like temperature, wind speed, automatic HTTPS IP geolocation, and custom city search directly on TV (30-minute cache).
- **Cross-App Continue Watching:** Aggregates `MediaSession` history (via `HearthMediaListener`), Android TV Watch Next entries when available, and fresh last-screen snapshots. Shows Terracotta progress bars, live-playing indicators, and resumes via deep link, YouTube/SmartTube video ID, active `sessionActivity` PendingIntent, or stack-preserving launch. Automatically clears entries with less than **3 minutes** remaining by default (configurable from `0` = Off up to `60` min via the **Auto-clear** pill on TV, **System → Continue Watching**, or the Web Remote Dashboard).
- **Upcoming Shows Tracker:** Combines **Auto + My Shows**, **My Shows Only**, and **Auto Only** modes using TVMaze schedules, auto-discovered shows from watch history, and pinned series searchable by name or from a Trending browser.
- **3-Tier Cinematic Backdrops:**
  - *Tier 0:* Real last-screen snapshots via Android 11+ `AccessibilityService.takeScreenshot()` (blank/DRM frames automatically filtered out).
  - *Tier 1:* Live artwork and titles captured from `MediaSession`.
  - *Tier 2:* Auto-updating trending backdrops from Stremio's Cinemeta catalog (6-hour TTL).
  - Toggleable between **Cinema** and **Minimal** in **System → Backdrops**.
- **Two Card Styles:** Switch between **Soft Banners** (pre-rounded 16:9 banners with gentle unfocused dimming) and **Dark Editorial** (warm stone cards with centered app icons).
- **App Organization:** Pin/unpin apps, reorder within pinned or unpinned sections (**Move left** / **Move right**), hide apps from Home, and restore them from **System → Hidden Apps**.

### Ember Remote (`web-remote/`)
- **Live Screen Preview:** Low-latency H.264 stream (WebCodecs with JMuxer MSE fallback) or Snapshot polling via ADB, with click-to-tap and drag-to-swipe directly on the video canvas.
- **Dual Control Path:** Supports **Android TV Remote v2** (with pairing code modal) and **ADB keyevents** fallback.
- **PC Keyboard Mode:** Toggle with the **Keyboard** button or press `K` to navigate with Arrows, Enter, Esc/Backspace, Space, `H`, `M`, `+`/`-`.
- **Tools & 2-Way Dashboard Sync:** Launch/force-stop installed apps, type text or open URLs on the TV, inspect system stats, and manage Weather city, tracked TV shows, and one-click **Resume on TV** from your browser.

---

## Requirements

- **TV Device:** Chromecast with Google TV (4K / HD) or Android TV 8.0+ (API 26+). *Android 11+ (API 30+) is required for Tier-0 last-screen resume snapshots.*
- **ADB (`platform-tools`):** Installed on your computer and accessible on `PATH` (or via Android Studio SDK / `local.properties`).
- **To build the APK from source:** JDK 17+ (or Android Studio JBR) and Android SDK 34.
- **For Ember Remote (optional):** Node.js 18+.

---

## Installation

### 1. Enable Developer Options & Wireless Debugging on Chromecast
1. On your TV, go to **Settings → System → About**.
2. Click **Android TV OS build** 7 times until Developer options are enabled.
3. Go to **Settings → System → Developer options**.
4. Enable **Wireless debugging** (or **USB debugging** on older Android TV builds).

### 2. Connect via ADB
Open a terminal on your computer (same Wi-Fi network as the TV):

```bash
# First-time wireless pairing (use the IP, pairing port, and 6-digit code shown on TV)
adb pair <TV_IP>:<PAIR_PORT>

# Connect (use the connection port shown under Wireless debugging, or 5555 for TCP/IP)
adb connect <TV_IP>:<CONNECT_PORT>
```

Verify the TV appears as `device`:

```bash
adb devices
```

### 3. Install Ember TV

#### Option A: Install a prebuilt APK
```bash
adb install -r ember-tv-v1.0.0.apk
```

#### Option B: Build from source
Ensure `ANDROID_HOME` is set (or `local.properties` points to your Android SDK):

```powershell
# Windows (PowerShell)
.\gradlew.bat assembleRelease
adb install -r app\build\outputs\apk\release\app-release.apk
```

```bash
# macOS / Linux
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

*(Note: Release builds are currently signed with the local debug keystore for convenient sideloading. For store or multi-developer distribution, configure a dedicated release keystore in `app/build.gradle.kts`.)*

### 4. Grant Optional Dashboard Permissions
Ember TV works as an app launcher immediately, and unlocks richer features with these optional grants:

```bash
# Live Media & Continue Watching (NotificationListenerService)
adb shell cmd notification allow_listener com.serban.hearthlauncher/com.serban.hearthlauncher.data.HearthMediaListener

# Active App Detection (UsageStatsManager)
adb shell appops set com.serban.hearthlauncher GET_USAGE_STATS allow
```

For **Tier-0 Last-Screen Resume Previews** (Android 11+):
- On your TV, go to **Settings → System → Accessibility → Ember TV** and enable the service.

### 5. Set Ember TV as Default Home Launcher (Optional)
Press the Home button on your remote and choose **Ember TV** if prompted. To fully replace the stock Google TV Home launcher so Home always opens Ember TV:

```bash
adb shell pm disable-user --user 0 com.google.android.apps.tv.launcherx
adb shell pm disable-user --user 0 com.google.android.tungsten.setupwraith
```

**Alternative (keep stock launcher enabled):** Install **Button Mapper** on your TV and remap the Home button to launch Ember TV.

*(Optional)* Pre-compile AOT for maximum 60fps smoothness:

```bash
adb shell cmd package compile -m speed -f com.serban.hearthlauncher
```

### 6. Reverting to Stock Google TV Home / Uninstalling

> **Important:** Always re-enable the stock Google TV launcher **before** uninstalling Ember TV so your TV is not left without a home screen.

```bash
adb shell pm enable com.google.android.apps.tv.launcherx
adb shell pm enable com.google.android.tungsten.setupwraith
adb uninstall com.serban.hearthlauncher
```

---

## Ember Remote (`web-remote/`) Setup

```bash
cd web-remote
npm install
npm start
```

On Windows, you can also double-click `web-remote/start-remote.cmd` after running `npm install`.

Then open `http://localhost:3847` (or the printed LAN URL from a phone/tablet on your Wi-Fi).

### Environment Variables
| Variable | Default | Description |
| --- | --- | --- |
| `PORT` | `3847` | HTTP/WebSocket server port |
| `HOST` | `0.0.0.0` | Bind address (set to `127.0.0.1` for localhost-only access) |
| `ADB_PATH` | Auto-detected | Explicit path to the `adb` / `adb.exe` binary |

Runtime data (`web-remote/data/config.json`, `remote-cert.json`, `dashboard.json`) is created automatically and ignored by Git.

### Running Tests
```bash
cd web-remote
npm test
```

---

## TV Remote Controls Reference

| Input | Action |
| --- | --- |
| **D-Pad** | Navigate between Weather, Continue Watching, Upcoming Shows, and Your Apps |
| **OK** | Launch app, resume media, open weather forecast, or inspect upcoming episode |
| **Hold OK** | Context menu (Open, Move left/right, Pin/Unpin, Hide, App info, Track/Remove media) |
| **Back** | Dismiss open dialog or modal |
| **Home** | Return to Ember TV Home |

---

## Repository Structure

```text
app/                Native Android TV launcher (Kotlin, Android Views, R8 release)
gradle/             Gradle wrapper configuration (8.11.1)
web-remote/         Node.js + Express + WebSocket companion remote & dashboard sync
  public/           Frontend UI (vanilla JS, bundled Source Serif 4 & Manrope fonts)
  server/           Android TV Remote v2, ADB client, H.264 parser, TVMaze sync
  test/             Node built-in unit tests
DESIGN.md           Design tokens, typography, and rendering architecture
```
