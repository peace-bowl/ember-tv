# Design System — Hearth TV Launcher (v3.3)

Built visual system for **Hearth** (`com.serban.hearthlauncher`), a native Android Views (`RecyclerView` + `GridLayoutManager` + `ViewPropertyAnimator`) home launcher for Chromecast with Google TV 4K (Android 14, landscape 16:9).

## Aesthetic Direction

Fuses **Apple TV's spatial focus elevation and ambient backdrop wash** with **Anthropic's warm editorial restraint**: calm dark warm charcoal surfaces, bundled **Source Serif 4** display voice with tabular clock numerals, **Manrope** UI sans, quiet 1dp hairlines, soft-dimmed unfocused banners, and zero ad chrome or recommendation feeds.

## Color Tokens (`MainActivity.kt` & `res/drawable/`)

| Role | Token | Hex / Value | Usage |
| --- | --- | --- | --- |
| Ground | `WarmInk` | `#141312` | Full-bleed living-room background canvas |
| Surface | `StoneSurface` | `#1E1C1A` | Unfocused tile base surface |
| Elevated Surface | `StoneElevated` | `#282522` | Top ambient pill cluster (`86%` alpha) and modal rows |
| Modal Surface | `StoneModal` | `#1B1917` | Context menu and Hidden Apps dialogs |
| Primary Ink | `Alabaster` | `#F5F1EA` | Spotlight headline, clock, focus ring, focused pill fill |
| Secondary Ink | `WarmMuted` | `#A8A29A` | Date, captions, unfocused tile labels, icons |
| Tertiary Ink | `WarmSubtle` | `#7D7770` | App count and package name metadata |
| Border | `Hairline` | `#1AFAF6F0` | Quiet `1.dp` card and pill outline |
| Strong Border | `HairlineStrong` | `#33FAF6F0` | Modal outline and pill divider |
| Accent | `Terracotta` | `#D97757` | Brand dot, pinned indicator, ambient fallback wash |
| Scrim | `Scrim` | `#C20E0D0C` | Modal backdrop overlay |

### Dynamic Ambient Wash
- Extracts a muted accent color from each app's banner (or icon) via AndroidX `Palette`, clamped to HSL saturation `0.18..0.48` and lightness `0.32..0.56`.
- Renders a top-center radial gradient at `16%` alpha fading to transparent, tinted via `PorterDuff.Mode.SRC_IN` with an `80ms` debounce.

## Typography (`res/font/`)

- **Display / Spotlight:** `@font/source_serif_regular` (`Source Serif 4`), `40.sp`, `-0.02em` tracking, `Alabaster`.
- **Clock:** `@font/source_serif_regular`, `23.sp`, `-0.015em` tracking, `fontFeatureSettings="tnum"`.
- **Modal Title:** `@font/source_serif_regular`, `26.sp`, `-0.015em` tracking.
- **UI Labels:** `@font/manrope_medium` & `@font/manrope_semibold` (`Manrope`), `13.sp–14.sp` for crisp legibility at 10-foot viewing distance.

## Top Pill & Modals

- **Top Ambient Pill:** Wi-Fi dot + icon, 1-click **Bluetooth** button, **System** button, divider, live local weather temperature (`WeatherRepository`, 30-min cache via Open-Meteo), and tabular serif clock.
- **System Modal:** Displays live `/data` free storage and available RAM (`2.0 GB free · 698 MB RAM free`), **Android TV Settings**, **Bluetooth & Remotes**, **Card Style** toggle (**Soft Banners** / **Dark Editorial**), and **Hidden Apps (N)**.
- **Hold-OK Context Menu:** **Open**, **Move left**, **Move right**, **Pin to top / Unpin**, **Hide from Home**, and **App info**.

## Cinematic Backdrops & Active-App Resume Previews (v3.3)

- **Tier 0 — Real Last Screen (`HearthSnapshotService.kt`):** Uses Android 11+'s official `AccessibilityService.takeScreenshot()` (`TYPE_WINDOW_STATE_CHANGED` only, debounced `1800ms`, throttled `5s/pkg`, running alongside Button Mapper). Converts `HardwareBuffer` to `960×540` JPEG, rejects blank/DRM-blackout frames (mean luma `< 12`), and displays **`Active · Resume last screen`** (or `Resume · <live title>`) for apps active within the last 20 minutes.
- **Tier 1 — Live App Capture (`HearthMediaListener.kt`):** A `NotificationListenerService` subscribes to `MediaSessionManager` across Netflix, Stremio, Plex, SmartTube, DIGI TV, and other media apps to capture real titles and artwork (`Now Playing · <title>` / `Last Watched · <title>`).
- **Tier 2 — Auto-Updating Catalog Fallback (`BackdropRepository.kt`):** If an app is idle or DRM-protected without session artwork, Hearth falls back to trending 16:9 movie/series backdrops from Stremio's public **Cinemeta** API (6-hour refresh TTL).
- **Dual-layer crossfade:** `backdropImageA` / `backdropImageB` (`match_parent`, `centerCrop`) crossfade in `220ms` (debounced `120ms`) under a full-screen dual-gradient scrim (`bg_backdrop_scrim.xml`, vertical fade into solid `#141312` + soft left vignette for headline legibility). Toggleable via **System → Backdrops: Cinema / Minimal**.

## Performance & Card Rendering Pipeline

- **Pre-rounded banners (`384×216`):** Rounded once on `Dispatchers.IO` via `BitmapShader` so `AspectRatioFrameLayout` needs zero per-frame `clipToOutline` stencil clipping.
- **Soft-dim scrim (`#38141312`):** Tames harsh white banners when unfocused (`alpha = 1f`) and clears cleanly on focus (`alpha = 0f`).
- **Dark Editorial mode:** Optional toggle in System modal that renders every app as a warm stone gradient card with its centered icon.
- **Debounced ambient glow:** Pre-rendered `128×72` radial gradient bitmap tinted via `PorterDuff.Mode.SRC_IN` with an `80ms` debounce during rapid D-pad navigation.
- **Measured hardware performance (`dumpsys gfxinfo`):** `389 KB` R8 release APK, `495 ms` cold launch, `0` missed Vsyncs, `5.00%` legacy janky frames, `16 ms` median / `25 ms` p99 GPU time.

## Layout & Overscan Rhythm (`res/layout/activity_main.xml`)

- **Safe Area:** `48.dp` horizontal, `24.dp` vertical padding on 16:9 landscape TV displays.
- **Top Ambient Bar:** Left-aligned brand + date + app count separated by quiet dot markers; right-aligned glass-like pill cluster (Wi-Fi status dot + icon, optional Hidden Apps pill, focusable Settings button, `1.dp` divider, live serif clock).
- **Hero Spotlight:** `82.dp` height, displays the currently focused app's name and concise remote action hint (`Pinned · Press OK to open · Hold OK for options`).
- **App Grid:** 4 columns, `16:9` aspect-ratio tiles (`RoundedCornerShape(16.dp)`), `20.dp` horizontal spacing, `16.dp` vertical row spacing, `6.dp` card-to-label gap. Fits two complete rows plus labels above the fold with a subtle peek of Row 3.

## Focus & Motion

- **App Tile Focus (`AppGridAdapter.kt`):** `ViewPropertyAnimator` scale to `1.05f` (`90ms`, `DecelerateInterpolator`), `2.dp` `Alabaster` focus border, and dim overlay fade-out (`alpha = 0f`).
- **Spotlight Transition:** Instant update paired with `120ms`-debounced `220ms` dual-layer backdrop crossfade.
- **Top Pill & Modal Row Focus:** High-contrast inverted pill fill (`Alabaster` background with `WarmInk` foreground).
## Banner vs. Icon-Only Cards

- **Banner vs. Icon-Only Cards:** Banner apps render edge-to-edge pre-rounded at `384×216`; icon-only apps sit inside a vertical warm gradient tinted `24% → 8%` with the app's muted accent color so every tile feels cohesive.

## Unified Living-Room Dashboard (v1.0)

- **Scrollable Home (`NestedScrollView`):** Stacks the Editorial Hero + focusable Weather module, **Continue Watching** horizontal rail, **Upcoming Shows** horizontal rail, and the 4-column **Your Apps** grid beneath the persistent ambient top bar.
- **Weather Module (`WeatherRepository.kt`):** Open-Meteo current conditions, feels-like, wind speed, WMO vector icons (`ic_weather_*.xml`), and a 3-day outlook. Pressing OK opens the 4-day forecast modal with refresh and custom city search (or automatic IP geolocation).
- **Continue Watching (`MediaHistoryRepository.kt`):** Aggregates cross-app `MediaSession` history (via `HearthMediaListener`), optional Android TV `watch_next_program` rows, and fresh `HearthSnapshotService` screenshots. Renders 16:9 cards with app/live-playing badges and `3dp` Terracotta progress bars. Selecting resumes via `intent:` URI, YouTube/SmartTube video ID deep link, media URI, active `sessionActivity` PendingIntent, or stack-preserving `FLAG_ACTIVITY_REORDER_TO_FRONT`.
- **Upcoming Shows (`UpcomingShowsRepository.kt`):** Supports `Auto + My Shows`, `My Shows Only`, and `Auto Only`. Combines TVMaze schedule picks, auto-discovered series from watch history, and user-pinned shows (searchable on TV or via Trending browser). Imminent (`Today`/`Tomorrow`) episodes use Terracotta pills; tracked shows display a quiet Terracotta star.
- **Web Remote Companion (`web-remote/`):** Adds a **Dashboard** tab syncing `dashboard_state.json` and `remote_config.json` over ADB (`DashboardSyncManager.kt` + `HearthSyncReceiver.kt`) to manage upcoming shows, weather city, and 1-click **Resume on TV** from any browser.
