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
| **Andowl Q-713 (Direct Wi-Fi SoftAP, `MicroStack` UPnP + clear AirPlay)** | TCP `7000` (RTSP `200 OK` + `/stream.xml` `200 OK` `1280x720`), `7100` (`/stream.xml` `200 OK`), `60099` (UPnP `AVTransport`). Spoofs mDNS `pk=` & `et=0,3,5` while serving clear unencrypted mirroring | **Classic AirPlay (`7000+7100`, `DEFAULT_720P`, ~12–15 ms encoder latency)**; **DLNA Sized TS (`MuxProfile.MPEG_TS`, 1h 720p 3M CBR)**; **DLNA Cushioned HLS (`2s` × `6`-seg window)** | Android 4.1 `NuPlayer` polls `/live.m3u8` every 5.0 s (1s × 3-seg window caused 6s freezes; fixed via `!hasLegacyMicroStack` gate on Fast 1s HLS + 6-seg/12s window on Cushioned 2s HLS); Android 4.1 cannot play endless `/live.ts` (fixed via `!hasLegacyMicroStack` gate on `PACK_MPEGTS_LIVE_ENDLESS`); sealed DLNA previously outranked AirPlay (fixed via latency-tier ordering in `promoteSealed`) |
| **Samsung TV (`Samsung_UPnP_SDK`, Tizen 4.0 `18_KANTS_FHD` / `UA40N5300`, fw `1360`)** | UPnP `AVTransport` (`:9197`), `Tizen :8001/api/v2/` (`OS=Tizen`, `TokenAuthSupport=true`), `:8002` (WSS Remote), `:7678` (DIAL), `:8080`. `GetProtocolInfo` declares `video/mp2t` | **Batch 2: Tizen Browser Mirror (`org.tizen.browser` → `/cast` + `/ws/cast` fMP4 MSE, 1080p High, ~150–350 ms)**; **ConduitCube DLNA (`PACK_MPEGTS_LIVE_ENDLESS` / `PACK_HLS_FAST_1S`, 1080p High)** | Measured DLNA `AVPlay` buffer floor is strictly **time-based (4.4–4.6 s of PTS)** regardless of bitrate; `Play` at 300 ms after `SetAVTransportURI` returned `500/701 Transition not available` causing *"Check your Network Settings"* (fixed via 700 ms settle + 4× retry + `GetTransportInfo`/live-fetch check); `stopServer()` before UPnP `Stop` caused TCP RST *"Check your Network Information"* (fixed via Stop-before-socket-close); 720p Main VBR collapsed to 0.64–1.2 Mbps (fixed via 1080p High L4.1 + Android 12+ QP max 26/28) |
| **Android 14 Smart TV (`TV-KD2`, `Cling/2.0` UPnP + dynamic AirPlay)** | Ephemeral UPnP HTTP port (`:40195` → `:44975` → changes on app switch; closes when Kindlink foregrounds), dynamic AirPlay port (no `:7100`). `GetProtocolInfo` declares `video/mpeg`, `video/mp4`, `video/x-matroska` (NOT `video/mp2t`) | **DLNA Live TS (`video/mpeg` MIME, 1080p High)** & **DLNA HLS (`/live.m3u8`, 1080p High)** on TV Home | Measured Stagefright DLNA buffer floor is ~4.0 s of PTS; cached UPnP `controlURL` dies across Cling port hops (fixed via 1.3s SSDP refresh); stale v1 quarantine forced blurry 720p Baseline 2M (fixed via chamber/glovebox `schema_version = 2` upgrade + 1080p High L4.1 + QP cap); Kindlink foreground shuts down Cling UPnP |

---

## 3. Batch 1.6 + Batch 2 Architecture (Current)

### 3.1 Unified OS Wi-Fi Sync (Single Keychain)
- [`net/WifiTargetManager.kt`](../app/src/main/kotlin/com/entropic/cast/net/WifiTargetManager.kt): Android OS Settings is the single owner of Wi-Fi connections and saved passwords. Live `ConnectivityManager.NetworkCallback` (`TRANSPORT_WIFI`, no `NET_CAPABILITY_INTERNET` requirement) auto-binds and syncs both Home WLAN and no-internet SoftAP dongles.
- [`ui/MainActivity.kt`](../app/src/main/kotlin/com/entropic/cast/ui/MainActivity.kt): Live OS Wi-Fi sync strip on Home + `"Switch Wi-Fi"` (`Settings.Panel.ACTION_WIFI` / `ACTION_WIFI_SETTINGS`). Subnet changes purge stale hosts/LAN caches/targets.

### 3.2 Stack Probe v2 & ConduitCube 7-Slot Compiler
- [`conduit/CastEliminationChamber.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastEliminationChamber.kt) & [`conduit/SinkGlovebox.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/SinkGlovebox.kt): `schema_version = 2` auto-clears stale pre-fix quarantines and self-heal bitrate/baseline caps on upgrade while preserving discovered URLs and `tizen_auth_token`.
- [`conduit/CastConduitCoordinator.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/CastConduitCoordinator.kt): `promoteSealed()` enforces latency-tier precedence so a sealed slow DLNA fallback never demotes an unquarantined `REALTIME_MIRROR` adapter (AirPlay Classic or Tizen Browser MSE), and persists `tizenAuthToken` on first pairing.
- [`conduit/packs/DlnaFloorPack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/DlnaFloorPack.kt): Modern TVs (`!hasLegacyMicroStack`) default to native **1080p30 8 Mbps High L4.1** (`VIDEO_DLNA_1080P30_8M_HIGH` / `VIDEO_DLNA_HLS_1080P30_8M_HIGH`); legacy MicroStack (Andowl) is strictly gated to **Sized 1h TS** (720p 3M CBR Main) and **Cushioned 2s HLS** (`hlsWindowSize = 6` = 12s window).
- [`conduit/packs/BrowserMsePack.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/packs/BrowserMsePack.kt): Zero-install `REALTIME_MIRROR` pack matching Samsung Tizen TVs (`hasTizenRemote`) at priority 96 — ranks **Candidate #1** ahead of DLNA.

### 3.3 Zero-Copy GPU Pacing, Sharp 1080p Encoding, & Clean DLNA Handshake
- [`capture/ScreenCaptureHub.kt`](../app/src/main/kotlin/com/entropic/cast/capture/ScreenCaptureHub.kt) & [`capture/EglSurfacePacer.kt`](../app/src/main/kotlin/com/entropic/cast/capture/EglSurfacePacer.kt): Updates `SurfaceTexture.setDefaultBufferSize(w, h)` BEFORE `VirtualDisplay.resize(w, h, dpi)` so 1080p capture allocates true native 1920×1080 buffers. Steady 30 fps GPU blit for DLNA & MSE; `<1 ms` immediate blit for AirPlay.
- [`stream/TsStreamRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TsStreamRunner.kt) & [`stream/HlsStreamProducer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/HlsStreamProducer.kt): Modern streams encode High Profile L4.1 (`KEY_MAX_B_FRAMES=0`, `KEY_LATENCY=1`, Android 12+ `KEY_VIDEO_QP_I_MAX=26` / `KEY_VIDEO_QP_P_MAX=28`) with safe fallback; `MuxProfile.MPEG_TS` (`1,799,999,984 B`) stays locked at `<=720p`, `<=3M` CBR Main L3.1; HLS playlist window is configurable (`3` fast vs `6` cushioned).
- [`stream/DlnaControl.kt`](../app/src/main/kotlin/com/entropic/cast/stream/DlnaControl.kt) & [`stream/CastLauncher.kt`](../app/src/main/kotlin/com/entropic/cast/stream/CastLauncher.kt): Modern TVs settle 700 ms before `Play`, retry `Play` up to 4× with `GetTransportInfo` + live HTTP fetch checks (fixing Samsung `500/701` *"Check your Network Settings"*), and send UPnP `Stop` + 120 ms settle BEFORE closing the HTTP server (fixing Samsung *"Check your Network Information"* on Stop).

### 3.4 Zero-Install Samsung Tizen Low-Latency Browser MSE Pipeline (Batch 2)
- [`stream/Fmp4Muxer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/Fmp4Muxer.kt): Pure-Kotlin ISO/IEC 14496-12 + 14496-15 fMP4 muxer (`ftyp` + `moov`/`avc1`/`avcC` init segment + single-frame `moof`/`mfhd`/`traf`/`tfhd`/`tfdt`/`trun` + `mdat` fragments).
- [`stream/WebSocketServerUtil.kt`](../app/src/main/kotlin/com/entropic/cast/stream/WebSocketServerUtil.kt) & [`stream/Fmp4WsStreamRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/Fmp4WsStreamRunner.kt): Pure-Kotlin RFC 6455 WebSocket server streaming live 1080p30 High QP-capped single-frame fMP4 over `/ws/cast` with bounded 4-frame drop-to-IDR queue.
- [`stream/TestStreamServer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TestStreamServer.kt): Serves pure-ES5 (Chromium M56 / Tizen 4.0 compatible) fullscreen MSE player on `/cast` with multi-range live-edge chasing (`1.08x` gentle catch-up, hard jump > 450 ms) and 3 s buffer trimming.
- [`stream/SamsungTizenLauncher.kt`](../app/src/main/kotlin/com/entropic/cast/stream/SamsungTizenLauncher.kt): Pure-Kotlin RFC 6455 TLS `:8002` / WS `:8001` remote client that caches Samsung's `data.token` after first user "Allow" press, launches `org.tizen.browser` directly to `http://<phone-ip>:8088/cast` (`NATIVE_LAUNCH` with `DEEP_LINK` fallback), and sends clean `KEY_EXIT` on Stop.

---

## 4. Next Field Verification Targets
1. **Samsung `UA40N5300` (Tizen 4.0 fw 1360):** Verify Candidate #1 `Tizen Browser Mirror (Low-Lat MSE)` opens `org.tizen.browser` after first-time "Allow" tap, saves token for silent relaunch, renders crisp 1080p at sub-400 ms glass-to-glass latency, and exits cleanly via `KEY_EXIT`; verify Candidates #2/#3 DLNA start/stop cleanly with ZERO "Check your Network Settings/Information" popups and sharp 1080p image.
2. **Andowl Q-713:** Verify AirPlay ranks #1, Sized 1h MPEG-TS ranks #2 without 6000 KB reset, and Cushioned 2s HLS (6-seg window) plays past 6 s without buffering freezes.
3. **JVC `TV-KD2`:** Verify 1080p High + QP cap produces crisp text/UI across all 3 DLNA candidates.

---

## 5. Future Batch 2 Packs (When Matching Hardware Is Available)
1. **`CastStreamingPack` (`0F5096E8`)** — Standards-compliant open Cast session where `:8009` exposes unblocked media/mirroring.
2. **`MsMicePack` (`:7250`)** — Miracast-over-Infrastructure (`MS-MICE`) open TCP negotiation where `:7250` responds in Stack Probe v2.
3. **WebOS (`:3000/:3001`) / Android TV Browser / DIAL** — Reuse the exact same `/cast` + `/ws/cast` fMP4 MSE server with lightweight TV-browser launchers.
