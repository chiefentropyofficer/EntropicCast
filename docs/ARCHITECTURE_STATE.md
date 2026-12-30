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
| **Samsung TV (`Samsung_UPnP_SDK`, Tizen 4.0 `18_KANTS_FHD` / `UA40N5300`, fw `1360`)** | UPnP `AVTransport` (`:9197`), `Tizen :8001/api/v2/` (`OS=Tizen`, `TokenAuthSupport=true`), `:8002` (WSS Remote), `:7678` (DIAL), `:8080`. `GetProtocolInfo` declares `video/mp2t` | **EntropicDirect v2 HD (`org.tizen.browser` → `/direct` + `/ws/direct`, confirmed ZERO LAG; upgraded to `1.28M px` HD WebP/JPEG + `140 ms` `q=94` crisp settle)**; **Hardened Tizen MSE (`/cast` with init-preserve + auto-fallback to `/direct`)**; **DLNA RTSP/TS/HLS** | Measured DLNA `AVPlay` buffer floor is strictly time-based (`4.4–4.6 s` of PTS); `Play` at 300 ms returned `500/701` (fixed via 700 ms settle + 4× retry + `GetTransportInfo`); `stopServer()` before UPnP `Stop` caused TCP RST popup (fixed via Stop-before-socket-close); original EntropicDirect v1 `700K px` + `q=54` RTT throttle looked blurry (fixed via v2 `1.28M px` HD + WebP + `MIN_QUALITY=70` + `140 ms` `q=94` settle); original MSE `150 ms` live-chase crashed Tizen 4.0 browser (fixed via `500 ms` gentle chase + preserved init segment + auto-fallback) |
| **Xiaomi Mi TV Stick (`MiTV-AESP0`, Android TV / Google Cast v2)** | TCP `6466, 6467` (Android TV Remote v2 TLS), `8008` (Cast Eureka HTTP), `8009` (Google Cast v2 TLS+Protobuf), `9000`. mDNS `_googlecast._tcp`, `_androidtvremote2._tcp` | **`GoogleCastV2Pack` (`:8009` TLS + Protobuf2): `#1` Cast → EntropicDirect HD Web Receiver (`84912283` / custom App ID), `#2` `CC1AD845` CORS Live 1s HLS, `#3` `CC1AD845` CORS Live TS** | Previously solved 0 candidates (`no_candidate:TRST`) because no Cast v2 pack existed; `CC1AD845` requires `OPTIONS 204` + `Access-Control-Allow-Origin: *` (implemented on `TestStreamServer`, `HlsStreamProducer`, `TsStreamRunner`) |
| **Android 14 Smart TV (`TV-KD2`, `Cling/2.0` UPnP + dynamic AirPlay + Miracast)** | Ephemeral UPnP HTTP port (`:40195` → `:44975` → changes on app switch; closes when Kindlink foregrounds), dynamic AirPlay port (no `:7100`), Miracast P2P sink. `GetProtocolInfo` declares `video/mpeg`, `video/mp4`, `video/x-matroska` | **DLNA Realtime RTSP/RTP H.264 (`:8554`, `~200 ms`, auto-quarantines cleanly to Live TS if TV ignores `rtsp://`)**; **DLNA Live TS (`video/mpeg`, `1s` GOP)**; **DLNA Fast 1s HLS**; **Universal Browser QR (`/direct`)**; **OS Wireless Display (`Settings.ACTION_CAST_SETTINGS`)** | Measured Stagefright HTTP DLNA buffer floor is `~4.0 s` of PTS; cached UPnP `controlURL` dies across Cling port hops (fixed via 1.3s SSDP refresh); Kindlink foreground shuts down Cling UPnP (flagged via `hostUnreachable` TCP timeout detection + `WifiP2pMiracastScanner`) |

---

## 3. Complete Universal Driver Store Architecture (Phases 1–6)

### 3.1 Four Shared Zero-Dependency Media Engines
1. **EntropicDirect v2 HD Zero-Buffer Canvas Engine** ([`DirectFrameProtocol.kt`](../app/src/main/kotlin/com/entropic/cast/stream/DirectFrameProtocol.kt), [`DirectFrameWsRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/DirectFrameWsRunner.kt), [`TestStreamServer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TestStreamServer.kt)):
   - `1.28M px` HD aspect-cropped capture (`1504×848` / portrait equivalent), auto-negotiated WebP (`0x03`/`0x04`) with JPEG fallback (`0x01`/`0x02`), dual-phase Motion (`q=70..92`) + `140 ms` idle crisp settle (`q=94`), 1–2 frame Paint-ACK backpressure, PLUS zero-JS `/live.mjpeg` fallback.
2. **Realtime RTSP 1.0 + RFC 6184 RTP/H.264 + RTCP SR Engine** ([`RtpH264Packetizer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/RtpH264Packetizer.kt), [`RtspH264LiveServer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/RtspH264LiveServer.kt)):
   - Hardware `MediaCodec` Annex-B → Single-NAL + FU-A RTP packetizer, SDP `profile-level-id` + `sprop-parameter-sets`, UDP + TCP `$` Interleaved delivery, immediate IDR on `PLAY`, 1 s RTCP SR, 4.5 s client-connect verification in `DlnaControl` with auto-quarantine self-heal if a DLNA renderer ignores `rtsp://`.
3. **Classic & Open-Crypto Dynamic AirPlay Mirror Engine** ([`AirPlayUdpStreamer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/AirPlayUdpStreamer.kt), [`AirPlayDynamicClient.kt`](../app/src/main/kotlin/com/entropic/cast/stream/AirPlayDynamicClient.kt)):
   - Preserves Andowl Q-713 `7000+7100` verbatim; supports dynamic-port Curve25519/Ed25519 + HAP Transient (`3939`) + AES-128-CTR on open AirPlay 2 / UxPlay sinks.
4. **Hardened fMP4 MSE + CORS Live HLS + Live/Sized MPEG-TS Engine** ([`Fmp4Muxer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/Fmp4Muxer.kt), [`HlsStreamProducer.kt`](../app/src/main/kotlin/com/entropic/cast/stream/HlsStreamProducer.kt), [`TsStreamRunner.kt`](../app/src/main/kotlin/com/entropic/cast/stream/TsStreamRunner.kt)):
   - Full `OPTIONS 204` + `Access-Control-Allow-Origin: *` CORS headers for Cast `CC1AD845`; `1s` GOP live TS (`100 ms` static refresh); Tizen 4.0 MSE crash fix (preserved init chunk, `500 ms` gentle chase, auto-redirect to `/direct` on fatal `<video>` error).

### 3.2 Ten Hermetic ConduitCube `ReceiverPack`s
1. `UniversalLinkPack` (OS Wi-Fi sync link recipes + honest FairPlay DRM gate)
2. `AirPlayClassicPack` (Classic `7000+7100`)
3. `AirPlayDynamicPack` (Dynamic open-crypto AirPlay 2 / UxPlay)
4. `GoogleCastV2Pack` (`CastV2Protocol` + `GoogleCastClient` `:8009` TLS Protobuf2 → `#1` EntropicDirect Web Receiver, `#2` `CC1AD845` CORS HLS, `#3` `CC1AD845` Live TS)
5. `BrowserMsePack` (Samsung Tizen `:8002/:8001` → `#1` EntropicDirect v2 HD, `#2` Hardened MSE)
6. `LgWebOsPack` (`LgWebOsLauncher` `:3001/:3000` SSAP + cached `client-key` → `#1` EntropicDirect v2 HD, `#2` MSE)
7. `HisenseVidaaPack` (`HisenseVidaaLauncher` `:36669` MQTT 3.1.1 TLS/TCP → EntropicDirect v2 HD)
8. `RokuEcpPack` (`RokuEcpLauncher` `:8060` `/query/apps` + deeplink → Live 1s HLS)
9. `DlnaFloorPack` (`#1` Realtime RTSP/RTP H.264, `#2` Endless Live TS, `#3` Fast 1s HLS, `#4` Legacy 1h Sized CBR TS, `#5` Cushioned 2s HLS)
10. `UniversalBrowserPack` (Offline ISO/IEC 18004 QR code via `QrMatrixEncoder` + LAN URL for any browser / Fire TV Silk / desktop)

### 3.3 Probe v2, Miracast P2P Scanner & Self-Healer
- [`probe/CastProbeEngine.kt`](../app/src/main/kotlin/com/entropic/cast/probe/CastProbeEngine.kt): Tracks `OPEN`/`REFUSED`/`TIMEOUT` to detect `hostUnreachable` cleanly; sweeps 59 Smart TV/dongle ports (including Cast, Tizen, webOS, VIDAA, Roku, CVTE/EShare); queries `:8008/setup/eureka_info` and `:8060/query/apps`.
- [`probe/NetworkDiscovery.kt`](../app/src/main/kotlin/com/entropic/cast/probe/NetworkDiscovery.kt): Includes RFC 6763 wildcard `_services._dns-sd._udp.local`.
- [`probe/WifiP2pMiracastScanner.kt`](../app/src/main/kotlin/com/entropic/cast/probe/WifiP2pMiracastScanner.kt): Non-blocking read-only `WifiP2pManager` peer scan spotting nearby Miracast / Wi-Fi Display sinks alongside OS `Settings.ACTION_CAST_SETTINGS` shortcut.
- [`conduit/MasterLogSelfHealer.kt`](../app/src/main/kotlin/com/entropic/cast/conduit/MasterLogSelfHealer.kt): Surgical quarantine & repair across DLNA RTSP rejection (`RTSP_NO_CLIENT`), Cast DashCast `LAUNCH_ERROR`, tail Range seek storms, UPnP `701`/`714`/`402`, early FIN/RST, and AirPlay RTSP cooldowns.

