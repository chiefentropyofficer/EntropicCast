<div align="center">

<h1><img src="assets/banner.svg" alt="ENTROPIC — .: disordering the order back into disordered order :. — ENTROPIC CAST" width="880"></h1>

**Rootless, pure-Kotlin wireless display casting for stock Android — probes a receiver's real wire features, compiles a bespoke pipeline on the fly, and puts a live, responsive picture on any TV or dongle.**

![Platform](https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030--36)-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Privilege](https://img.shields.io/badge/Privilege-100%25%20Rootless-191B1E?style=flat-square&labelColor=111214&color=7DA678)
![Stack](https://img.shields.io/badge/Stack-Pure%20Kotlin%20%C2%B7%20kotlin--stdlib%20only-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Build](https://img.shields.io/badge/Build-CodeAssist%20(module.toml)-191B1E?style=flat-square&labelColor=111214&color=D4A14A)
![Receivers](https://img.shields.io/badge/Receivers-2015%E2%80%932026-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Suite Role](https://img.shields.io/badge/Suite%20Role-Wireless%20Display%20Sender-191B1E?style=flat-square&labelColor=111214&color=E05A2B)

</div>

> Find a wireless display, probe its real wire features, thread orthogonal constructors into a bespoke adapter, and put a live picture on it. EntropicCast relies on **measured protocol features** instead of vendor tables, and refuses receiver APKs, root, borrowed libraries, and DRM circumvention.

<img src="assets/rule.svg" alt="" width="880">

<a name="1-the-entropic-suite"></a>
<h2><img src="assets/sections/01.svg" alt="1. The Entropic Suite" width="880"></h2>

Modern smartphones ship with desktop-grade ARM64 silicon and a native Linux kernel, yet mobile software traps them behind stretched phone grids, remote-desktop lag, and vendor-locked casting silos. **Entropic Suite** is a trio of rootless, standalone-capable Android workstation components built to turn stock unrooted hardware into a modular Linux + Android desktop:

| Pillar | Role | Architecture Spine |
| :--- | :--- | :--- |
| **[EntropicLinux](https://github.com/chiefentropyofficer/EntropicLinux)** | Bare-metal ARM64 Linux execution & hardware conduit handler | Multi-Hydrant nodes, direct HWC/Wayland & KGSL Turnip+Zink, 9-slot GPU ConduitCube |
| **[EntropicCast](https://github.com/chiefentropyofficer/EntropicCast)** *(this repo)* | High-fidelity, low-latency wireless display sender | 8-slot algebraic ConduitCube v2, brand-blind media pipelines, open protocols only |
| **[EntropicUI](https://github.com/chiefentropyofficer/EntropicUI)** | Multi-distro + native Android desktop workspace shell | Real-time reactive sensing, pointer+keyboard with touch parity, zero-bloat modular grid |

> **EntropicCast (this repo)** runs 100% standalone with zero hard dependency on the other two. Peer features appear only when the peer app is installed (see [§7](#7-suite-integration-contracts)).

<img src="assets/rule.svg" alt="" width="880">

<a name="2-background--purpose"></a>
<h2><img src="assets/sections/02.svg" alt="2. Background &amp; Purpose" width="880"></h2>

- **The Wall in Conventional Stacks:**
  - **Brand-siloed sender code** — one vertical stack per vendor (Cast, AirPlay, Tizen, webOS, VIDAA, Roku, DLNA) that duplicates encoders, muxers, and transports in each silo.
  - **Receiver APK requirements** — mirroring that only works after installing a companion app on the TV or dongle.
  - **Hardcoded vendor heuristics** — model/firmware tables that break when a new firmware generation changes a port, app ID, or MIME whitelist (e.g. `CC1AD845` rejects `video/mp2t` with `LOAD_FAILED`; an Android 4.1 `NuPlayer` freezes on Fast HLS).
  - **Proprietary / DRM lockouts** — FairPlay-only receivers and mTLS-gated TVs silently fail instead of telling the user why.
- **The Entropic Stance:** don't ask "which brand is this?" — ask "which wire features does it answer right now?" Silent micro-kernels measure the receiver, orthogonal constructor banks compose a pipeline from the measured features, a live elimination chamber removes whatever fails, and unreachable receivers get an honest `⚠` refusal instead of a hack.

| Dimension | Vendor-Table / Companion-APK Casting | Entropic**Cast** |
| :--- | :--- | :--- |
| **Receiver identification** | Brand / model lookup tables | Measured wire gates `W0`–`W3` (ports, app availability, `GetProtocolInfo`, MQTT `CONNACK`) |
| **Architecture** | One vertical stack per brand | 3 orthogonal banks across 8 slots; media code is brand-blind |
| **New receiver family** | Re-implement encode + mux + transport | Add a thin control bank mapping to an existing `SURFACE_*` and inherit every pipeline |
| **Receiver software** | Companion APK / app install | Stock receivers only — zero installs |
| **Failure handling** | Generic "cannot connect" | Per-constructor `VERIFIED` / `ELIMINATED` state, self-healing fallback chain, typed `⚠` warnings |
| **DRM / VPN** | Silent failure or circumvention | Honest refusal; never cracks FairPlay, HDCP, or Cast TLS device attestation |
| **Persistence** | Re-pair every session | Sealed per-sink adapters plus stack-keyed Master Receiver Blueprints |

<img src="assets/rule.svg" alt="" width="880">

<a name="3-engineering-methodology"></a>
<h2><img src="assets/sections/03.svg" alt="3. Engineering Methodology" width="880"></h2>

EntropicCast is the **network/display evolution of EntropicLinux's GPU ConduitCube** (`SiliconVector` → `ConduitCubeCompiler` → `EliminationChamber` → `ConduitAdapterStore`). The cube is re-aimed from silicon to receivers: `SinkVector` → `CastCubeCompiler` → `CastEliminationChamber` → `CastAdapterStore`.

**Operational loop:**

1. **Probe** — silent wire micro-kernels `W0_LINK_REACH` → `W1_PROTOCOL_FEATURE` → `W2_ENCODER_CAP` → `W3_ENGINE_BIND` measure the link, the receiver's protocol features, the phone's encoder, and engine binding. Probing never launches a TV app.
2. **Compose** — three orthogonal banks fill **8 slots** (below).
3. **Bind** — every Control protocol is translated into one of **5 universal render surfaces**: `SURFACE_CAST_RTP`, `SURFACE_AIRPLAY_AVCC`, `SURFACE_BROWSER_DOM`, `SURFACE_MEDIA_URL_PULL`, `SURFACE_OS_MIRACAST`. Media pipelines match only the surface plus typed `CONSTR_*` wire constraints.
4. **Verify / Eliminate** — the chamber tracks `VERIFIED` / `ELIMINATED` / `AVAILABLE` per constructor; `MasterLogSelfHealer` steps failures down the ranked chain (e.g. `0F5096E8` → `CC1AD845` CORS HLS/fMP4; EntropicDirect → Browser MSE → MJPEG).
5. **Persist** — sealed primaries (with `.prev` rollback) and Master Receiver Blueprints clone across matching TV stacks.
6. **Refuse honestly** — DRM, mTLS, VPN, or locked receivers surface a `⚠` badge on the device row and probe card.

### How the Receiver Cube Is Solved From the Display's Working Feature Set

Nothing is looked up by TV brand or model. The solver (`CastCubeCompiler.compile`) works on what the receiver **demonstrably answers**:

1. **Measure → `SinkVector`.** The probe records: open TCP ports and per-port results, SSDP / UPnP description and services, AVTransport and ConnectionManager URLs, DLNA sink schemes and MIMEs from `GetProtocolInfo`, mDNS TXT records, AirPlay port, stream size, feature bits, FairPlay and HAP-pairing flags, whether `:7100/stream.xml` answers, Cast `:8009` TLS plus per-app availability (`0F5096E8`, `CC1AD845`, `84912283`), Tizen / webOS / VIDAA / Roku detection, the VIDAA MQTT state, a DRM-wall flag, and whether a VPN or proxy intercepts the LAN route.
2. **Every constructor declares a contract.** Each `CastRecipe` states what it `requires`, which `CastCapToken`s it `provides` (for example `AUTH_CAST_TLS`, `AUTH_AIRPLAY_CLEAR`, `AUTH_OPEN`), its typed wire constraints, and the silent micro-kernel (`W0`–`W3`) that proves it.
3. **Depth-first solve across the 8 slots (`LINK → AUTH → CTRL → SURF → ENC → CONT → TX → LIFE`).** Candidates are filtered by requirements against the vector and upstream tokens, plus conflict checks.
4. **Silent build kernels eliminate locally.** Before a constructor is accepted, its kernel checks the measured facts and returns a reason on failure, without touching the TV screen: `Google Cast :8009 not open`, `AirPlay 7000+7100 clear stream not confirmed`, `Tizen LAN remote (:8001/:8002) not detected`, `VIDAA :36669 blocked`, `0F5096E8 unavailable on :8009`, `Closed DRM wall blocks open LAN lane`, `VPN/Proxy intercepting local LAN route`.
5. **Surface binding keeps media brand-blind.** The Control side resolves to one of 5 render surfaces; the Media side (`ENC → CONT → TX`) is matched only to the surface plus wire constraints (for example `CC1AD845` never gets `video/mp2t`; RTSP is offered only if `GetProtocolInfo` advertised it).
6. **Emit every complete assignment as a candidate and rank honestly.** Up to 64 candidates are ranked by physical `DeliveryTier`, hardware decode, order hint, and automation tier, with no fabricated numeric scores. The search is capped at 4096 nodes and reports truncation. Assignments already eliminated by the chamber are skipped.
7. **Verify, heal, persist.** The top candidates are run live; failures are eliminated and healed down the ranked chain, and the winner is sealed per sink and cloned as a stack-keyed Master Receiver Blueprint.

Different receivers therefore solve to different families from the same code: **Google Cast Streaming, Classic or Dynamic AirPlay, DLNA (live TS, HLS, fMP4, RTSP), Roku ECP, and EntropicDirect v2 HD / Browser MSE** (web-UI casting on browser-capable TVs and sticks), or an honest `⚠` refusal when the measured facts leave nothing lawful to build.

<img src="assets/rule.svg" alt="" width="880">

<a name="4-architectural-walls"></a>
<h2><img src="assets/sections/04.svg" alt="4. Architectural Walls" width="880"></h2>

| Wall | Reason |
|---|---|
| Rootless, public Android SDK, API 30–36, targeting 36 | Works on an ordinary phone |
| Pure Kotlin and `kotlin-stdlib` only | Zero AndroidX, Compose, NDK, or third-party jars |
| One app module and process, buildable in CodeAssist on Galaxy A27 | The phone is the workshop |
| Keep files focused (~500 lines as a goal, not a hard limit) | Readable and maintainable without blocking complete engineering |
| Lawful open protocols only (never crack FairPlay or HDCP) | Blocked/encrypted displays show an unmistakable `⚠` warning sign |
| Stock receivers only (zero receiver APK installs) | Works on untouched TVs, sticks, boxes, and dongles |
| No passphrases, network names, hardware addresses, or raw logs in the repo | Private details stay private |

<img src="assets/rule.svg" alt="" width="880">

<a name="5-system-architecture"></a>
<h2><img src="assets/sections/05.svg" alt="5. System Architecture" width="880"></h2>

```mermaid
%%{init: {'theme':'base','themeVariables':{'background':'#111214','primaryColor':'#191B1E','primaryBorderColor':'#474C54','primaryTextColor':'#ECEAE4','secondaryColor':'#0A0B0C','tertiaryColor':'#0A0B0C','lineColor':'#9E9C94','textColor':'#ECEAE4','clusterBkg':'#0A0B0C','clusterBorder':'#2A2D32','edgeLabelBackground':'#111214','fontFamily':'Liberation Mono, ui-monospace, monospace','noteBkgColor':'#191B1E','noteTextColor':'#ECEAE4'}}}%%
flowchart LR
    RX[("Stock receiver<br/>TV / stick / dongle")]

    subgraph LINK["Bank 0 — LinkFeatureBank"]
        S0["Slot 0 LINK<br/>SoftAP / 5 GHz / 2.4 GHz / Direct LAN<br/>W0_LINK_REACH"]
    end

    subgraph CTRL["Banks 1-3 and 7 — ControlSurfaceBank"]
        S1["Slot 1 AUTH<br/>W1_PROTOCOL_FEATURE"]
        S2["Slot 2 CTRL<br/>protocol atom"]
        S3["Slot 3 SURF<br/>SURFACE_* + CONSTR_*"]
        S7["Slot 7 LIFE<br/>keepalive + ordered teardown"]
    end

    subgraph SURF["5 Universal RenderSurfaces"]
        R1["SURFACE_CAST_RTP"]
        R2["SURFACE_AIRPLAY_AVCC"]
        R3["SURFACE_BROWSER_DOM"]
        R4["SURFACE_MEDIA_URL_PULL"]
        R5["SURFACE_OS_MIRACAST"]
    end

    subgraph MEDIA["Banks 4-6 — MediaPipelineBank (100% brand-blind)"]
        S4["Slot 4 ENC<br/>MediaCodec H.264 / WebP / MJPEG<br/>W2_ENCODER_CAP"]
        S5["Slot 5 CONT<br/>container + W3_ENGINE_BIND"]
        S6["Slot 6 TX<br/>transport + pacing"]
    end

    S0 --> S1 --> S2 --> S3
    S3 --> R1 & R2 & R3 & R4 & R5
    R1 & R2 & R3 & R4 & R5 --> S4 --> S5 --> S6 --> RX
    S7 -. "DLNA/browser: control first; AirPlay: mirror + TEARDOWN fail-safe" .-> RX
```

| Slot | Tag | Owned By | Responsibility |
|---|---|---|---|
| **0** | `LINK` | `LinkFeatureBank` | Physical IP / RF envelope (`SoftAP`, `5 GHz`, `2.4 GHz` RSSI cap, Direct LAN) + `W0_LINK_REACH` |
| **1** | `AUTH` | `ControlSurfaceBank` | Auth / encryption gate (Cast TLS, AirPlay Clear, AirPlay Open Crypto, Tizen Remote, webOS SSAP, VIDAA Open MQTT, Open LAN, or honest FairPlay DRM block) + `W1_PROTOCOL_FEATURE` |
| **2** | `CTRL` | `ControlSurfaceBank` | Thin protocol-feature control atom (`0F5096E8`, `CC1AD845`, `84912283`, AirPlay Classic/Dynamic, Tizen/webOS/VIDAA Browser, UPnP AVTransport, Roku ECP, Universal QR, Miracast OS) |
| **3** | `SURF` | `ControlSurfaceBank` | Translates any Control protocol into one of **5 universal RenderSurfaces** + typed wire constraints (`CONSTR_*`) |
| **4** | `ENC` | `MediaPipelineBank` | **100% brand-blind** capture & hardware `MediaCodec` H.264 / HD JPEG (WebP frame types are wire-typed but encoding is disabled) / MJPEG encoder matched strictly to `SURFACE_*` + `W2_ENCODER_CAP` |
| **5** | `CONT` | `MediaPipelineBank` | **100% brand-blind** framing & container (`Cast RTP AES-128-CTR`, `AirPlay 128B AVCC`, `EntropicDirect v2 Canvas`, `fMP4 MSE`, `RTSP/RTP H.264`, `Live/Sized MPEG-TS`, `CORS Live HLS`, `CORS Live fMP4`, `Zero-JS MJPEG`, `OS WFD`) + `W3_ENGINE_BIND` |
| **6** | `TX` | `MediaPipelineBank` | **100% brand-blind** transport & pacing (`UDP Cast RTP + RTCP ACK/NACK/PLI`, `TCP AirPlay`, `WS Paint-ACK`, `WS MSE`, `RTSP :8554`, `HTTP/1.1 CORS`, `HTTP Sized 206`) |
| **7** | `LIFE` | `ControlSurfaceBank` | Keepalive heartbeats + ordered graceful teardown. Control-first ordering holds on the DLNA/browser lanes (TV control channel closes **before** local media sockets); AirPlay sessions close the mirror data socket first and rely on the fail-safe RTSP `TEARDOWN` for control |

### Core Subsystems

#### 5.1 Wire Micro-Kernels & Device Warnings (`probe/`)
- **Problem:** vendor tables go stale across firmware.
- **Mechanism:** `WireMicroKernels.kt` parses UPnP `GetProtocolInfo` schemes and MIMEs, runs silent `GET_APP_AVAILABILITY` on Cast `:8009`, probes VIDAA `:36669` for an MQTT `CONNACK`, and classifies `DisplayWarning` badges (`⚠ VPN blocked`, `⚠ Encrypted / DRM`, `⚠ VIDAA mTLS`, `⚠ AirPlay encrypted`, `⚠ Roku locked`, `⚠ Unreachable`).
- **Invariant:** probing never launches an app on the receiver.

#### 5.2 OpenScreen Cast Streaming (`0F5096E8`)
- **Problem:** stock Chromecast / Google TV receivers want the real Cast Streaming wire.
- **Mechanism:** pure-Kotlin OpenScreen implementation — Cast DeviceAuth challenge, `LAUNCH 0F5096E8`, `OFFER`/`ANSWER`, per-frame AES-128-CTR, RTP + Cast packetization, a bounded 64-frame `CastRetransmitRing`, RTCP sender reports, `CAST` ACK/NACK, and RFC 4585 PLI for IDR recovery.
- **Invariant:** `CC1AD845` never gets `video/mp2t`; it receives only CORS HLS or CORS fMP4.

#### 5.3 Composable `ConduitRuntime` & Graceful Teardown
- **Problem:** duplicated per-brand session classes and TCP-RST popups when the local server dies before the TV's control channel.
- **Mechanism:** one `ControlDriver` interface plus an atomic `ConduitSession` in [`stream/ConduitRuntime.kt`](app/src/main/kotlin/com/entropic/cast/stream/ConduitRuntime.kt), launched through `CastLauncher`.
- **Invariant:** control-first teardown on the DLNA/browser lanes, then local HTTP/WS server stop (AirPlay closes the mirror socket first; the fail-safe `TEARDOWN` covers control).

#### 5.4 Master Blueprints, Elimination Chamber & Self-Healer
- **Mechanism:** `CastAdapterStore` persists per-sink primaries and stack-keyed blueprints (`blueprints/<bpKey>.json`) for fast validated cloning across matching TV models; `CastEliminationChamber` (schema v3) records per-constructor status; `MasterLogSelfHealer` heals `CAST_STREAMING_FAILED` and `BROWSER_DIRECT_FAILED`; `SinkGlovebox` scopes per-sink quirks.

#### 5.5 Screen Capture & Encode Path
- **Mechanism:** `ScreenCaptureService` (foreground service type `mediaProjection`) feeds the refcounted `ScreenCaptureHub` (process-wide capture ownership so a revoked predecessor session can never kill the successor's foreground service), paced by `EglSurfacePacer`; `CodecToolbox` queries hardware `MediaCodec` capabilities.

<img src="assets/rule.svg" alt="" width="880">

<a name="6-coverage--capabilities-matrix"></a>
<h2><img src="assets/sections/06.svg" alt="6. Coverage &amp; Capabilities Matrix" width="880"></h2>

### Universal Receiver Coverage (2015–2026)

| Receiver Family | Measured Wire Gate (`W1`) | Composed Pipelines (Ranked by Physical `DeliveryTier`) |
|---|---|---|
| **Chromecast / Xiaomi Mi TV Stick & Box (Cast lane) / Shield / Android TV / Google TV** | `:8009` TLS + `GET_APP_AVAILABILITY` (`0F5096E8`, `CC1AD845`, `84912283`) | `#1` Stock OpenScreen **Cast Streaming (`0F5096E8`)** AES-128-CTR H.264 RTP over UDP + RTCP ACK/NACK/PLI (`~120 ms` HW decode), `#2` `CC1AD845` CORS Live HLS, `#3` `CC1AD845` CORS Live fMP4 (`/live.mp4`) — never proposes invalid `video/mp2t` |
| **Xiaomi Mi TV Stick & Box — web UI lane** | Available on shared WLANs (`AUTH_OPEN_LAN`; the QR lane is SoftAP-guarded — a direct HDMI dongle has no browser) | Universal QR + LAN URL opens the receiver's own browser → EntropicDirect v2 HD web casting (brand-blind `SURFACE_BROWSER_DOM` pipeline) |
| **Andowl Q-713 / Classic AirPlay Dongles** | `:7000` RTSP + `:7100/stream.xml` `200 OK`, `MicroStack` UPnP | `#1` Classic AirPlay `7000+7100` (`DEFAULT_720P` `bootUs` baseline preserved verbatim), `#2` Legacy `1h` Sized CBR MPEG-TS (`206` tail probe) |
| **Open AirPlay 2 / UxPlay / Dynamic** | Dynamic mDNS port + `et=0` / HAP Transient `3939` | `#1` AirPlay Dynamic (`bootUs`), `#2` AirPlay Dynamic Open-Crypto (`AES-128-CTR`) |
| **Samsung Tizen (2016–2026)** | `:8001/:8002` Tizen REST/WSS + UPnP | `#1` `SURFACE_BROWSER_DOM` → EntropicDirect v2 HD JPEG (`~80 ms`; WebP frame types are wire-typed but encoding is disabled pending a Tizen 4.0 software-decode artifact fix), `#2` Single-Frame fMP4 MSE, `#3` DLNA Live TS / HLS / fMP4 |
| **LG webOS (2015–2026)** | `:3001/:3000` SSAP + cached `client-key` | `#1` EntropicDirect v2 HD, `#2` Browser MSE, `#3` DLNA Live TS |
| **Hisense VIDAA (2016–2026)** | `:36669` silent `W1` MQTT `CONNACK` probe | Open MQTT → `#1` EntropicDirect v2 HD, `#2` Browser MSE; VIDAA U4+ mTLS → eliminates dead MQTT cleanly, shows **`⚠ VIDAA mTLS`** warning, threads DLNA / Universal QR |
| **Roku TVs & Players** | `:8060/query/apps` (`782875` / `883989` / `15985`) | Verified media channel → `#1` Roku ECP Fast HLS; Bare Roku → eliminates dead ECP, shows **`⚠ Roku locked`** warning, threads Universal QR + Android Miracast OS |
| **JVC / Skyworth / Cling / Generic DLNA TVs** | `ConnectionManager#GetProtocolInfo` schemes + MIMEs | RTSP advertised → `#1` Realtime RTSP/RTP H.264 (`:8554`); HTTP-only → `#1` Endless Live MPEG-TS, `#2` Fast 1s HLS, `#3` Sized 1h MPEG-TS (`206` tail probe) |
| **Any Browser / Fire TV Silk / Console / PC** | Always available (non-DRM) | Offline QR (`QrMatrixEncoder`) + LAN URL → EntropicDirect v2 HD / MSE / Zero-JS MJPEG |
| **FairPlay-Only Apple TV / VPN Blocked** | AirPlay `et`-flags / FairPlay indicators; behavioral VPN-intercept heuristic (open-but-HTTP-dead sweep pattern) plus a `100.64.0.0/10` CGNAT check on the **phone's own link** | Honest refusal + prominent **`⚠ Encrypted / DRM`** or **`⚠ VPN blocked`** warning badge directly on the device row & probe card |

<img src="assets/rule.svg" alt="" width="880">

<a name="7-suite-integration-contracts"></a>
<h2><img src="assets/sections/07.svg" alt="7. Suite Integration Contracts" width="880"></h2>

**Standalone Mode.** EntropicCast is a full sender on its own: launcher activity `.ui.MainActivity` discovers, probes, seals, and casts. It needs no peer app.

**Paired with EntropicUI** (`com.entropic.ui`) — implemented contracts, all in [`bridge/`](app/src/main/kotlin/com/entropic/cast/bridge/CastBridgeContract.kt):

| Surface | Contract |
| :--- | :--- |
| **Permission** | `com.entropic.cast.permission.CONTROL_CAST` (`signature`) gates the provider, stop receiver, and trampoline |
| **State provider** | `content://com.entropic.cast.provider/state` — read-only cursor; `ContentResolver.notifyChange` pushes phase changes (`IDLE` / `PROBING` / `CASTING` / `PAUSED` / `ERROR`) to EntropicUI's top-bar **Cast pill** |
| **Control calls** | `ContentProvider.call()` methods `check_wifi`, `scan_devices`, `probe_and_solve`, `start_cast`, `stop_cast`, `save_cast`, `get_state` — the 7-step Cast dropdown in EntropicUI |
| **Consent handoff** | `start_cast` returns a `PendingIntent` for the *foreground* EntropicUI to launch `CastPermissionTrampolineActivity` (the provider cannot start activities from `call()` on Android 10+) |
| **Intents** | `com.entropic.cast.action.OPEN_PICKER` (opens the picker) and `com.entropic.cast.action.STOP_CAST` (`CastStopReceiver`) |
| **Errors** | Structured plain-English payloads with a 1-tap fix (`OPEN_WIFI`, `DISABLE_VPN`, `RETRY`, `OPEN_APP`); no raw shell text crosses the bridge |

**Paired with EntropicLinux** (`com.entropic.linux`) — **no direct IPC.** EntropicCast acts as the external-display projection lane for Linux sessions by virtue of screen capture: EntropicLinux composes guest pixels through Android HWC, and `ScreenCaptureService` (`MediaProjection`) projects them like any other Android content. EntropicLinux's `1080p Cast / Monitor` and `Cast 16:10 Workstation` display presets size the surface for that lane. Any code-level Linux ↔ Cast handoff is **not implemented** today.

<img src="assets/rule.svg" alt="" width="880">

<a name="8-design-language-entropic--datum"></a>
<h2><img src="assets/sections/08.svg" alt="8. Design Language (ENTROPIC // DATUM)" width="880"></h2>

<img src="assets/datum-palette.svg" alt="ENTROPIC // DATUM palette" width="880">

- **Surfaces:** `#111214` ground · `#191B1E` plate · `#0A0B0C` well · `#22252A` hover · `#2A2D32` rule · `#474C54` active rule
- **Accents:** `#E05A2B` signal (`#24E05A2B` wash) · `#7DA678` proven · `#D4A14A` caution · `#C94A4A` stop
- **Ink:** `#ECEAE4` primary · `#9E9C94` secondary · `#63615A` muted

**In-repo implementation:** `ui/datum/DatumTokens.kt`, `DatumDrawables.kt`, `DatumAnchors.kt`, `CastNavBar.kt`, plus `res/values/colors.xml`.

<img src="assets/rule.svg" alt="" width="880">

<a name="9-repository-layout--building"></a>
<h2><img src="assets/sections/09.svg" alt="9. Repository Layout &amp; Building" width="880"></h2>

```text
EntropicCast/
├── app/
│   ├── module.toml                      # CodeAssist build definition (no Gradle files)
│   └── src/
│       ├── main/kotlin/com/entropic/cast/
│       │   ├── bridge/    # EntropicUI IPC: provider, contract, runtime, consent trampoline, stop receiver
│       │   ├── capture/   # MediaProjection service, capture engine/hub, EGL pacer
│       │   ├── codec/     # MediaCodec toolbox
│       │   ├── conduit/   # CastCubeCompiler, SinkVector, Elimination Chamber, AdapterStore, Glovebox, self-healer
│       │   │   └── banks/ # LinkFeatureBank, ControlSurfaceBank, MediaPipelineBank
│       │   ├── probe/     # Wire micro-kernels, LAN/P2P scanners, handshake tester
│       │   ├── stream/    # Protocol clients, muxers, runners: Cast, AirPlay, DLNA, Tizen, webOS, VIDAA, Roku, HLS, fMP4, TS
│       │   ├── sink/ net/ log/ diag/ model/
│       │   └── ui/        # MainActivity, dialogs, QR encoder, datum/ design system
│       ├── main/res/ + AndroidManifest.xml
│       └── test/kotlin/   # Plain-JVM verification gates: conduit, probe, stream protocols
├── docs/ARCHITECTURE_STATE.md
├── probes/andowl_q713_summary.md
└── scripts/run_jvm_tests.sh  # One-command JVM gate: compile main+test vs a real android.jar, run every suite
```

### Build Contract
- **Package ID:** `com.entropic.cast` (`versionName 0.1.0-probe`, `versionCode 1`)
- **SDK / Java:** `minSdk 30`, `compileSdk 36`, `targetSdk 36`, Java 8
- **Dependencies:** `kotlin-stdlib` only — no NDK, no AndroidX, no third-party jars
- **Build Environment:** Android CodeAssist via `app/module.toml`. The `.platform/` directory holds CodeAssist workspace metadata, including a Gradle compatibility backup.
- **Recommended Host Settings:** Grant Nearby Devices / Location (Wi-Fi discovery and SSID reads on API 33–36), notifications (foreground service), and the MediaProjection consent prompt at cast time.

<img src="assets/rule.svg" alt="" width="880">

<a name="10-deep-dive-docs--status"></a>
<h2><img src="assets/sections/10.svg" alt="10. Deep-Dive Docs &amp; Status" width="880"></h2>

- [`docs/ARCHITECTURE_STATE.md`](docs/ARCHITECTURE_STATE.md) — verified baselines, ConduitCube v2 phases, and measured failure modes.
- [`probes/andowl_q713_summary.md`](probes/andowl_q713_summary.md) — redacted field notes for the Andowl Q-713 SoftAP dongle.
- Sibling repos: [EntropicLinux](https://github.com/chiefentropyofficer/EntropicLinux) · [EntropicUI](https://github.com/chiefentropyofficer/EntropicUI).
