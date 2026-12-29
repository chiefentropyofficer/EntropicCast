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
| **Andowl Q-713 (Direct Wi-Fi SoftAP, `MicroStack` UPnP + clear AirPlay)** | TCP `7000` (RTSP `200 OK` + `/stream.xml` `200 OK` `1280x720`), `7100` (`/stream.xml` `200 OK`), `60099` (UPnP `AVTransport`). Spoofs mDNS `pk=` & `et=0,3,5` while serving clear unencrypted mirroring | **Classic AirPlay (`7000+7100`, `DEFAULT_720P`, ~150 ms)**; **DLNA Sized TS (`MuxProfile.MPEG_TS`, 1h)**; **DLNA HLS** | Spoofed `pk=` / `et=0,3,5` falsely triggered FairPlay block (fixed: wire `/stream.xml` `200 OK` + `et=0` beats TXT); Android 4.1 player opens real playback GET 14 ms after probe FIN causing `503 encoder busy` (fixed: 1.5s handoff lock); RTSP `ECONNREFUSED` cooldown after abrupt teardown |
| **Samsung TV (`Samsung_UPnP_SDK`, Tizen `18_KANTS_FHD` / `UA40N5300`)** | UPnP `AVTransport` (`:9197`), `Tizen :8001/api/v2/` (`OS=Tizen`, `TokenAuthSupport=true`), `:8002` (WSS), `:7678` (DIAL), `:9119` (ScreenSharing). `GetProtocolInfo` declares `video/mp2t` | **ConduitCube DLNA (`PACK_MPEGTS_LIVE_ENDLESS` / `PACK_HLS_FAST_1S`)** | Static-screen Qualcomm `encBufs=0` 6.8s freeze + `profile=8`/`latency=4` B-frame reorder + flash 2 MB TS dumps caused ~12–15s delay (fixed via GPU EGL14 30 fps pacer, `KEY_LATENCY=1`, `KEY_MAX_B_FRAMES=0`, opt-in TS dump); Tizen native DLNA buffer floor remains ~1.5–3s (sub-300 ms requires Batch 2 `BrowserMsePack`) |
| **Android 14 Smart TV (`TV-KD2`, `Cling/2.0` UPnP + dynamic AirPlay)** | Ephemeral UPnP HTTP port (`:40195` → `:44975` → changes on app switch; closes when Kindlink foregrounds), dynamic AirPlay port (no `:7100`). `GetProtocolInfo` declares `video/mpeg`, `video/mp4`, `video/x-matroska` (NOT `video/mp2t`) | **DLNA Live TS (`video/mpeg` MIME)** & **DLNA HLS (`/live.m3u8`)** on TV Home | Cached UPnP `controlURL` dies across Cling port hops (`ConnectException`, fixed via fast 1.3s SSDP refresh); Stagefright hangs on `encBufs=0` / B-frames / undeclared `video/mp2t` MIME; Kindlink foreground shuts down Cling UPnP completely |

---

## 3. Batch 1 + Batch 1.5 Architecture (Implemented in Working Tree)

### 3.1 Unified OS Wi-Fi Sync (Single Keychain)
- [`net/WifiTargetManager.kt`](../app/src/main/kotlin/com/entropic/cast/net/WifiTargetManager.kt): Android OS Settings is the single owner of Wi-Fi connections and saved passwords (removed split in-app `WifiNetworkSpecifier` connector & password store). Registers a live `ConnectivityManager.NetworkCallback` with `TRANSPORT_WIFI` and `.removeCapability(NET_CAPABILITY_INTERNET)` so both Home WLAN and no-internet SoftAP dongles auto-bind (`bindProcessToNetwork`) and sync immediately when switched outside the app.
- [`ui/MainActivity.kt`](../app/src/main/kotlin/com/entropic/cast/ui/MainActivity.kt): Live OS Wi-Fi sync strip on Home + `"Switch Wi-Fi"` (`Settings.Panel.ACTION_WIFI` with `ACTION_WIFI_SETTINGS` fallback). Subnet changes automatically purge stale manual IPs, cached LAN receivers, and stale Conduit targets; no-internet SoftAP probes always target `link.gatewayIp` unless manual IP matches the active `/24`.

### 3.2 Stack Probe v2 (Read-Only Daemon Fingerprinting)
- [`probe/NetworkDiscovery.kt`](../app/src/main/kotlin/com/entropic/cast/probe/NetworkDiscovery.kt): Multicast Wi-Fi `NetworkInterface` binding, unicast M-SEARCH fallback, 7-service mDNS discovery (`_airplay`, `_raop`, `_googlecast`, `_display`, `_androidtvremote2`, `_viziocast`, `_entropicsink`) with full DNS compression + SRV/TXT parser.
- [`probe/LanReceiverScanner.kt`](../app/src/main/kotlin/com/entropic/cast/probe/LanReceiverScanner.kt): NSD + raw mDNS fallback + SSDP discovery preserving `airPlayPort` and `txtAttributes`.
- [`probe/StackProbeEnrichers.kt`](../app/src/main/kotlin/com/entropic/cast/probe/StackProbeEnrichers.kt): Read-only enrichers for dynamic AirPlay (`/server-info`, RTSP `OPTIONS *`, `GET /info`, `/stream.xml` — respects `et=0` and prioritizes wire `200 OK` without `403`/`470` auth walls over spoofed `pk=` TXT), UPnP `GetProtocolInfo` sink MIME list, Samsung Tizen `:8001/api/v2/`, Roku ECP `:8060/query/device-info`, Android TV `:6467` TLS cert CN, and archetype classification (`classifyArchetype`).
- [`probe/CastProbeEngine.kt`](../app/src/main/kotlin/com/entropic/cast/probe/CastProbeEngine.kt): 36-port daemon sweep with `TLS_OR_BINARY_PORTS` guard, full UPnP `AVTransport` + `ConnectionManager` + `eventSubURL` extraction, `Application-URL` DIAL header, `SinkProbeSnapshot` emission, and companion `refreshAvTransportControlUrl()` (~1.3s SSDP refresh for Cling port hops).
- [`diag/DlnaMonitor.kt`](../app/src/main/kotlin/com/entropic/cast/diag/DlnaMonitor.kt): Dynamic `ConnectionManager` & `eventSubURL` support, configurable poll interval, opt-in GENA subscribe.

### 3.3 Real 7-Slot Executable ConduitCube (`CastPipelineIR`)
- [`conduit/CastPipelineIR.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastPipelineIR.kt): Every slot (`0 LINK`..`6 SUSTAIN`) compiles into executable runtime structs with a deterministic 16-hex `irHash`, including automatic `GetProtocolInfo` MIME matching (`video/mpeg` when receiver omits `video/mp2t`, preserving `MuxProfile.MPEG_TS` untouched).
- [`conduit/packs/AirPlayClassicPack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/AirPlayClassicPack.kt) & [`conduit/packs/DlnaFloorPack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/DlnaFloorPack.kt):
  - Dynamic AirPlay RTSP/mirror ports + H.264 profiles.
  - Distinct DLNA lanes upgraded to crisp 5 Mbps VBR low-latency Main L3.1 (capped at 3 Mbps CBR on `MuxProfile.MPEG_TS` 1h): **Endless Live TS** (`/live.ts`), **Fast HLS (1s × 2 segs, 3-seg live window)**, **Sized TS 1h** (`MuxProfile.MPEG_TS`, verbatim Q-713 baseline), **Cushioned HLS (2s × 4 segs)**, plus `Stop()`-before-`SetAVTransportURI` and `200_IGNORE` vs `416_NONZERO` HTTP Range policies.
- [`conduit/CastCubeCompiler.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastCubeCompiler.kt) & [`conduit/CastEliminationChamber.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastEliminationChamber.kt): 512-node DFS compiler with Top-3 distinct picking, self-heal novelty enforcement, and cross-pack escalation.

### 3.4 Zero-Copy GPU 30 fps Frame Pacing & Low-Latency Streaming
- [`capture/EglSurfacePacer.kt`](../app/src/main/kotlin/com/entropic/cast/capture/EglSurfacePacer.kt): Pure Android SDK `EGL14` + `GLES20` + `EGLExt.eglPresentationTimeANDROID` OES texture pacer between `VirtualDisplay` and `MediaCodec`:
  - `steadyPacing = true` (DLNA MPEG-TS & HLS): deterministic 30 fps (33.3 ms) re-blit eliminates Qualcomm `c2.qti.avc.encoder` `encBufs=0` static-screen freezes, A/V drift, and stretched HLS segments.
  - `steadyPacing = false` (AirPlay): `<1 ms` event-driven frame copy with 100 ms idle keepalive keeps Andowl mirroring ~150 ms lagless.
- [`capture/ScreenCaptureHub.kt`](../app/src/main/kotlin/com/entropic/cast/capture/ScreenCaptureHub.kt): Owns ONE `MediaProjection` + `VirtualDisplay` wired into `EglSurfacePacer` across candidate switches and self-heal passes, with transparent fallback to direct `VirtualDisplay.setSurface()`.
- [`stream/TsStreamRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TsStreamRunner.kt), [`stream/HlsStreamProducer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/HlsStreamProducer.kt), [`stream/AirPlayUdpStreamer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/AirPlayUdpStreamer.kt): Low-latency `KEY_LATENCY=1`, `KEY_MAX_B_FRAMES=0`, `KEY_PRIORITY=0`, Main L3.1 default (with safe configure fallback), IDR-locked live audio clock, `PARAMETER_KEY_REQUEST_SYNC_FRAME` exact 1s HLS cuts, and 3-segment live HLS window.
- [`stream/TestStreamServer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TestStreamServer.kt) & [`stream/DlnaControl.kt`](../app/src/main/kotlin/com/entropic/cast/stream/DlnaControl.kt): Clean 1.5s TS encoder handoff lock (fixes 14 ms probe-to-playback `503` race), automatic SSDP port-hop refresh on unreachable UPnP `controlURL`, and clear offline-renderer reporting.

### 3.5 Master Log Self-Healing & Simplified ENTROPIC // DATUM UI
- [`log/SessionTimeline.kt`](../app/src/main/kotlin/com/entropic/cast/log/SessionTimeline.kt): Bounded 2,000-event ring buffer + opt-in (`tsDiskCaptureEnabled = false` default) 2 MB TS disk dump (eliminates flash write jitter during normal casting).
- [`conduit/MasterLogSelfHealer.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/MasterLogSelfHealer.kt): Causal log analyzer + glovebox patcher (`MAX_HEAL_PASSES = 2`; stops on hard VPN/DRM walls).
- **Home (`Probe`)**: Live OS Wi-Fi sync strip (`Switch Wi-Fi`), `Run Probe` / `Stop Cast` primary action, Conduit Prompt → Top-3 Candidates → Cast Feedback tab (`Black screen` / `Loading` / `Casting`), Live Master Console.
- **Settings (`Settings`)**: 4 collapsed-by-default Datum accordions (Displays & OS Wi-Fi, Manual lanes, ConduitCube workbench, Diagnostics & link incl. opt-in TS dump toggle).

---

## 4. Open Unknowns (To Measure Next Field Pass)
1. Exact end-to-end glass-to-glass latency on Samsung `UA40N5300` Tizen with `EglSurfacePacer` + `KEY_LATENCY=1` + `KEY_MAX_B_FRAMES=0` over `/live.ts` vs `/live.m3u8`.
2. Exact JVC `TV-KD2` Stagefright behavior on `/live.ts` with `video/mpeg` MIME + steady 30 fps EGL14 pacing + automatic Cling port-hop recovery.
3. Exact Andowl Q-713 latency & stability on restored AirPlay (`steadyPacing=false`) and `/stream.ts` (post-503 handoff fix).

---

## 5. Batch 2 Roadmap (Zero-App Sub-300 ms Low-Latency Receiver Packs)
Plugs directly into `CastPipelineIR` + `CastRecipeRegistry` without modifying compiler, self-healer, or Home UI:
1. **`BrowserMsePack`** — WebRTC / low-latency fMP4 MSE receiver page launched via stock TV browser / DIAL `:7678` / Tizen `:8001` (breaks Samsung Tizen's ~1.5–3s DLNA buffer floor down toward ~200–400 ms).
2. **`CastStreamingPack` (`0F5096E8`)** — Standards-compliant open Cast mirroring/media session where receiver exposes `:8009` without proprietary attestation walls.
3. **`MsMicePack` (`:7250`)** — Miracast-over-Infrastructure (`MS-MICE`) open TCP/RTSP-style negotiation where `:7250` responds in Stack Probe v2.
