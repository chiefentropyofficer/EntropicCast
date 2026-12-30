# EntropicCast

Rootless, pure-Kotlin wireless display casting for Android (API 30–36, targeting 36).

> Find a wireless display, work out how to talk to it, and put a live, responsive picture on it. No root, no borrowed libraries, and no waiting a third of a second for the cursor to catch up.

## Ecosystem

EntropicCast is part of the Entropic suite:

- **[EntropicLinux](https://github.com/chiefentropyofficer/EntropicLinux)** — Android on Linux, home of the **ConduitCube** pattern (measure → solve one slot at a time → prove → contain quirks → save what worked).
- **[EntropicUI](https://github.com/chiefentropyofficer/EntropicUI)** — Entropic Home Launcher, whose top-bar Cast pill (`MainActivity.kt` / `HardwareBridge.kt`) integrates with EntropicCast.
- **EntropicCast** (this repo) — Sender app and receiver-adapter solver.
- **EntropicSink-Lite** *(separate repo)* — Receiver companion for the reference lane (laptop first, then JVC TV).

## Architectural Walls

| Wall | Reason |
|---|---|
| Rootless, public Android SDK, API 30–36, targeting 36 | Works on an ordinary phone |
| Pure Kotlin and the standard library | Small, readable, fully ours |
| One app module and process, buildable in CodeAssist on Galaxy A27 | The phone is the workshop |
| Keep files focused (~500 lines as a goal, not a hard limit) | Easy to read and maintain without blocking complete work |
| No cracking FairPlay or HDCP | We work through open doors |
| Standard formats where they exist | Testable against other tools |
| Receiver companion (`EntropicSink-Lite`) in its own repo | Each side stays simple |
| No passphrases, network names, hardware addresses, or raw logs in the repo | Private details stay private |

## Targets

1. A moving picture on the **Andowl Q-713**, using lawful open routes — with clear recorded evidence for each lane.
2. A reference lane where we control both ends: **laptop first** (`ffplay`), then the **JVC television**.
3. Delay under **~125 ms** in typical use (measured with method, p50 + p95).
4. **Ten steady minutes** on every receiver lane we call working.
5. A new receiver added by writing a recipe or pack, leaving the core alone.

## Universal Plug-and-Play Driver Matrix (`ConduitCube` — 10 Built-In Packs)

| Receiver Family (2015–2026) | `ReceiverPack` | Transport / Wire Engine |
|---|---|---|
| **Andowl / Classic AirPlay Dongles** | `AirPlayClassicPack` | RTSP `7000` → TCP `7100` 128B AVCC (`~90–150 ms`) + Legacy `1h` Sized CBR MPEG-TS |
| **Open AirPlay 2 / UxPlay / Dynamic** | `AirPlayDynamicPack` | Ephemeral Curve25519 / Ed25519 & HAP Transient (`3939`) + dynamic `dataPort` (`et=0` / AES-128-CTR) |
| **Chromecast / Xiaomi Mi TV Stick & Box / Shield / Android TV / Google TV** | `GoogleCastV2Pack` | Pure-Kotlin TLS `:8009` Protobuf2 → `#1` EntropicDirect HD Web Receiver (`84912283` / custom App ID), `#2` `CC1AD845` CORS Live HLS, `#3` `CC1AD845` Live TS |
| **Samsung Tizen Smart TVs (2016–2026)** | `BrowserMsePack` | `:8002` WSS / `:8001` WS `org.tizen.browser` → `#1` EntropicDirect v2 HD WebP/JPEG Canvas (`~60–120 ms` + `140 ms` `q=94` crisp settle), `#2` hardened fMP4 MSE |
| **LG webOS Smart TVs (2015–2026)** | `LgWebOsPack` | Pure-Kotlin SSAP `:3001` WSS / `:3000` WS (`ssap://system.launcher/open` + cached `client-key`) → EntropicDirect v2 HD / MSE |
| **Hisense VIDAA Smart TVs (2016–2026)** | `HisenseVidaaPack` | Pure-Kotlin MQTT 3.1.1 `:36669` (TLS + TCP fallback) → Stock VIDAA Browser → EntropicDirect v2 HD |
| **Roku TVs & Streaming Players** | `RokuEcpPack` | Roku ECP `:8060` (`/query/apps` auto-detects Media Assistant `782875` / Mass TV `883989` / legacy `15985`) → Live 1s HLS |
| **JVC / Skyworth / Cling / Generic DLNA TVs** | `DlnaFloorPack` | `#1` Realtime RTSP 1.0 + RFC 6184 RTP/H.264 (`:8554`, UDP + TCP Interleaved, `~200 ms`), `#2` Endless Live MPEG-TS (`1s` GOP), `#3` Fast 1s Live HLS, `#4` Legacy 1h Sized CBR TS |
| **Any Browser / Fire TV Silk / Desktop** | `UniversalBrowserPack` | Offline QR Code (`QrMatrixEncoder`) + LAN URL (`/direct` EntropicDirect v2 HD + `/live.mjpeg` zero-JS fallback) |
| **Link & Honest DRM Gate** | `UniversalLinkPack` | Live OS Wi-Fi auto-sync (`SoftAP` / `5 GHz` / `2.4 GHz` / Manual) + honest FairPlay/DRM refusal + read-only `WifiP2pManager` Miracast peer scan |

Redacted measurement notes live in [`probes/andowl_q713_summary.md`](probes/andowl_q713_summary.md).

## ConduitCube 7-Slot Adapter Model

Adapted from `com.entropic.linux.conduit` (`CastRecipe`, `ReceiverPack`, `CastCubeCompiler`, `CastPipelineIrCompiler`, `CastEliminationChamber`, `MasterLogSelfHealer`, `CastAdapterStore`, `SinkGlovebox`):

| Slot | Responsibility |
|---|---|
| **0. Link** | Reachability & Network binding (OS Wi-Fi sync, unvalidated SoftAP binding, 5 GHz / 2.4 GHz RSSI caps) |
| **1. Trust** | Open access or documented pairing (`client-key`, Tizen token, Curve25519/HAP; no FairPlay/HDCP cracking) |
| **2. Talk** | Control / signaling protocol (AirPlay RTSP, Cast v2 `:8009`, Tizen WSS, webOS SSAP, VIDAA MQTT, Roku ECP, UPnP AVTransport, Browser QR) |
| **3. Video** | Encoding / capture pipeline (`MediaCodec` H.264 0 B-frames / `1s` GOP, or `1.28M px` HD WebP/JPEG + `140 ms` crisp settle) |
| **4. Pack** | Framing / containerization (128B AVCC, RFC 6184 RTP/H.264, EntropicDirect v2 tiles, Single-frame fMP4, Endless/Sized MPEG-TS, CORS Live HLS, MJPEG) |
| **5. Send** | Delivery channel (bounded TCP drop-to-IDR, Paint-ACK WebSocket, RTSP/RTP UDP & TCP Interleaved, CORS HTTP Pull) |
| **6. Sustain** | Liveness, heartbeats, ordered fail-safe stop/abort, per-sink `SinkGlovebox`, and automated `MasterLogSelfHealer` |

## UI / UX Design Language (ENTROPIC // DATUM)

Shared across **EntropicLinux**, **EntropicUI**, and **EntropicCast**:

- **Surface palette:** `#0B0E12` (ground), `#11161C` (plate), `#080A0D` (well), `#202731` (rule), `#344052` (active rule)
- **Accents:** `#22D3EE` (signal), `#34D399` (proven), `#FBBF24` (caution), `#F87171` (stop)
- **Typography:** `#F1F5F9` (ink), `#94A3B8` (secondary), `#64748B` (muted)

## Status

100% feature-complete across all 6 phases of the universal ConduitCube driver architecture:
- **Zero-touch Home flow:** OS Wi-Fi live sync → `Run Probe` → `Conduit Probe` → Top-3 ranked candidate buttons → single-prompt `ScreenCaptureHub` → inline Feedback (`Black screen` / `Loading` / `Casting`) with automatic `MasterLogSelfHealer` repair and offline QR fallback.
- **Verified:** All 84 main Kotlin sources compile cleanly against Android SDK 36 (`kotlin-stdlib` only, zero third-party/AndroidX dependencies) and all 10 plain-JVM protocol + 10-sink ConduitCube matrix verification suites pass 100%.

