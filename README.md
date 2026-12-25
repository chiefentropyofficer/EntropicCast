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
| Files under 500 lines | Easy to read and maintain |
| No cracking FairPlay or HDCP | We work through open doors |
| Standard formats where they exist | Testable against other tools |
| Receiver companion (`EntropicSink-Lite`) in its own repo | Each side stays simple |
| No passphrases, network names, or raw logs in the repo | Private details stay private |

## Targets

1. A moving picture on the **Andowl Q-173**, if it offers any lawful open route — or a clear recorded reason if it does not.
2. A reference lane where we control both ends: **laptop first**, then the **JVC television**.
3. Delay under **~125 ms** in typical use (measured with method, typical + worst 5%).
4. **Ten steady minutes** on every receiver we call working.
5. A new receiver added by writing a piece or two, with the core left alone.

## ConduitCube-Inspired 7-Slot Adapter Model

Adapted from `com.entropic.linux.conduit` (`CtorRecipe`, `SiliconPack`, `ConduitCubeCompiler`, `EliminationChamber`, `ConduitAdapterStore`, `GloveboxIo`):

| Slot | Responsibility |
|---|---|
| **1. Link** | Network / transport reachability (Wi-Fi LAN, receiver hotspot without internet via `NET_CAPABILITY_INTERNET` opt-out, Wi-Fi Direct if open) |
| **2. Trust** | Auth / pairing / capability handshake (no FairPlay/HDCP cracking) |
| **3. Talk** | Control / signaling protocol (RTSP/WFD on TCP 7236, AirPlay-style HTTP on 7000/7100, DLNA/UPnP on 60099, or open Sink protocol) |
| **4. Video** | Encoding pipeline (`MediaCodec` H.264, starting at 720p30 @ ~4 Mbps) |
| **5. Pack** | Framing / containerization (RTP, MPEG-TS, fMP4/HTTP, raw Annex-B) |
| **6. Send** | Delivery channel (UDP, TCP, HTTP chunked/WS) |
| **7. Sustain** | Keepalive, stale-frame dropping, IDR recovery, and per-receiver quirk containment |

Each solved receiver combination is persisted with the previous known-good configuration kept for rollback.

## Known Receiver Measurements

| Finding | Source |
|---|---|
| Stock casting from both phones reached the Andowl on 2.4 GHz | Measured |
| Andowl connected in to TCP 7236 on the phone | Measured |
| Video travelled over UDP to receiver port 42030 | Measured |
| On its own hotspot, port 7000 answers AirPlay-style requests; port 7100 stays silent | Measured (hotspot probe) |
| A media renderer (DLNA) answers on port 60099 | Measured (hotspot probe) |
| A successful TCP connection does not prove a usable service exists | Measured (hotspot probe) |
| Android may drop a network that has no internet | Observed on Honor, reported |
| HDCP may not be needed | Inferred |
| Whether Andowl will dial an ordinary app | Unknown |
| Whether AirPlay mirroring works without FairPlay | Unknown |

## UI / UX Design Language

Shared across **EntropicLinux**, **EntropicUI**, and **EntropicCast**:

- **Surface palette:** `#090D12` (bg), `#111720` (surface), `#18212E` (elevated), `#233042` (border)
- **Accents:** `#00E5FF` (cyan, active/primary), `#F59E0B` (amber, probing/warning), `#10B981` (emerald, connected/proven), `#EF4444` (crimson, failed/blocked)
- **Typography:** `#F1F5F9` (primary), `#8B9BB0` (secondary), `#55657A` (muted)

## Status

Repository initialized with README. Implementation proposal prepared; waiting for further directives before writing app code.
