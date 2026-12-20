# HoloStream Technical Patch Notes

This document summarizes how the custom Java modules in `proxy-src/` and `client-src/` hook into **YoutubeLocalProxy** (by Basket5125) and **YouTube 3.5.5** (ARM/Dalvik APK).

## 1. Proxy Modules (`proxy-src/com/viitube/proxy/`)

| Module | Responsibility | Hook Point in `YoutubeLocalProxy` |
|---|---|---|
| `HoloPoTokenV8.java` + `HoloJsSolver.java` | BotGuard / TV_DOWNGRADED / ANDROID_VR stream extraction + n-param / signature solving for 1080p pairs (`v_itag=137 + a_itag=140`) | `PlaybackEndpoint` / `PlayerLookup` |
| `HoloTsMuxer.java` + `HoloStreamProxy.java` | Real-time on-device MP4->MPEG-TS muxing for Android 4.x `MediaPlayer` (`1080p` hardware H.264 + AAC) | `ProxyServer` (`/proxy/mux/...`) |
| `HoloHlsProxy.java` | Live stream HLS playlist/segment proxy + accurate live/upcoming/offline/VOD duration tagging | `ProxyServer` (`/proxy/icon/hls_...`), `InnertubeEndpoint` |
| `HoloLiveChat.java` | Live chat HTML/InnerTube bootstrap, 4s incremental polling, `[Owner]`/`[Mod]`/`★` badges, Viewer XP Leaderboard extraction, live chat `send_message`, and restriction reason (`liveChatRestrictedParticipationRenderer`) | `ProxyServer` (`/proxy/icon/chat_<id>.json`), `InnertubeEndpoint` (comments), `HoloCommentPoster` |
| `HoloCommentPoster.java` | Signed-in VOD comment posting via InnerTube `next` -> `createCommentParams` -> `comment/create_comment` | `InnertubeEndpoint` (`POST /feeds/api/videos/*/comments`) |
| `HoloCategoriesEndpoint.java` | GData 2.0 `/schemas/2007/categories.cat` (`<app:categories>`), GData `inline=true` `LiveEvent` wrapper (`<yt:status>active</yt:status>`, `yt:format='28'`), plus automatic EN/RU locale & `Config` auto-locale helper | `ProxyServer` (`/schemas/2007/categories.cat`, `/feeds/api/charts/live/events/*`), `LiveEventsEndpoint`, `Config.<init>` |
| `HoloChannelHelper.java` + `HoloAvatarProxy.java` | Channel metadata / subscriber count parsing & local avatar image proxy (`http://127.0.0.1:8080/proxy/icon/...`) | `GDataAccountEndpoint`, `ChannelEndpoint`, `ProxyServer` |
| `HoloUploader.java` + `HoloOAuthUploadUi.java` | GData Resumable Upload v2 -> official YouTube Data API v3 resumable upload (`256 KB` aligned streaming chunks), video metadata edit (`PUT`), dual-engine video deletion (`DELETE` via Data API v3 + Studio/Web InnerTube fallback), `<link rel='edit'/>` injection in `uploads`, LAN web setup (`/resumable/setup`), and native Settings -> Data OAuth UI | `ProxyServer.serve` (`HoloUploader.matches` / `handle`), `GDataAccountEndpoint` & `ChannelEndpoint` (`enrichUploadsFeed`), `SettingsActivity` (`HoloOAuthUploadUi.appendSettings`) |

## 2. Client Module (`client-src/com/google/android/youtube/app/ui/HoloStreamUi.java`)

Hooked into both `com.google.android.youtube` (classic) and `com.holo.youtube35` (No-Root standalone clone):

- **Duration / Live Status Badges (`bindDuration`)**: replaces `0` with red-dot **`● LIVE`**, `-1` with **`UPCOMING` / `АНОНС`**, `<= -2` with **`OFFLINE` / `ОФЛАЙН`**.
- **Adaptive Tablet Dark / Phone Light Styling (`styleCommentAuthor`, `ensureXpBar`, `updateXpBar`)**: automatically detects `smallestScreenWidthDp >= 600` to style chat roles (`[Owner]`/`[Автор]`, `[Mod]`/`[Мод]`, `★`, `[XP]`) and the XP Leaderboard bar cleanly on both dark tablet UI and light phone UI.
- **Live Chat Tab & Polling (`updateWatchTab`, `updatePhoneWatchTab`, `onCommentsVideoChanged`)**: dynamically switches the Comments tab to **`● CHAT`** / **`● ЧАТ`**, polls `http://127.0.0.1:8080/proxy/icon/chat_<id>.json`, updates the input hint with YouTube's restriction reason when `canSend=false`, and opens the interactive **`★ Live XP Leaderboard`** dialog on tap.
- **Non-blocking MediaPlayer Release (`releaseMediaPlayerAsync`)**: releases `MediaPlayer` off the main thread so exiting live HLS streams never stalls or triggers ANRs on KitKat `mediaserver`.
- **KitKat SAF Upload URI Resolver (`resolveUploadUri`)**: converts Android 4.4 `content://com.android.providers.media.documents/document/video:*` URIs into `MediaStore.Video` URIs so YouTube 3.5.5's built-in Upload flow accepts files picked from KitKat's DocumentsUI.
- **Phone Subscriptions Name Resolution**: in phone adapter `app/a/a.smali` and `ChannelActivity.smali`, resolves raw `UC...` IDs via `core/converter/http/by;->b` (matching tablet `app/a/s.smali`).

## 3. Compiling Java -> Smali (Android 4.x / Dalvik)

Because Dalvik `dx` requires Java 7 bytecode (class file version `51`, `0x33`), compile with JDK `--release 8` and downgrade byte `[7]` of compiled `.class` files from `52` to `51` before running `dx` and `baksmali`:

```powershell
javac -encoding UTF-8 --release 8 -cp android-23.jar -sourcepath proxy-src -d build/cls proxy-src/com/viitube/proxy/Holo*.java
# Keep only Holo*.class (remove stubs), patch class byte[7] 52 -> 51
java -jar dx.jar --dex --output=build/classes.dex build/cls
java -jar baksmali.jar d build/classes.dex -o build/smali
```

Rebuild APKs with `apktool b`, sign with `jarsigner` (`SHA256withRSA`), and align with `zipalign -f 4`.
