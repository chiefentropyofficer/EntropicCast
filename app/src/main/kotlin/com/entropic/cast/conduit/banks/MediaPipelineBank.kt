package com.entropic.cast.conduit.banks

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastProbeKernelId
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.FeatureConstructorBank
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.PackContainer
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.MuxProfile

/**
 * Bank 3 (Slots 4:ENCODER, 5:CONTAINER, 6:TRANSPORT) — ONE single 100% BRAND-BLIND media pipeline bank.
 *
 * ZERO brand names, ZERO TV OS checks, ZERO copy-pasted vertical silos!
 * Every constructor matches strictly against the 5 universal `SURFACE_*` tokens, typed `CONSTR_*`
 * wire constraints, and local `MediaCodec` hardware capabilities verified by `W2_ENCODER_CAP`.
 *
 * Adding any new TV control protocol in [ControlSurfaceBank] automatically inherits EVERY compatible
 * media pipeline here without writing a single line of video/container/transport code.
 */
object MediaPipelineBank : FeatureConstructorBank {
    override val bankId = "bank_media_pipeline"
    override val label = "Brand-Blind Media Pipeline Constructors"

    override fun matches(vec: SinkVector): Boolean = vec.targetHost.isNotBlank() && !vec.proxyIntercepted

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.VIDEO -> encoderRecipes()
        CastSlot.PACK -> containerRecipes()
        CastSlot.SEND -> transportRecipes()
        else -> emptyList()
    }

    private fun encoderRecipes(): List<CastRecipe> = listOf(
        // --- Surface S1 (Cast Streaming RTP) & S3 (MSE) & S4 (RTSP / fMP4 HTTP): H.264 Annex-B 0-B-frame ---
        CastRecipe(
            id = "ENC_H264_1080P30_HIGH_0B",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "1080p30 6M High (0 B-frames)",
            shortLabelTag = "1080p30 High",
            description = "1920x1080@30 6 Mbps High L4.1, 1s GOP, 0 B-frames, IDR on demand.",
            orderHint = 98,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    v.encoderMaxWidth >= 1920 && v.encoderMaxHeight >= 1080 &&
                    (CastCapToken.SURFACE_CAST_RTP in caps ||
                        CastCapToken.SURFACE_BROWSER_DOM in caps ||
                        (CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                            (CastCapToken.CONSTR_SUPPORTS_RTSP in caps || CastCapToken.CONSTR_SUPPORTS_FMP4_HTTP in caps)))
            },
            provides = setOf(CastCapToken.ENC_H264_ANNEXB, CastCapToken.ENC_1080P),
            params = mapOf(
                "width" to "1920", "height" to "1080", "fps" to "30",
                "bitrateBps" to "6000000", "iFrameSec" to "1", "bitrateMode" to "vbr", "profile" to "high"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_H264_720P30_MAIN_0B",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "720p30 4.5M Main (0 B-frames)",
            shortLabelTag = "720p30 Main",
            description = "1280x720@30 4.5 Mbps Main L3.1, 1s GOP, 0 B-frames — universally decodable on sticks & TVs.",
            orderHint = 92,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    (CastCapToken.SURFACE_CAST_RTP in caps ||
                        CastCapToken.SURFACE_BROWSER_DOM in caps ||
                        (CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                            (CastCapToken.CONSTR_SUPPORTS_RTSP in caps || CastCapToken.CONSTR_SUPPORTS_FMP4_HTTP in caps)))
            },
            provides = setOf(CastCapToken.ENC_H264_ANNEXB, CastCapToken.ENC_720P),
            params = mapOf(
                "width" to "1280", "height" to "720", "fps" to "30",
                "bitrateBps" to "4500000", "iFrameSec" to "1", "bitrateMode" to "vbr", "profile" to "main"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),

        // --- Surface S2 (Native AirPlay AVCC): Exact verified AirPlayVideoProfiles ---
        CastRecipe(
            id = "ENC_AIRPLAY_720P30_DEFAULT",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = AirPlayVideoProfile.DEFAULT_720P.label,
            shortLabelTag = AirPlayVideoProfile.DEFAULT_720P.label,
            description = "1280x720@30 4 Mbps VBR AVCC — verified default for AirPlay hardware decoders.",
            orderHint = 100,
            requires = { v, caps -> v.hasHwAvcEncoder && CastCapToken.SURFACE_AIRPLAY_AVCC in caps },
            provides = setOf(CastCapToken.ENC_H264_AVCC, CastCapToken.ENC_720P),
            videoProfile = AirPlayVideoProfile.DEFAULT_720P,
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_AIRPLAY_1080P30",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = AirPlayVideoProfile.DEFAULT_1080P.label,
            shortLabelTag = AirPlayVideoProfile.DEFAULT_1080P.label,
            description = "1920x1080@30 6 Mbps VBR AVCC for 1080p AirPlay receivers.",
            orderHint = 90,
            requires = { v, caps ->
                v.hasHwAvcEncoder && CastCapToken.SURFACE_AIRPLAY_AVCC in caps &&
                    v.encoderMaxWidth >= 1920 && v.encoderMaxHeight >= 1080
            },
            provides = setOf(CastCapToken.ENC_H264_AVCC, CastCapToken.ENC_1080P),
            videoProfile = AirPlayVideoProfile.DEFAULT_1080P,
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_AIRPLAY_720P30_BASELINE",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = AirPlayVideoProfile.BASELINE_720P.label,
            shortLabelTag = AirPlayVideoProfile.BASELINE_720P.label,
            description = "1280x720@30 Baseline L3.1 compatibility floor for constrained AirPlay decoders.",
            orderHint = 70,
            requires = { v, caps -> v.hasHwAvcEncoder && CastCapToken.SURFACE_AIRPLAY_AVCC in caps },
            provides = setOf(CastCapToken.ENC_H264_AVCC, CastCapToken.ENC_720P, CastCapToken.ENC_BASELINE),
            videoProfile = AirPlayVideoProfile.BASELINE_720P,
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),

        // --- Surface S3 (Browser DOM): EntropicDirect v2 HD Bitmap & Ultra-Compat MJPEG ---
        // Recipe ID retains "_WEBP_" for persisted chamber/blueprint compatibility; v2 runner sends JPEG only.
        CastRecipe(
            id = "ENC_DIRECT_HD_WEBP_SETTLE",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "HD Direct Push + Crisp Settle (JPEG)",
            shortLabelTag = "HD JPEG",
            description = "1.28M px aspect-cropped motion + 140ms q=96 crisp settle frame (JPEG).",
            orderHint = 100,
            requires = { _, caps -> CastCapToken.SURFACE_BROWSER_DOM in caps },
            provides = setOf(CastCapToken.ENC_DIRECT_BITMAP, CastCapToken.ENC_1080P),
            params = mapOf("width" to "1504", "height" to "848", "fps" to "30"),
            probeKernel = CastProbeKernelId.NONE
        ),
        CastRecipe(
            id = "ENC_MJPEG_COMPAT",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "Zero-JS MJPEG Frame Stream",
            shortLabelTag = "MJPEG",
            description = "Multipart JPEG frames for legacy 2015 browsers lacking WebSocket or MSE.",
            orderHint = 40,
            requires = { _, caps -> CastCapToken.SURFACE_BROWSER_DOM in caps },
            provides = setOf(CastCapToken.ENC_MJPEG_BITMAP, CastCapToken.ENC_720P),
            params = mapOf("width" to "1280", "height" to "720", "fps" to "20"),
            probeKernel = CastProbeKernelId.NONE
        ),

        // --- Surface S4 (Media URL Pull): HLS & MPEG-TS Hardware Encoders ---
        CastRecipe(
            id = "ENC_PULL_HLS_1080P30",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "1080p30 6M High (HLS)",
            shortLabelTag = "1080p30 HLS",
            description = "1920x1080@30 6 Mbps High L4.1, 1s GOP for HLS segments.",
            orderHint = 90,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    v.encoderMaxWidth >= 1920 && v.encoderMaxHeight >= 1080 &&
                    CastCapToken.SURFACE_MEDIA_URL_PULL in caps && CastCapToken.CONSTR_SUPPORTS_HLS in caps
            },
            provides = setOf(CastCapToken.ENC_H264_HLS, CastCapToken.ENC_1080P),
            params = mapOf(
                "width" to "1920", "height" to "1080", "fps" to "30",
                "bitrateBps" to "6000000", "iFrameSec" to "1", "bitrateMode" to "vbr", "profile" to "high"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_PULL_HLS_720P30",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "720p30 4M Main (HLS Compat)",
            shortLabelTag = "720p30 HLS",
            description = "1280x720@30 4 Mbps Main L3.1, 1s GOP for HLS segments.",
            orderHint = 84,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    CastCapToken.SURFACE_MEDIA_URL_PULL in caps && CastCapToken.CONSTR_SUPPORTS_HLS in caps
            },
            provides = setOf(CastCapToken.ENC_H264_HLS, CastCapToken.ENC_720P),
            params = mapOf(
                "width" to "1280", "height" to "720", "fps" to "30",
                "bitrateBps" to "4000000", "iFrameSec" to "1", "bitrateMode" to "vbr", "profile" to "main"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_PULL_TS_1080P30_CBR",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "1080p30 6M High (Live TS)",
            shortLabelTag = "1080p30 TS",
            description = "1920x1080@30 6 Mbps High L4.1, 1s GOP for modern MPEG-TS renderers.",
            orderHint = 90,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    v.encoderMaxWidth >= 1920 && v.encoderMaxHeight >= 1080 &&
                    CastCapToken.SURFACE_MEDIA_URL_PULL in caps && CastCapToken.CONSTR_SUPPORTS_TS_LIVE in caps
            },
            provides = setOf(CastCapToken.ENC_H264_CBR_TS, CastCapToken.ENC_1080P),
            params = mapOf(
                // R8-L6: was "vbr" — the recipe id/title/ENC_H264_CBR_TS token all claim CBR
                // (and the TS muxer pads to the declared 4/6 Mbps wire rate), so the encoder
                // must actually be CBR like its 720p sibling, not VBR.
                "width" to "1920", "height" to "1080", "fps" to "30",
                "bitrateBps" to "6000000", "iFrameSec" to "1", "bitrateMode" to "cbr", "profile" to "high"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),
        CastRecipe(
            id = "ENC_PULL_TS_720P30_CBR",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "720p30 4M CBR (TS Compat)",
            shortLabelTag = "720p30 CBR",
            description = "1280x720@30 4 Mbps strict CBR for legacy & modern MPEG-TS renderers.",
            orderHint = 82,
            requires = { v, caps ->
                v.hasHwAvcEncoder &&
                    CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    (CastCapToken.CONSTR_SUPPORTS_TS_LIVE in caps || CastCapToken.CONSTR_SUPPORTS_TS_SIZED in caps)
            },
            provides = setOf(CastCapToken.ENC_H264_CBR_TS, CastCapToken.ENC_720P),
            params = mapOf(
                "width" to "1280", "height" to "720", "fps" to "30",
                "bitrateBps" to "4000000", "iFrameSec" to "1", "bitrateMode" to "cbr", "profile" to "main"
            ),
            probeKernel = CastProbeKernelId.W2_ENCODER_CAP
        ),

        // --- Surface S5 (OS Miracast): System passthrough ---
        CastRecipe(
            id = "ENC_OS_WFD_NATIVE",
            slot = CastSlot.VIDEO,
            bankId = bankId,
            title = "Android OS Hardware WFD Encoder",
            shortLabelTag = "OS WFD",
            description = "System-managed hardware Miracast capture & encoding.",
            orderHint = 35,
            requires = { _, caps -> CastCapToken.SURFACE_OS_MIRACAST in caps },
            provides = setOf(CastCapToken.ENC_PASSTHROUGH_OS, CastCapToken.ENC_1080P),
            params = mapOf("width" to "1920", "height" to "1080", "fps" to "30")
        )
    )

    private fun containerRecipes(): List<CastRecipe> = listOf(
        // S1: OpenScreen Cast Streaming Encrypted RTP
        CastRecipe(
            id = "CONT_CAST_RTP_AES_CTR",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Cast Streaming RTP (AES-128-CTR)",
            shortLabelTag = "Native H.264 RTP (~120ms)",
            description = "OpenScreen Cast RTP framing + per-frame AES-128-CTR encryption over UDP.",
            orderHint = 100,
            requires = { _, caps ->
                CastCapToken.SURFACE_CAST_RTP in caps && CastCapToken.ENC_H264_ANNEXB in caps
            },
            provides = setOf(CastCapToken.CONT_CAST_RTP_AES),
            packContainer = PackContainer.CAST_RTP_AES_CTR,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),

        // S2: Native AirPlay 128B AVCC Framing (Classic bootUs / Q32.32, Dynamic clear / AES-CTR)
        CastRecipe(
            id = "CONT_AIRPLAY_128B_BOOTUS",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "AirPlay 128B AVCC (bootUs)",
            shortLabelTag = "AVCC (bootUs)",
            description = "Standard 128-byte AirPlay mirror framing with monotonic microsecond timestamps.",
            orderHint = 100,
            requires = { _, caps ->
                CastCapToken.SURFACE_AIRPLAY_AVCC in caps &&
                    CastCapToken.ENC_H264_AVCC in caps &&
                    CastCapToken.CONSTR_AIRPLAY_ENCRYPT_VIDEO !in caps
            },
            provides = setOf(CastCapToken.CONT_AIRPLAY_128B),
            params = mapOf("tsMode" to "bootUs"),
            useQ3232Timestamps = false,
            packContainer = PackContainer.AIRPLAY_128_AVCC,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_AIRPLAY_128B_Q3232",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "AirPlay 128B AVCC (Q32.32 NTP)",
            shortLabelTag = "AVCC (Q32.32)",
            description = "128-byte AirPlay mirror framing with Q32.32 NTP timestamps for strict receivers.",
            orderHint = 85,
            requires = { _, caps ->
                CastCapToken.SURFACE_AIRPLAY_AVCC in caps &&
                    CastCapToken.CONSTR_CLASSIC_7100 in caps &&
                    CastCapToken.ENC_H264_AVCC in caps
            },
            provides = setOf(CastCapToken.CONT_AIRPLAY_128B),
            params = mapOf("tsMode" to "q3232"),
            useQ3232Timestamps = true,
            packContainer = PackContainer.AIRPLAY_128_AVCC,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_AIRPLAY_DYN_AES_CTR",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "AirPlay 128B AVCC (AES-128-CTR)",
            shortLabelTag = "Open-Crypto (AES-CTR)",
            description = "128-byte AirPlay AVCC framing with continuous AES-128-CTR video payload cipher.",
            orderHint = 90,
            requires = { _, caps ->
                CastCapToken.SURFACE_AIRPLAY_AVCC in caps &&
                    CastCapToken.CONSTR_AIRPLAY_ENCRYPT_VIDEO in caps &&
                    CastCapToken.ENC_H264_AVCC in caps
            },
            provides = setOf(CastCapToken.CONT_AIRPLAY_128B),
            params = mapOf("encryptVideo" to "true", "tsMode" to "bootUs"),
            useQ3232Timestamps = false,
            packContainer = PackContainer.AIRPLAY_128_AVCC,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),

        // S3: Brand-Blind Browser DOM Containers (shared across Tizen, webOS, VIDAA, Cast Web, AND Universal QR!)
        CastRecipe(
            id = "CONT_DIRECT_FRAME_WS",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "EntropicDirect v2 Canvas Push",
            shortLabelTag = "EntropicDirect HD (~80ms)",
            description = "12B binary header + adaptive WebP/JPEG dirty-rect tiles + crisp settle into <canvas>.",
            orderHint = 100,
            requires = { _, caps ->
                CastCapToken.SURFACE_BROWSER_DOM in caps && CastCapToken.ENC_DIRECT_BITMAP in caps
            },
            provides = setOf(CastCapToken.CONT_DIRECT_WS),
            params = mapOf("path" to "/direct"),
            packContainer = PackContainer.DIRECT_FRAME_WS,
            isHardwareDecoded = false,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_FMP4_WS_MSE",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Single-Frame fMP4 (W3C MSE)",
            shortLabelTag = "Browser MSE (Low-Lat)",
            description = "Gapless ISO BMFF moof+mdat fragments streamed over WebSocket into <video> MSE.",
            orderHint = 90,
            requires = { _, caps ->
                CastCapToken.SURFACE_BROWSER_DOM in caps && CastCapToken.ENC_H264_ANNEXB in caps
            },
            provides = setOf(CastCapToken.CONT_FMP4_WS_MSE),
            params = mapOf("path" to "/cast"),
            packContainer = PackContainer.FMP4_WS_MSE,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.LOW_LATENCY,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_MJPEG_HTTP",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Zero-JS Multipart MJPEG",
            shortLabelTag = "Browser MJPEG (Compat)",
            description = "Pure HTTP multipart/x-mixed-replace JPEG stream — zero JS/MSE/WebSocket required.",
            orderHint = 45,
            requires = { _, caps ->
                CastCapToken.SURFACE_BROWSER_DOM in caps && CastCapToken.ENC_MJPEG_BITMAP in caps
            },
            provides = setOf(CastCapToken.CONT_MJPEG_HTTP),
            params = mapOf("path" to "/live.mjpeg"),
            packContainer = PackContainer.MJPEG_LIVE,
            isHardwareDecoded = false,
            latencyClass = LatencyClass.VIEWING_FLOOR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),

        // S4: Brand-Blind Media URL Pull Containers (strictly gated by probed CONSTR_* wire tokens!)
        CastRecipe(
            id = "CONT_RTSP_RTP_H264",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Realtime RTSP/RTP H.264 (~200ms)",
            shortLabelTag = "Realtime RTSP (~200ms)",
            description = "RFC 2326 RTSP + RFC 6184 RTP/H.264 — activates strictly when receiver advertises rtsp scheme.",
            orderHint = 98,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_RTSP in caps &&
                    CastCapToken.ENC_H264_ANNEXB in caps
            },
            provides = setOf(CastCapToken.CONT_RTSP_RTP),
            params = mapOf("path" to "/live"),
            packContainer = PackContainer.RTSP_RTP_H264,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.REALTIME_MIRROR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_MPEGTS_ENDLESS_CBR",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Endless Live MPEG-TS",
            shortLabelTag = "Live MPEG-TS (Endless)",
            description = "Continuous 1s-GOP MPEG-TS for modern DLNA stacks (blocked on CC1AD845 & MicroStack).",
            orderHint = 92,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_TS_LIVE in caps &&
                    CastCapToken.ENC_H264_CBR_TS in caps
            },
            provides = setOf(CastCapToken.CONT_TS_LIVE),
            params = mapOf("path" to MuxProfile.MPEG_TS_LIVE.streamPath),
            muxProfile = MuxProfile.MPEG_TS_LIVE,
            packContainer = PackContainer.MPEG_TS_LIVE_ENDLESS,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.LOW_LATENCY,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_HLS_FAST_1S",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Live HLS (Fast 1s Segments)",
            shortLabelTag = "Live HLS (Fast 1s)",
            description = "HTTP/1.1 CORS 1s MPEG-TS HLS segments (compatible with Cast CC1AD845, modern DLNA, and Roku).",
            orderHint = 88,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_HLS in caps &&
                    CastCapToken.CONSTR_LEGACY_SINGLE_STREAM !in caps &&
                    CastCapToken.ENC_H264_HLS in caps
            },
            provides = setOf(CastCapToken.CONT_HLS_LIVE),
            params = mapOf("path" to "/live.m3u8", "hlsSegSec" to "1", "hlsStartSegs" to "2", "hlsWindowSize" to "3"),
            packContainer = PackContainer.HLS_LIVE,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.LOW_LATENCY,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_FMP4_HTTP_CORS",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Live Fragmented MP4 (HTTP/1.1 CORS)",
            shortLabelTag = "Live fMP4 (video/mp4)",
            description = "Chunked ISO BMFF fMP4 (video-only H.264) over HTTP/1.1 CORS for Cast CC1AD845 & modern players.",
            orderHint = 78,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_FMP4_HTTP in caps &&
                    CastCapToken.ENC_H264_ANNEXB in caps
            },
            provides = setOf(CastCapToken.CONT_FMP4_HTTP),
            params = mapOf("path" to "/live.mp4"),
            packContainer = PackContainer.FMP4_HTTP_LIVE,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.LOW_LATENCY,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_MPEGTS_SIZED_1H",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Sized MPEG-TS (Legacy 1h CBR)",
            shortLabelTag = "Sized MPEG-TS (Legacy 1h)",
            description = "Exact 1-hour Content-Length CBR MPEG-TS with 206 tail probe (Andowl Q-713 verified baseline).",
            orderHint = 80,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_TS_SIZED in caps &&
                    CastCapToken.ENC_H264_CBR_TS in caps
            },
            provides = setOf(CastCapToken.CONT_TS_SIZED_1H),
            params = mapOf("path" to MuxProfile.MPEG_TS.streamPath),
            muxProfile = MuxProfile.MPEG_TS,
            packContainer = PackContainer.MPEG_TS_SIZED_1H,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.LOW_LATENCY,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),
        CastRecipe(
            id = "CONT_HLS_CUSHION_2S",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Live HLS (Cushioned 2s Segments)",
            shortLabelTag = "Live HLS (Cushioned 2s)",
            description = "2s HLS segments with 6-segment sliding window for high-jitter Wi-Fi / legacy players.",
            orderHint = 65,
            requires = { _, caps ->
                CastCapToken.SURFACE_MEDIA_URL_PULL in caps &&
                    CastCapToken.CONSTR_SUPPORTS_HLS in caps &&
                    // Same legacy-single-stream guard as CONT_HLS_FAST_1S: MicroStack-era
                    // NuPlayer freezes on HLS and was deliberately eliminated via this token —
                    // the cushioned variant must never re-enter for those stacks either.
                    CastCapToken.CONSTR_LEGACY_SINGLE_STREAM !in caps &&
                    CastCapToken.ENC_H264_HLS in caps
            },
            provides = setOf(CastCapToken.CONT_HLS_LIVE),
            params = mapOf("path" to "/live.m3u8", "hlsSegSec" to "2", "hlsStartSegs" to "3", "hlsWindowSize" to "6"),
            packContainer = PackContainer.HLS_LIVE,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.VIEWING_FLOOR,
            probeKernel = CastProbeKernelId.W3_ENGINE_BIND
        ),

        // S5: OS Miracast passthrough
        CastRecipe(
            id = "CONT_OS_WFD",
            slot = CastSlot.PACK,
            bankId = bankId,
            title = "Wi-Fi Display (Miracast MPEG-TS/RTP)",
            shortLabelTag = "Wireless Display",
            description = "Native Android OS Miracast session.",
            orderHint = 35,
            requires = { _, caps ->
                CastCapToken.SURFACE_OS_MIRACAST in caps && CastCapToken.ENC_PASSTHROUGH_OS in caps
            },
            provides = setOf(CastCapToken.CONT_OS_WFD),
            packContainer = PackContainer.OS_MIRACAST_WFD,
            isHardwareDecoded = true,
            latencyClass = LatencyClass.VIEWING_FLOOR
        )
    )

    private fun transportRecipes(): List<CastRecipe> = listOf(
        CastRecipe(
            id = "TX_CAST_UDP_RTCP",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "UDP Cast RTP + RTCP ACK/NACK/PLI",
            shortLabelTag = "UDP Cast RTP",
            description = "Paced UDP datagrams with bounded retransmission ring & PLI IDR recovery.",
            orderHint = 100,
            requires = { _, caps -> CastCapToken.CONT_CAST_RTP_AES in caps },
            provides = setOf(CastCapToken.TX_CAST_UDP_RTCP),
            params = mapOf("queueDepth" to "2")
        ),
        CastRecipe(
            id = "TX_AIRPLAY_TCP_MIRROR",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "TCP AirPlay Zero-Queue Push",
            shortLabelTag = "TCP AirPlay",
            description = "2-frame drop-to-IDR mirror socket push.",
            orderHint = 100,
            requires = { _, caps -> CastCapToken.CONT_AIRPLAY_128B in caps },
            provides = setOf(CastCapToken.TX_AIRPLAY_TCP),
            params = mapOf("queueDepth" to "2")
        ),
        CastRecipe(
            id = "TX_WS_PAINT_ACK",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "WebSocket Paint-ACK (1-2 Frame Cap)",
            shortLabelTag = "WS Paint-ACK",
            description = "rAF Paint-ACK flow control with adaptive quality locks glass-to-glass at ~60-120 ms.",
            orderHint = 100,
            requires = { _, caps -> CastCapToken.CONT_DIRECT_WS in caps },
            provides = setOf(CastCapToken.TX_WS_PUSH),
            params = mapOf("queueDepth" to "2")
        ),
        CastRecipe(
            id = "TX_WS_MSE_DROP_TO_IDR",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "WebSocket MSE Push (Live-Edge)",
            shortLabelTag = "WS MSE",
            description = "Binary fMP4 WebSocket push with 4-frame live-edge drop-to-IDR queue.",
            orderHint = 90,
            requires = { _, caps -> CastCapToken.CONT_FMP4_WS_MSE in caps },
            provides = setOf(CastCapToken.TX_WS_PUSH),
            params = mapOf("queueDepth" to "4")
        ),
        CastRecipe(
            id = "TX_RTSP_LIVE_SERVER",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "RTSP 1.0 Server (UDP / TCP Interleaved)",
            shortLabelTag = "RTSP :8554",
            description = "Serves rtsp://<phone>:8554/live with instant IDR kick on PLAY.",
            orderHint = 96,
            requires = { _, caps -> CastCapToken.CONT_RTSP_RTP in caps },
            provides = setOf(CastCapToken.TX_RTSP_SERVER),
            params = mapOf("queueDepth" to "2")
        ),
        CastRecipe(
            id = "TX_HTTP_CORS_LIVE_PULL",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "HTTP/1.1 CORS Live Pull (200 Ignore-Range)",
            shortLabelTag = "HTTP/1.1 CORS",
            description = "Serves CORS-enabled HLS, live fMP4, endless TS, or MJPEG with 200 live range policy.",
            orderHint = 88,
            requires = { _, caps ->
                CastCapToken.CONT_HLS_LIVE in caps ||
                    CastCapToken.CONT_FMP4_HTTP in caps ||
                    CastCapToken.CONT_TS_LIVE in caps ||
                    CastCapToken.CONT_MJPEG_HTTP in caps
            },
            provides = setOf(CastCapToken.TX_HTTP_PULL),
            params = mapOf("rangePolicy" to "200_IGNORE")
        ),
        CastRecipe(
            id = "TX_HTTP_SIZED_206_PULL",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "HTTP/1.1 Sized Pull (206 Tail Probe)",
            shortLabelTag = "HTTP Sized 206",
            description = "Serves 1h sized MPEG-TS with exact 206 tail probe & 416 guard for legacy DLNA stacks.",
            orderHint = 75,
            requires = { _, caps -> CastCapToken.CONT_TS_SIZED_1H in caps },
            provides = setOf(CastCapToken.TX_HTTP_PULL),
            params = mapOf("rangePolicy" to "416_NONZERO")
        ),
        CastRecipe(
            id = "TX_OS_CAST_SETTINGS",
            slot = CastSlot.SEND,
            bankId = bankId,
            title = "Android OS Cast Settings Handoff",
            shortLabelTag = "OS Handoff",
            description = "Launches Android's native Wireless Display picker.",
            orderHint = 35,
            requires = { _, caps -> CastCapToken.CONT_OS_WFD in caps },
            provides = setOf(CastCapToken.TX_OS_HANDOFF)
        )
    )
}
