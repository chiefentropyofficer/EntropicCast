# EntropicCast

Rootless, pure-Kotlin wireless display casting for Android (API 30–36, targeting 36).

> Find a wireless display, probe its real wire features, thread orthogonal constructors into a bespoke adapter, and put a live, responsive picture on it. No root, no borrowed libraries, no receiver APKs, and no brand-silo spaghetti.

## Ecosystem

EntropicCast is part of the Entropic suite:

- **[EntropicLinux](https://github.com/chiefentropyofficer/EntropicLinux)** — Android on Linux, origin of the **ConduitCube** pattern (measure feature vector → thread orthogonal slot constructors with live micro-kernels → eliminate failures → persist Master Blueprints).
- **[EntropicUI](https://github.com/chiefentropyofficer/EntropicUI)** — Entropic Home Launcher, whose top-bar Cast pill integrates with EntropicCast.
- **EntropicCast** (this repo) — Sender app and 8-slot algebraic display-adapter compiler.

## Architectural Walls

| Wall | Reason |
|---|---|
| Rootless, public Android SDK, API 30–36, targeting 36 | Works on an ordinary phone |
| Pure Kotlin and `kotlin-stdlib` only | Zero AndroidX, Compose, NDK, or third-party jars |
| One app module and process, buildable in CodeAssist on Galaxy A27 | The phone is the workshop |
| Keep files focused (~500 lines as a goal, not a hard limit) | Readable and maintainable without blocking complete engineering |
| Lawful open protocols only (never crack FairPlay or HDCP) | Blocked/encrypted displays show an unmistakable `⚠` warning sign |
| Stock receivers only (zero receiver APK installs) | Works on untouched TVs, sticks, boxes, and dongles |
| No passphrases, network names, hardware addresses, or raw logs in the repo | Private details stay private |

## Algebraic ConduitCube v2 (8 Orthogonal Slots × 3 Feature Banks)

Modeled directly after **EntropicLinux**'s 9-slot GPU Conduit Cube (`SiliconVector` → `ConduitCubeCompiler` → `EliminationChamber` → `ConduitAdapterStore`), EntropicCast replaces vertical brand silos with **three strictly orthogonal constructor banks** threaded across **8 topological slots**:

| Slot | Tag | Owned By | Responsibility |
|---|---|---|---|
| **0** | `LINK` | `LinkFeatureBank` | Physical IP / RF envelope (`SoftAP`, `5 GHz`, `2.4 GHz` RSSI cap, Direct LAN) + `W0_LINK_REACH` |
| **1** | `AUTH` | `ControlSurfaceBank` | Auth / encryption gate (Cast TLS, AirPlay Clear, AirPlay Open Crypto, Tizen Remote, webOS SSAP, VIDAA Open MQTT, Open LAN, or honest FairPlay DRM block) + `W1_PROTOCOL_FEATURE` |
| **2** | `CTRL` | `ControlSurfaceBank` | Thin protocol-feature control atom (`0F5096E8`, `CC1AD845`, `84912283`, AirPlay Classic/Dynamic, Tizen/webOS/VIDAA Browser, UPnP AVTransport, Roku ECP, Universal QR, Miracast OS) |
| **3** | `SURF` | `ControlSurfaceBank` | Translates any Control protocol into one of **5 universal RenderSurfaces** (`SURFACE_CAST_RTP`, `SURFACE_AIRPLAY_AVCC`, `SURFACE_BROWSER_DOM`, `SURFACE_MEDIA_URL_PULL`, `SURFACE_OS_MIRACAST`) + typed wire constraints (`CONSTR_*`) |
| **4** | `ENC` | `MediaPipelineBank` | **100% brand-blind** capture & hardware `MediaCodec` H.264 / HD WebP / MJPEG encoder matched strictly to `SURFACE_*` + `W2_ENCODER_CAP` |
| **5** | `CONT` | `MediaPipelineBank` | **100% brand-blind** framing & container (`Cast RTP AES-128-CTR`, `AirPlay 128B AVCC`, `EntropicDirect v2 Canvas`, `fMP4 MSE`, `RTSP/RTP H.264`, `Live/Sized MPEG-TS`, `CORS Live HLS`, `CORS Live fMP4`, `Zero-JS MJPEG`, `OS WFD`) + `W3_ENGINE_BIND` |
| **6** | `TX` | `MediaPipelineBank` | **100% brand-blind** transport & pacing (`UDP Cast RTP + RTCP ACK/NACK/PLI`, `TCP AirPlay`, `WS Paint-ACK`, `WS MSE`, `RTSP :8554`, `HTTP/1.1 CORS`, `HTTP Sized 206`) |
| **7** | `LIFE` | `ControlSurfaceBank` | Keepalive heartbeats + ordered graceful teardown (closes TV control channel **before** cutting local media sockets) |

### Universal Receiver Coverage (2015–2026)

| Receiver Family | Measured Wire Gate (`W1`) | Composed Pipelines (Ranked by Physical `DeliveryTier`) |
|---|---|---|
| **Chromecast / Xiaomi Mi TV Stick & Box / Shield / Android TV / Google TV** | `:8009` TLS + `GET_APP_AVAILABILITY` (`0F5096E8`, `CC1AD845`, `84912283`) | `#1` Stock OpenScreen **Cast Streaming (`0F5096E8`)** AES-128-CTR H.264 RTP over UDP + RTCP ACK/NACK/PLI (`~120 ms` HW decode), `#2` `CC1AD845` CORS Live HLS, `#3` `CC1AD845` CORS Live fMP4 (`/live.mp4`) — never proposes invalid `video/mp2t` |
| **Andowl Q-713 / Classic AirPlay Dongles** | `:7000` RTSP + `:7100/stream.xml` `200 OK`, `MicroStack` UPnP | `#1` Classic AirPlay `7000+7100` (`DEFAULT_720P` `bootUs` baseline preserved verbatim), `#2` Legacy `1h` Sized CBR MPEG-TS (`206` tail probe) |
| **Open AirPlay 2 / UxPlay / Dynamic** | Dynamic mDNS port + `et=0` / HAP Transient `3939` | `#1` AirPlay Dynamic (`bootUs`), `#2` AirPlay Dynamic Open-Crypto (`AES-128-CTR`) |
| **Samsung Tizen (2016–2026)** | `:8001/:8002` Tizen REST/WSS + UPnP | `#1` `SURFACE_BROWSER_DOM` → EntropicDirect v2 HD WebP/JPEG (`~80 ms`), `#2` Single-Frame fMP4 MSE, `#3` DLNA Live TS / HLS / fMP4 |
| **LG webOS (2015–2026)** | `:3001/:3000` SSAP + cached `client-key` | `#1` EntropicDirect v2 HD, `#2` Browser MSE, `#3` DLNA Live TS |
| **Hisense VIDAA (2016–2026)** | `:36669` silent `W1` MQTT `CONNACK` probe | Open MQTT → `#1` EntropicDirect v2 HD, `#2` Browser MSE; VIDAA U4+ mTLS → eliminates dead MQTT cleanly, shows **`⚠ VIDAA mTLS`** warning, threads DLNA / Universal QR |
| **Roku TVs & Players** | `:8060/query/apps` (`782875` / `883989` / `15985`) | Verified media channel → `#1` Roku ECP Fast HLS; Bare Roku → eliminates dead ECP, shows **`⚠ Roku locked`** warning, threads Universal QR + Android Miracast OS |
| **JVC / Skyworth / Cling / Generic DLNA TVs** | `ConnectionManager#GetProtocolInfo` schemes + MIMEs | RTSP advertised → `#1` Realtime RTSP/RTP H.264 (`:8554`); HTTP-only → `#1` Endless Live MPEG-TS, `#2` Fast 1s HLS, `#3` Sized 1h MPEG-TS (`206` tail probe) |
| **Any Browser / Fire TV Silk / Console / PC** | Always available (non-DRM) | Offline QR (`QrMatrixEncoder`) + LAN URL → EntropicDirect v2 HD / MSE / Zero-JS MJPEG |
| **FairPlay-Only Apple TV / VPN Blocked** | FairPlay bitmask / `100.100.*` proxy detection | Honest refusal + prominent **`⚠ Encrypted / DRM`** or **`⚠ VPN blocked`** warning badge directly on the device row & probe card |

## UI / UX Design Language (ENTROPIC // DATUM)

Shared across **EntropicLinux**, **EntropicUI**, and **EntropicCast**:

- **Surface palette:** `#111214` (ground), `#191B1E` (plate), `#0A0B0C` (well), `#2A2D32` (rule), `#474C54` (active rule) (hover plates `#22252A`; signal wash `#24E05A2B`)
- **Accents:** `#E05A2B` (signal), `#7DA678` (proven), `#D4A14A` (caution), `#C94A4A` (stop)
- **Typography:** `#ECEAE4` (ink), `#9E9C94` (secondary), `#63615A` (muted)

Redacted field notes live in [`probes/andowl_q713_summary.md`](probes/andowl_q713_summary.md) and [`docs/ARCHITECTURE_STATE.md`](docs/ARCHITECTURE_STATE.md).
