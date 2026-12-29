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

## Verified Lanes (Andowl Q-713)

| Lane | Route | Status | Evidence |
|---|---|---|---|
| **Primary: AirPlay Classic (`7100`)** | SoftAP, `POST /stream`, 128-byte AVCC records on TCP `7100` | Immediate start, **2,500+ frames** with test pattern | Measured |
| **Fallback: DLNA HLS (`60099`)** | SoftAP, SOAP AVTransport, 2 s segments (`/live.m3u8`) | ~10–15 s start cushion, **2,500+ frames** | Measured (viewing only) |
| **Fallback: DLNA MPEG-TS (`60099`)** | SoftAP, SOAP AVTransport, `/stream.ts` (1-hour declared length @ 4 Mbps, PID `0x1FFF` CBR padding) | ~15 s buffer, **4,600+ frames (2m 30s+)** | Measured (viewing only) |
| **Reference: RTP/6184** | LAN, RFC 6184 UDP to `ffplay` / `EntropicSink-Lite` | Planned (Stage 3) | — |

Redacted measurement notes live in [`probes/andowl_q713_summary.md`](probes/andowl_q713_summary.md).

## ConduitCube-Inspired 7-Slot Adapter Model

Adapted from `com.entropic.linux.conduit` (`CtorRecipe`, `SiliconPack`, `ConduitCubeCompiler`, `EliminationChamber`, `ConduitAdapterStore`, `GloveboxIo`):

| Slot | Responsibility |
|---|---|
| **1. Link** | Reachability & Network binding (Wi-Fi LAN, unvalidated SoftAP binding, Wi-Fi Direct if open) |
| **2. Trust** | Open access or documented pairing (no FairPlay/HDCP cracking) |
| **3. Talk** | Control / signaling protocol (classic AirPlay HTTP on 7000/7100, DLNA/UPnP on 60099, open Sink protocol) |
| **4. Video** | Encoding pipeline (`MediaCodec` H.264, Baseline, 720p30) |
| **5. Pack** | Framing / containerization (128-byte AVCC, RTP RFC 6184, MPEG-TS, HLS, fMP4) |
| **6. Send** | Delivery channel (bounded TCP, paced UDP, HTTP segments, WebSocket) |
| **7. Sustain** | Liveness, key-frame recovery, teardown, and per-receiver quirk containment |

## UI / UX Design Language

Shared across **EntropicLinux**, **EntropicUI**, and **EntropicCast**:

- **Surface palette:** `#090D12` (bg), `#111720` (surface), `#18212E` (elevated), `#233042` (border)
- **Accents:** `#00E5FF` (cyan, active/primary), `#F59E0B` (amber, probing/warning), `#10B981` (emerald, connected/proven), `#EF4444` (crimson, failed/blocked)
- **Typography:** `#F1F5F9` (primary), `#8B9BB0` (secondary), `#55657A` (muted)

## Status

Active development following **EntropicCast Design and Implementation Specification v5**:

- **Completed:** Unified single-timeline logger (`SessionTimeline`), receiver diagnostics (`DlnaMonitor`, `TsStreamRunner`), finalized 1-hour `MPEG-TS` (`/stream.ts`), `TS-TIMED` experiment removed, `.platform/` untracked, `TestStreamServer.kt` split into focused modules under 500 lines.
- **Next:** Stage 1 (*Honest Wire* — D3, D2, D1, D4 single-variable fixes + Sight Gate 4-character test-frame code), then Stage 2 (*Real Screen* — `MediaProjection` + `VirtualDisplay`).
