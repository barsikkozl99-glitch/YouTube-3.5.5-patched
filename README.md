# YouTube 3.5.5 HoloStream (Android 4.x Phone & Tablet)

A fully revived **YouTube 3.5.5 (2012 Holo UI)** experience for classic Android phones and tablets — complete with **1080p playback**, **Live Streams (HLS)**, **real-time Live Chat & Viewer XP Leaderboard**, **commenting**, **Browse / Live categories**, **Account & Subscriptions**, **official video upload & deletion**, and automatic **English / Russian** localization.

Powered by a customized local on-device HTTP proxy based on **[YoutubeLocalProxy](https://github.com/Basket5125/YoutubeLocalProxy)** by **[Basket5125](https://github.com/Basket5125)**.

---

## Features / Возможности

- **Authentic 2012 Holo UI** — works on both **phones** (light Holo UI, tested on Nexus 4 / Android 4.4.4) and **tablets** (dark Holo 3D video wall, tested on Nexus 10 / Android 4.4.4).
- **Up to 1080p Hardware-Decoded Playback** — on-device MPEG-TS stream muxing (`v_itag=137` 1080p H.264 + `a_itag=140` AAC) via `HoloPoTokenV8`, `HoloTsMuxer`, and `HoloStreamProxy`.
- **Live Streams (HLS)** — active streams play natively in Android MediaPlayer with red **`● LIVE`** badges, proper VOD durations on ended streams, and non-blocking async player release (no Back-button freezes/ANRs).
- **Real-Time Live Chat & Viewer XP Leaderboard** — turns the Comments tab into **`● CHAT`** / **`● ЧАТ`** on live streams, polls messages live, highlights `[Owner]` / `[Mod]` / `★` / `[XP]` roles, shows chat restriction reasons (e.g. *Subscribers-only mode*), and includes a tappable **`★ Top XP`** bar + full top-50 leaderboard dialog.
- **Commenting & Live Chat Sending** — post VOD comments and live chat messages directly from YouTube 3.5.5 when signed in.
- **Browse & Live Events (`Обзор` / `Browse`)** — full 15-category GData feed (`/schemas/2007/categories.cat`) and working **Live** (`Прямой эфир`) feed with native `● LIVE` / `● ЭФИР` event badges and zero 404 errors.
- **Account, Subscriptions & Channel Avatars** — profile header, real channel names & avatars in Subscriptions (both phone and tablet), Favorites, Playlists, and My Videos.
- **Video Upload, Edit & Delete (YouTube Data API v3)** — optional OAuth 2.0 setup (Device Flow or Desktop loopback + LAN web UI at `http://<device-ip>:8080/resumable/setup`) to upload, edit, and permanently delete your videos right from YouTube 3.5.5.
- **Automatic EN / RU Localization** — switches automatically based on system language (`hl`/`gl` auto-detected on first run).

---

## Downloads & Installation / Установка

Download the latest APKs from **[Releases](https://github.com/barsikkozl99-glitch/YouTube-3.5.5-patched/releases/latest)**:

1. **Install the local proxy (required):**
   - `YouTubeProxy-0.61-HoloStream.apk` (`net.truehosting.ytproxy`)
2. **Install one of the YouTube 3.5.5 client APKs:**
   - **Recommended (No-Root / Side-by-Side):** `YouTube_3.5.5_Standalone_NoRoot.apk` (`com.holo.youtube35`) — installs alongside any stock YouTube app without root.
   - **Classic Package Name:** `YouTube_3.5.5_LocalProxy.apk` (`com.google.android.youtube`) — use if your device has no stock YouTube app (or you removed it with root).
3. **Launch & Sign In:**
   - Open **YouTube Proxy**, turn on **Proxy enabled** (and optionally sign in to your Google account inside **Settings** for subscriptions, commenting, and chat).
   - Open **YouTube 3.5.5** and enjoy!

> **Note for Android 14+:** Modern Android blocks low `targetSdk` APKs from normal installation. Install using `adb install --bypass-low-target-sdk-block <apk>` or Shizuku / InstallWithOptions.
>
> **Safety tip:** As with any unofficial YouTube client using session cookies, we recommend testing with a **secondary (alt) Google account** first. Everything runs strictly **locally on your device** (`127.0.0.1:8080`) with no third-party servers.

### Optional: Video Upload Setup (YouTube Data API v3)
Only needed if you want to use the **Upload** button inside YouTube 3.5.5:
1. Open [console.cloud.google.com](https://console.cloud.google.com), create a free project, and enable **YouTube Data API v3**.
2. Under **Google Auth Platform → Audience** (External), add your Gmail under **Test users**.
3. Create an **OAuth Client ID** (*TVs and Limited Input devices* recommended, or *Desktop app*).
4. In **YouTube Proxy → Settings → Data** (or from your PC browser via `http://<device-ip>:8080/resumable/setup`), paste your Client ID & Secret and sign in via `google.com/device`.

---

## Repository Structure / Структура исходников

- `proxy-src/` — Java sources (`Holo*.java`) added on top of `YoutubeLocalProxy` (1080p PO Token / muxing, Live HLS, Live Chat & XP leaderboard, Commenting, Categories & Live Events, Channel/Avatar helpers, OAuth Data API v3 Upload & Delete, Settings UI) plus minimal compile stubs.
- `client-src/` — `HoloStreamUi.java` added to YouTube 3.5.5 (duration/LIVE badges, phone & tablet dark/light chat theme, live chat polling, XP leaderboard bar & dialog, async MediaPlayer release, KitKat SAF upload URI resolver) plus minimal compile stubs.
- `docs/PATCHES.md` — Technical notes on smali hooks and how to compile & integrate these modules.
- `config.json` — Clean default proxy configuration (`"hl": "auto"`, `"gl": "auto"`).

---

## Credits & License / Благодарности и лицензия

- Huge thanks to **[Basket5125](https://github.com/Basket5125)** for creating **[YoutubeLocalProxy](https://github.com/Basket5125/YoutubeLocalProxy)** (MIT License), which serves as the core local proxy foundation of this project!
- Огромное спасибо **[Basket5125](https://github.com/Basket5125)** за проект **[YoutubeLocalProxy](https://github.com/Basket5125/YoutubeLocalProxy)** (лицензия MIT), на базе которого построен локальный прокси в этой сборке!
- Custom HoloStream modules in `proxy-src/` and `client-src/` are released under the **MIT License** (see [LICENSE](LICENSE)).
- - Co-developed with **Antigravity (Google DeepMind AI Assistant)**.
- YouTube 3.5.5 is © Google LLC; this repository contains only custom open-source Java extensions and documentation, not proprietary Google source code.
