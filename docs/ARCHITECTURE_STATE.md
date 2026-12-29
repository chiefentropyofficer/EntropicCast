# EntropicCast — Canonical Architecture State (ECL Truth File)

> **Single source of truth** separating what is **Measured**, **Read**, **Documented**, and **Hypothesis**, recording verified hardware baselines, hard boundaries, Batch 1 architecture, and Batch 2 roadmap.

---

## 1. Hard Boundaries (Non-Negotiable)
1. **Stock receivers only** — never require installing a companion receiver APK on TVs/dongles.
2. **Lawful open paths only** — never bypass FairPlay / MFi DRM, HDCP, or Cast TLS device attestation.
3. **Pure Kotlin + Android SDK + `kotlin-stdlib` only** — `minSdk 30`, `compileSdk`/`targetSdk 36`, zero AndroidX / Compose / NDK / third-party dependencies.
4. **Preserve verified baselines verbatim**:
   - **Andowl Q-713 (SoftAP)**: Classic unencrypted AirPlay (`DEFAULT_720P` + `7000+7100`, `bootUs` timestamps) and `MuxProfile.MPEG_TS` (`1,799,999,984 B` sized `/stream.ts`).
5. **Privacy / hygiene** — never commit raw logs, SSIDs, MACs, LAN IPs, or credentials.

---

## 2. Verified Hardware Baselines (Measured in Field Logs)

| Receiver Stack Archetype | Open Control / Media Surface (Measured) | Verified Working Lane | Known Failure Modes (Measured) |
|---|---|---|---|
| **Andowl Q-713 (Direct Wi-Fi SoftAP, `MicroStack` UPnP + clear AirPlay)** | TCP `7000` (RTSP), `7100` (Mirror), `60099` (UPnP AVTransport) | **Classic AirPlay (`7000+7100`, `DEFAULT_720P`)**; **DLNA Sized TS (`MuxProfile.MPEG_TS`, 1h)** | RTSP `ECONNREFUSED` cooldown after abrupt teardown; `D1 q3232` black screen on cold start after unclean AirPlay stop |
| **Samsung TV (`Samsung_UPnP_SDK`, Tizen)** | UPnP AVTransport (dynamic port `9197` / SSDP), Tizen `:8001` | **ConduitCube DLNA (`AVTransport`)** | Hardcoded `:60099` fails; non-bypassed local VPN/firewall (`Rethink`) breaks LAN discovery / HTTP pull |
| **Generic Smart TV (`TV-KD2`, Kindlink / Cling UPnP + dynamic AirPlay port)** | Dynamic AirPlay port (e.g. `:40955`), UPnP `AVTransport` (Cling) | **DLNA HLS (`/live.m3u8`)** | Fixed `:7000` AirPlay misses dynamic port or hits pairing; 1h sized MPEG-TS causes black screen + spinner (tail Range seeks / metadata mismatch) |

---

## 3. Batch 1 Architecture (Implemented in Working Tree)

### 3.1 Stack Probe v2 (Read-Only Daemon Fingerprinting)
- [`probe/NetworkDiscovery.kt`](../app/src/main/kotlin/com/entropic/cast/probe/NetworkDiscovery.kt): Multicast Wi-Fi `NetworkInterface` binding, unicast M-SEARCH fallback, 7-service mDNS discovery (`_airplay`, `_raop`, `_googlecast`, `_display`, `_androidtvremote2`, `_viziocast`, `_entropicsink`) with full DNS compression + SRV/TXT parser.
- [`probe/LanReceiverScanner.kt`](../app/src/main/kotlin/com/entropic/cast/probe/LanReceiverScanner.kt): NSD + raw mDNS fallback + SSDP discovery preserving `airPlayPort` and `txtAttributes`.
- [`probe/StackProbeEnrichers.kt`](../app/src/main/kotlin/com/entropic/cast/probe/StackProbeEnrichers.kt): Read-only enrichers for dynamic AirPlay (`/server-info`, RTSP `OPTIONS *`, `GET /info`, `/stream.xml`), UPnP `GetProtocolInfo` sink MIME list, Samsung Tizen `:8001/api/v2/`, Roku ECP `:8060/query/device-info`, Android TV `:6467` TLS cert CN, and archetype classification (`classifyArchetype`).
- [`probe/CastProbeEngine.kt`](../app/src/main/kotlin/com/entropic/cast/probe/CastProbeEngine.kt): 36-port daemon sweep with `TLS_OR_BINARY_PORTS` guard, full UPnP `AVTransport` + `ConnectionManager` + `eventSubURL` extraction, `Application-URL` DIAL header, and `SinkProbeSnapshot` emission.
- [`diag/DlnaMonitor.kt`](../app/src/main/kotlin/com/entropic/cast/diag/DlnaMonitor.kt): Dynamic `ConnectionManager` & `eventSubURL` support (no hardcoded `:60099` paths when probed URLs exist), configurable poll interval, opt-in GENA subscribe.

### 3.2 Real 7-Slot Executable ConduitCube (`CastPipelineIR`)
- [`conduit/CastPipelineIR.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastPipelineIR.kt): Every slot (`0 LINK`, `1 TRUST`, `2 TALK`, `3 VIDEO`, `4 PACK`, `5 SEND`, `6 SUSTAIN`) compiles into executable runtime structs (`LinkPlan`..`SustainPlan`) with a deterministic 16-hex `irHash`.
- [`conduit/packs/AirPlayClassicPack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/AirPlayClassicPack.kt) & [`conduit/packs/DlnaFloorPack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/DlnaFloorPack.kt):
  - Dynamic AirPlay RTSP/mirror ports + H.264 profiles.
  - Distinct DLNA lanes: **Endless Live TS** (`MuxProfile.MPEG_TS_LIVE`, `/live.ts`, no `Content-Length`, no `DLNA.ORG_PN`, `0170...` streaming flags), **Fast HLS (1s × 2 segs)**, **Sized TS 1h** (`MuxProfile.MPEG_TS`, verbatim Q-713 baseline), **Cushioned HLS (2s × 4 segs)**, plus `Stop()`-before-`SetAVTransportURI` and `200_IGNORE` vs `416_NONZERO` HTTP Range policies.
- [`conduit/CastCubeCompiler.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastCubeCompiler.kt): 512-node DFS compiler with `pickTopDistinct(..., maxCount = 3)` (diversity-grouped Top-3) and `excludedIrHashes` + `ignoreFailedAdaptersIfIrNovel` for strict self-heal novelty.
- [`conduit/CastEliminationChamber.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastEliminationChamber.kt): Always records `failedAdapters`, supports `VisualFeedback.LOADING`, prefers Master Log causal slots, enables cross-pack escalation on `LINK`/`TRUST`/`TALK`.

### 3.3 Shared Live-Screen Capture & Parameterized Streaming
- [`capture/ScreenCaptureHub.kt`](../app/src/main/kotlin/com/entropic/cast/capture/ScreenCaptureHub.kt): Owns ONE `MediaProjection` + `VirtualDisplay` parked on a 1×1 idle `SurfaceTexture` between candidates, resizing & swapping cleanly to each lane's `MediaCodec` input `Surface` with **one** Android consent dialog across all candidates and self-heal passes.
- [`stream/TsStreamRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TsStreamRunner.kt), [`stream/HlsStreamProducer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/HlsStreamProducer.kt), [`stream/AirPlayUdpStreamer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/AirPlayUdpStreamer.kt), [`stream/DlnaControl.kt`](../app/src/main/kotlin/com/entropic/cast/stream/DlnaControl.kt), [`stream/TestStreamServer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TestStreamServer.kt), [`stream/CastLauncher.kt`](../app/src/main/kotlin/com/entropic/cast/stream/CastLauncher.kt): Live screen capture on AirPlay, DLNA MPEG-TS (endless & sized), and DLNA HLS, driven directly by `CastPipelineIR`, plus `DLNA_NO_FETCH` watchdog telemetry.

### 3.4 Master Log Self-Healing Loop
- [`log/SessionTimeline.kt`](../app/src/main/kotlin/com/entropic/cast/log/SessionTimeline.kt): Bounded 2,000-event in-memory `TimelineEvent` ring buffer with `currentSeq()` and `sliceSince(afterSeq, endSeq)`.
- [`conduit/MasterLogSelfHealer.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/MasterLogSelfHealer.kt): `LogCausalAnalyzer` inspects exact attempt slices (`HTTP_REQ` non-zero `Range`, `SOAP_RESP` 714/402/701/404, `DLNA_NO_FETCH`, early `TCP_CLOSE` FIN/RST, `HTTP_RESP` 503 withheld, `AIRPLAY_7100_RX`, RTSP `ECONNREFUSED`, VPN `100.100.*`, FairPlay DRM). `MasterLogSelfHealer` applies causal `SinkGlovebox` + chamber patches (capped at `MAX_HEAL_PASSES = 2`; stops immediately on hard VPN/DRM walls) and compiles strictly novel `CastPipelineIR` candidates.

### 3.5 Simplified ENTROPIC // DATUM UI (`Probe | Settings`)
- **Home (`Probe`)**: `Run Probe` / `Stop Cast` primary button + inline Conduit Probe prompt (`Yes, solve` / `Cast sealed` / `Later`) → Top-3 candidate adapter buttons → auto-opening Cast Feedback tab (`Black screen` / `Loading` / `Casting`) → Live Master Console below.
- **Settings (`Settings`)**: All test-bench / debug tools (Displays & Direct Wi-Fi SoftAP, Manual lanes & Capture source toggle, ConduitCube 7-slot IR workbench, Diagnostics & link) tucked into 4 collapsed-by-default Datum accordions with sticky-bottom auto-scroll.

---

## 4. Open Unknowns (To Be Measured From Field Logs After Batch 1 Build)
1. Exact `TV-KD2` wire behavior on `PACK_MPEGTS_LIVE_ENDLESS` (`/live.ts`, no `DLNA.ORG_PN`, no `Content-Length`) and `PACK_HLS_FAST_1S` (1s × 2 segs) with real `ScreenCaptureHub` input.
2. Exact Samsung TV `GetProtocolInfo` sink MIME list and `Tizen :8001/api/v2/` response.
3. Exact AirPlay dynamic port probe reply on `TV-KD2:40955` (whether `ft` / `pk` / `/info` indicates AirPlay 2 FairPlay-only or unencrypted RTSP).
4. Per-device `VirtualDisplay.setSurface()` + `resize()` timing across Android 14–16 hardware AVC encoders during rapid candidate switching.

---

## 5. Batch 2 Roadmap (Zero-App Low-Latency Receiver Packs)
Plugs directly into Batch 1's `CastPipelineIR` + `CastRecipeRegistry` without modifying compiler, self-healer, or Home UI:
1. **`BrowserMsePack`** — WebRTC / fMP4 MSE / WebSocket low-latency receiver page launched via stock TV browser / DIAL / Tizen `:8001` where open.
2. **`CastStreamingPack` (`0F5096E8`)** — Standards-compliant open Cast mirroring/media session where receiver exposes `:8009` without proprietary attestation walls.
3. **`MsMicePack` (`:7250`)** — Miracast-over-Infrastructure (`MS-MICE`) open TCP/RTSP-style negotiation where `:7250` responds in Stack Probe v2.
