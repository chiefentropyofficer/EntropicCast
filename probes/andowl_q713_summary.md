# Andowl Q-713 — Redacted Probe & Field Summary

> Redacted per EntropicCast Spec v5 Section 2: no passphrases, network names (SSIDs), MAC addresses, local/device IP addresses, or raw logs are stored in this repository.

## Device & Radio Baseline (Measured)

| Subsystem | Observation | Evidence |
|---|---|---|
| Target unit | Andowl **Q-713** (owner-confirmed label) | Owner direction |
| Radio | 2.4 GHz SoftAP; no internet validation (requires process/network binding on Android) | Measured |
| AirPlay service | TCP `7000` answers RTSP (`AirPlay/220.68`, `AppleTV3,2`, encryption type `0`); TCP `7100` accepts classic mirroring `POST /stream` | Measured |
| DLNA service | TCP `60099` MediaRenderer (`AVTransport`, `ConnectionManager`, `RenderingControl`) | Measured |
| DLNA user agent | `Mozilla/5.0 (Linux; U; Android 4.1.1; zh-tw; A210 Build/JRO03H)` (Stagefright/WebKit) | Measured |
| Dead ends | UDP `42030`/`42031` never polled (`answered=0`); SoftAP ports `554`, `7236`, `7250`, `8080`, `10123` reset | Measured |

## Streaming Lane Verdicts (28 December 2026)

### AirPlay Classic (`TCP 7100`) — Primary Mirroring Lane
- Started immediately with zero buffering spinner.
- Rendered **2,500+ frames** cleanly (~83 s session) until manually stopped.
- Zero bytes received back on TCP `7100` and zero polls answered on UDP `7010` during this session; receiver still rendered frames continuously.
- Candidate for Stage 1 (*Honest Wire*): test `7100` without `7000` RTSP handshake (D4), consume `GET /stream.xml` body (D3), filter `BUFFER_FLAG_CODEC_CONFIG` (D2), unify session clock (D1).

### DLNA HLS (`TCP 60099`, `/live.m3u8`) — Fallback Viewing Lane
- ~10–15 s startup delay (6 × 2 s segment live-start cushion). *(Historical measurement from 28 December 2026 — the HLS presets have since been retuned; current code ships 1 s segments × 2 start / window 3 for Fast HLS and 2 s segments × 3–4 start / window 6 for cushioned/DLNA lanes, see `MediaPipelineBank`.)*
- Rendered **2,500+ frames** cleanly until manually stopped.
- Cannot meet `< 125 ms` mirroring target due to receiver read-ahead buffering.

### DLNA MPEG-TS (`TCP 60099`, `/stream.ts`) — Finalized Fallback Viewing Lane
- **A/B experiment (`TS-SIZED` vs `TS-TIMED`):**
  - `TS-TIMED` (no `Content-Length`, 700 ms PTS lead, PCR every frame, codec-config filtered): **0 frames**, 5 × 3,000 KB buffering cycles; `GetPositionInfo` stuck at `0:00:00 / 0:00:00`; no `Range:` tail probe sent. **Removed.**
  - `TS-SIZED` (declared `Content-Length`, DIDL `size` & `duration`, PID `0x1FFF` null-packet CBR padding @ 4 Mbps): receiver sent head probe → tail `Range:` probe (~188 KB from EOF) → main stream, computed duration, rendered **1,000+ frames** cleanly until declared 60 s EOF.
- **Finalized 1-hour profile (`3600 s`, `1,799,999,984` B @ 4 Mbps, multiple of `188` B, `< 2^31` B):**
  - Streamed **~88.3 MB** at steady **3.95–4.04 Mbps** (`nullPct ≈ 72–75%`, `maxBlockedWriteMs = 1–2 ms`).
  - Rendered **4,600+ frames (2m 30s+)** on the TV with no crash and clean `Stop -> HTTP 200`.
  - Measured receiver internal FIFO buffer floor: **~14–15 s** (matches HLS; viewing-only fallback).
