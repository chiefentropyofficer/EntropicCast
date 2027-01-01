# EntropicCast — Canonical Architecture State (ECL Truth File)

> **Single source of truth** separating what is **Measured**, **Read**, **Documented**, and **Untested on Hardware**, recording verified hardware baselines, hard boundaries, and the bespoke 8-slot Algebraic ConduitCube v2 architecture.

---

## 1. Hard Boundaries (Non-Negotiable)
1. **Stock receivers only** — never require installing a companion receiver APK on TVs/dongles.
2. **Lawful open paths only** — never bypass FairPlay / MFi DRM, HDCP, or Cast TLS device attestation. Blocked/encrypted receivers display an explicit **`⚠`** warning badge (`⚠ Encrypted / DRM`, `⚠ VIDAA mTLS`, `⚠ AirPlay encrypted`, `⚠ Roku locked`, `⚠ VPN blocked`).
3. **Pure Kotlin + Android SDK + `kotlin-stdlib` only** — `minSdk 30`, `compileSdk`/`targetSdk 36`, zero AndroidX / Compose / NDK / third-party dependencies.
4. **Preserve verified baselines verbatim**:
   - **Andowl Q-713 (SoftAP)**: Classic unencrypted AirPlay (`DEFAULT_720P` + `7000+7100`, `bootUs` timestamps) and `MuxProfile.MPEG_TS` (`1,799,999,984 B` sized `/stream.ts` with `206` tail probe).
5. **Privacy / hygiene** — never commit raw logs, SSIDs, MACs, LAN IPs, or credentials.

---

## 2. Verified Hardware Baselines (Measured in Field Logs)

| Receiver Stack Archetype | Open Control / Media Surface (Measured) | Verified Working Lane | Known Failure Modes (Measured & Eliminated) |
|---|---|---|---|
| **Andowl Q-713 (`MicroStack` UPnP + clear AirPlay SoftAP)** | TCP `7000` (RTSP `200 OK` + `/stream.xml`), `7100` (`/stream.xml` `200 OK`), `60099` (UPnP `AVTransport`) | **Classic AirPlay (`7000+7100`, `DEFAULT_720P`, ~12–15 ms encoder latency)**; **DLNA Sized TS (`MuxProfile.MPEG_TS`, 1h 720p 4M CBR mux)** | Android 4.1 `NuPlayer` freezes every 6 s on Fast 1s HLS and cannot play endless `/live.ts` → eliminated via `CONSTR_LEGACY_SINGLE_STREAM` wire constraint token emitted on `MicroStack` UPnP surfaces |
| **Samsung TV (`Samsung_UPnP_SDK`, Tizen 4.0 `UA40N5300`, fw `1360`)** | UPnP `AVTransport` (`:9197`), Tizen `:8001/:8002` (`TokenAuthSupport=true`), `:7678` (DIAL) | **EntropicDirect v2 HD (`org.tizen.browser` → `/direct`, confirmed ZERO LAG)**; **Hardened Tizen MSE (`/cast`)**; **DLNA Endless TS / Fast HLS** | `AVPlay` DLNA buffer floor is ~4.5 s; `stopServer()` before UPnP `Stop` caused TCP RST popup (fixed via `ConduitSession` control-first graceful teardown); v1 EntropicDirect quality upgraded to `1.28M px` HD + `140 ms` `q=96` crisp settle (v2 runner sends JPEG only — WebP frame types exist on the wire but encoding stays disabled pending a Tizen 4.0 software-decode artifact fix) |
| **Xiaomi Mi TV Stick (`MiTV-AESP0`, Android TV / Google Cast v2)** | TCP `6466, 6467` (ATV Remote v2), `8008` (Eureka), `8009` (Cast v2 TLS+Protobuf), `9000` | **Google Cast Streaming (`0F5096E8`)** *(implemented to OpenScreen wire spec + JVM verified; awaits on-hardware Mi Stick check)*; **`CC1AD845` CORS Live HLS & CORS Live fMP4 (`/live.mp4`)** | `CC1AD845` rejects `video/mp2t` with `LOAD_FAILED` → the Cast media-pull surface (`SURFACE_MEDIA_URL_PULL`) strictly forbids `CONSTR_SUPPORTS_TS_*` and emits only `CONSTR_SUPPORTS_HLS` + `CONSTR_SUPPORTS_FMP4_HTTP` + `CONSTR_REQUIRES_CORS` |
| **Android 14 Smart TV (`TV-KD2`, `Cling/2.0` UPnP + Miracast)** | Ephemeral UPnP HTTP port (`GetProtocolInfo` schemes & MIMEs), Miracast P2P sink | **DLNA Live MPEG-TS (`video/mpeg`, `1s` GOP)**; **DLNA Fast 1s HLS**; **DLNA Realtime RTSP** *(only when `GetProtocolInfo` advertises `rtsp*`)*; **Universal Browser QR**; **Miracast OS handoff** | Unadvertised RTSP previously stole #1 on HTTP-only TVs → the UPnP media-pull surface (`SURFACE_MEDIA_URL_PULL`) now emits `CONSTR_SUPPORTS_RTSP` strictly when `W1` `GetProtocolInfo` advertises an `rtsp*` transport scheme |

---

## 3. Algebraic ConduitCube v2 Architecture (Phases 1–5)

### 3.1 Three Strictly Orthogonal `FeatureConstructorBank`s (Zero Brand Silos)
1. [`LinkFeatureBank.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/banks/LinkFeatureBank.kt) — **Slot 0 (`LINK`)**: Physical link & RF bitrate envelope (`SoftAP`, `5 GHz`, `2.4 GHz` RSSI cap, Direct LAN) verified by `W0_LINK_REACH`.
2. [`ControlSurfaceBank.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/banks/ControlSurfaceBank.kt) — **Slots 1 (`AUTH`), 2 (`CTRL`), 3 (`SURF`), 7 (`LIFE`)**: Thin protocol-feature atoms (ZERO video/container/transport code) verified by `W1_PROTOCOL_FEATURE`. Translates every protocol into one of 5 universal RenderSurfaces (`SURFACE_CAST_RTP`, `SURFACE_AIRPLAY_AVCC`, `SURFACE_BROWSER_DOM`, `SURFACE_MEDIA_URL_PULL`, `SURFACE_OS_MIRACAST`) plus typed wire constraints (`CONSTR_*`).
3. [`MediaPipelineBank.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/banks/MediaPipelineBank.kt) — **Slots 4 (`ENC`), 5 (`CONT`), 6 (`TX`)**: 100% brand-blind media pipelines matched strictly to `SURFACE_*` + `CONSTR_*` + `W2_ENCODER_CAP` / `W3_ENGINE_BIND`. Adding any new 15-line browser control bank automatically inherits EntropicDirect HD, Browser MSE, Zero-JS MJPEG, and Slot 7 browser lifecycle with zero media code! (Caveat: self-healing rules in [`MasterLogSelfHealer.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/MasterLogSelfHealer.kt) are keyed to known recipe IDs — a brand-new protocol inherits the pipelines and lifecycle, but not bespoke heal rules, until its recipe IDs are taught to the healer.)

### 3.2 Silent Wire Micro-Kernels (`W0..W3`) & Device Warning Classification
- [`probe/WireMicroKernels.kt`](../app/src/main/kotlin/com/entropic/cast/probe/WireMicroKernels.kt):
  - Parses both transport schemes (`http-get` vs `rtsp-rtp-udp`) and MIME types from UPnP `GetProtocolInfo`.
  - Executes silent `GET_APP_AVAILABILITY` on Cast `:8009` (`0F5096E8`, `CC1AD845`, `84912283`) without launching any TV app.
  - Probes Hisense VIDAA `:36669` MQTT `CONNACK` to classify `OPEN_TLS` / `OPEN_PLAIN` vs `MTLS_CERT_REQUIRED` / `AUTH_REJECTED` at build time.
  - Classifies honest `DisplayWarning` badges (`⚠ VPN blocked`, `⚠ Encrypted / DRM`, `⚠ VIDAA mTLS`, `⚠ AirPlay encrypted`, `⚠ Roku locked`, `⚠ Unreachable`) surfaced across Display Chooser, Conduit Prompt, Candidate Deck, and Settings LAN list.

### 3.3 OpenScreen Cast Streaming (`0F5096E8`), Live fMP4 HTTP, & Composable `ConduitRuntime`
- [`stream/CastStreamingProtocol.kt`](../app/src/main/kotlin/com/entropic/cast/stream/CastStreamingProtocol.kt) + [`stream/CastStreamingEngine.kt`](../app/src/main/kotlin/com/entropic/cast/stream/CastStreamingEngine.kt):
  - Pure-Kotlin OpenScreen wire implementation: Cast DeviceAuth challenge + `LAUNCH 0F5096E8` + `OFFER`/`ANSWER` (`urn:x-cast:com.google.cast.webrtc`), per-frame AES-128-CTR (`ivMask XOR be32(frameId)@8..11`), 12B RTP + 7B Cast + 4B Adaptive Latency header packetization, bounded 64-frame `CastRetransmitRing`, RFC 3550 SR (`PT=200`), and real-time `CAST` (`PT=206, FMT=15`) ACK/NACK + RFC 4585 PLI (`FMT=1`) IDR recovery.
- [`stream/LiveFmp4HttpRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/LiveFmp4HttpRunner.kt):
  - HTTP/1.1 CORS chunked live fMP4 (`/live.mp4`, `Content-Type: video/mp4`) via `Fmp4Muxer` for Cast `CC1AD845` and modern MP4-capable UPnP sinks.
- [`stream/ConduitRuntime.kt`](../app/src/main/kotlin/com/entropic/cast/stream/ConduitRuntime.kt):
  - Replaces 6 duplicate URL-driven session classes in [`CastLauncher.kt`](../app/src/main/kotlin/com/entropic/cast/stream/CastLauncher.kt) with ONE composable `ControlDriver` interface + atomic `ConduitSession` guaranteeing control-first graceful teardown before local HTTP/WS server stop.

### 3.4 Master Receiver Stack Blueprints, Elimination Chamber v3, & Self-Healer v2
- [`conduit/CastAdapterStore.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastAdapterStore.kt): Persists per-sink sealed Primaries (`.prev` rollback) AND stack-keyed Master Receiver Blueprints (`blueprints/<bpKey>.json`) for `<3 ms` validated cloning across matching TV models/firmware.
- [`conduit/CastEliminationChamber.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastEliminationChamber.kt) (schema v3): Tracks empirical `VERIFIED` / `ELIMINATED` / `AVAILABLE` status per constructor across orthogonal banks.
- [`conduit/MasterLogSelfHealer.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/MasterLogSelfHealer.kt): Adds `CAST_STREAMING_FAILED` (heals `0F5096E8` → `CC1AD845` CORS HLS/fMP4) and brand-blind `BROWSER_DIRECT_FAILED` (heals EntropicDirect → Browser MSE → MJPEG on any browser TV).
