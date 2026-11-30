// SPDX-License-Identifier: GPL-3.0-or-later
//
// Turns CPC200 VIDEO_DATA (20-byte header + H.264 Annex-B access unit) into OAL VideoFrames for
// the reused MediaCodecDecoder.
//
// Policies (from OAL docs/reference/gminfo/projection/cpc200_integration.md and the brief):
//  - PTS: source PTS (header offset 12, ms) when it behaves; monotonic fallback otherwise.
//    VideoFrame.ptsMs is ms; MediaCodecDecoder converts ms -> us when queueing.
//  - SPS/PPS cached per resolution; prepended to any IDR that arrives without them.
//  - Frame gap > 50 ms counts as a dropped frame; gap > 500 ms requests a keyframe.
//  - After a discontinuity (queue overflow, resolution change, surface re-attach) P-frames are
//    dropped until the next IDR so the decoder never sees an anchorless P-frame.
//
// Pure Kotlin: no android.* imports.
package com.openautolink.app.video.cpc200

import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.video.VideoFrame

/** Minimal Annex-B NAL splitter (3- and 4-byte start codes). */
object AnnexB {
    data class Nal(val type: Int, val start: Int, val end: Int) // [start, end) incl. start code

    fun split(data: ByteArray): List<Nal> {
        val starts = ArrayList<Int>() // index of first start-code byte
        val payloads = ArrayList<Int>() // index of NAL header byte
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    val s = if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
                    starts += s; payloads += i + 3; i += 3; continue
                }
            }
            i++
        }
        val out = ArrayList<Nal>(starts.size)
        for (k in starts.indices) {
            val p = payloads[k]
            if (p >= data.size) continue
            val end = if (k + 1 < starts.size) starts[k + 1] else data.size
            out += Nal(data[p].toInt() and 0x1F, starts[k], end)
        }
        return out
    }

    const val SLICE = 1
    const val IDR = 5
    const val SPS = 7
    const val PPS = 8
}

class Cpc200VideoAdapter(
    private val log: (String) -> Unit,
    private val nowMs: () -> Long,
) {
    companion object {
        const val DROP_GAP_MS = 50L
        const val KEYFRAME_GAP_MS = 500L
        const val KEYFRAME_REQUEST_COOLDOWN_MS = 1_000L
        /** A header PTS step beyond this (or backwards) is not trusted. */
        const val MAX_PLAUSIBLE_PTS_STEP_MS = 5_000L
        /** After this many implausible header PTS values the session uses the clock only. */
        const val HEADER_PTS_STRIKES = 5
    }

    data class Result(
        /** Null when the frame was dropped (awaiting IDR, empty). */
        val frame: VideoFrame?,
        val requestKeyframe: Boolean,
        /** Resolution differs from the previous frame: the decoder must be reset. */
        val resolutionChanged: Boolean,
        val gapMs: Long,
    )

    private val spsPpsByResolution = HashMap<String, ByteArray>()
    /**
     * The SPS/PPS last handed to the decoder flagged as CODEC_CONFIG. OAL's MediaCodecDecoder
     * reconfigures (releases + recreates the codec) on a CODEC_CONFIG frame unless it is already
     * DECODING. Several keyframe requests land in the first second after connect, so flagging
     * every IDR as config could tear the codec down mid-start: a visible black flicker. Only a
     * CHANGED config (or the first, or after [reset]/[forceConfigOnNextIdr]) is flagged; the SPS/PPS
     * bytes still travel in-band in front of every IDR, which the decoder accepts.
     */
    private var lastFlaggedConfig: ByteArray? = null
    var configFlagsSuppressed = 0L; private set
    private var width = 0
    private var height = 0
    private var lastHeaderPts = -1L
    private var lastArrivalMs = -1L
    private var lastOutPts = -1L
    private var headerStrikes = 0
    private var headerPtsTrusted = true
    private var awaitingIdr = true
    private var awaitingReason = "session start"
    private var lastKeyframeRequestMs = Long.MIN_VALUE / 2

    var framesIn = 0L; private set
    var framesOut = 0L; private set
    var framesDroppedAwaitingIdr = 0L; private set
    /** Gaps > 50 ms (each counted as a dropped frame). */
    var gapDrops = 0L; private set
    var maxGapMs = 0L; private set
    var keyframeRequests = 0L; private set
    val ptsSource: String get() = if (headerPtsTrusted) "header" else "monotonic"
    val resolution: String get() = "${width}x$height"

    fun reset(reason: String) {
        width = 0; height = 0
        lastHeaderPts = -1; lastArrivalMs = -1; lastOutPts = -1
        headerStrikes = 0; headerPtsTrusted = true
        awaitingIdr = true; awaitingReason = reason
        framesIn = 0; framesOut = 0; framesDroppedAwaitingIdr = 0; gapDrops = 0; maxGapMs = 0
        lastFlaggedConfig = null; configFlagsSuppressed = 0
        log("[VIDEO] adapter reset ($reason)")
    }

    /** Drop P-frames until the next IDR. Returns true if a keyframe request should go out now. */
    fun markDiscontinuity(reason: String): Boolean {
        if (!awaitingIdr) log("[VIDEO] discontinuity: $reason - dropping P-frames until IDR")
        awaitingIdr = true
        awaitingReason = reason
        return shouldRequestKeyframe(nowMs())
    }

    fun cachedConfigFor(w: Int, h: Int): ByteArray? = spsPpsByResolution["${w}x$h"]

    /** The decoder was released (e.g. resolution change): the next IDR must carry the config flag. */
    fun forceConfigOnNextIdr() {
        lastFlaggedConfig = null
    }

    fun onVideo(v: Cpc200Message.Video): Result {
        val now = nowMs()
        framesIn++
        var requestKeyframe = false

        // --- resolution ---
        var resolutionChanged = false
        if (v.width > 0 && v.height > 0 && (v.width != width || v.height != height)) {
            if (width != 0) {
                log("[VIDEO] resolution change ${width}x$height -> ${v.width}x${v.height}")
                resolutionChanged = true
                lastFlaggedConfig = null
                awaitingIdr = true
                awaitingReason = "resolution change"
            } else {
                log("[VIDEO] first frame ${v.width}x${v.height} encoderState=${v.encoderState} flags=0x${v.flags.toString(16)} ptsHdr=${v.headerPtsMs}")
            }
            width = v.width; height = v.height
        }

        // --- timing ---
        val arrivalDelta = if (lastArrivalMs >= 0) now - lastArrivalMs else 0L
        val headerDelta = if (lastHeaderPts >= 0) v.headerPtsMs - lastHeaderPts else 0L
        val headerPlausible = lastHeaderPts < 0 || (headerDelta in 1..MAX_PLAUSIBLE_PTS_STEP_MS)
        if (headerPtsTrusted && !headerPlausible) {
            headerStrikes++
            if (headerStrikes >= HEADER_PTS_STRIKES) {
                headerPtsTrusted = false
                log("[VIDEO] header PTS implausible ${headerStrikes}x (last Δ=${headerDelta}ms) - using monotonic clock for this session")
            }
        }
        val useHeader = headerPtsTrusted && headerPlausible && lastHeaderPts >= 0
        val step = when {
            lastOutPts < 0 -> 0L
            useHeader -> headerDelta
            else -> arrivalDelta.coerceAtLeast(1L)
        }
        val gap = if (lastOutPts < 0) 0L else step
        val outPts = if (lastOutPts < 0) 0L else lastOutPts + step.coerceAtLeast(1L)
        lastHeaderPts = v.headerPtsMs
        lastArrivalMs = now
        lastOutPts = outPts

        if (gap > DROP_GAP_MS) {
            gapDrops++
            if (gap > maxGapMs) maxGapMs = gap
            if (gap > KEYFRAME_GAP_MS) {
                log("[VIDEO] frame gap ${gap}ms (> ${KEYFRAME_GAP_MS}ms) - requesting keyframe")
                if (shouldRequestKeyframe(now)) requestKeyframe = true
            } else if (gapDrops <= 20 || gapDrops % 100 == 0L) {
                log("[VIDEO] frame gap ${gap}ms (> ${DROP_GAP_MS}ms, counted as drop #$gapDrops)")
            }
        }

        // --- NAL inspection ---
        val nals = AnnexB.split(v.h264)
        val hasIdr = nals.any { it.type == AnnexB.IDR }
        val hasSps = nals.any { it.type == AnnexB.SPS }
        val hasPps = nals.any { it.type == AnnexB.PPS }
        val key = "${width}x$height"
        if (hasSps && hasPps) {
            val cfg = nals.filter { it.type == AnnexB.SPS || it.type == AnnexB.PPS }
                .fold(ByteArray(0)) { acc, n -> acc + v.h264.copyOfRange(n.start, n.end) }
            val prev = spsPpsByResolution.put(key, cfg)
            if (prev == null || !prev.contentEquals(cfg)) log("[VIDEO] cached SPS/PPS for $key (${cfg.size} B)")
        }

        if (nals.isEmpty()) {
            return Result(null, requestKeyframe, resolutionChanged, gap)
        }

        var data = v.h264
        var flags = 0
        if (hasIdr) {
            flags = flags or VideoFrame.FLAG_KEYFRAME
            val config = spsPpsByResolution[key]
            if (!hasSps && config != null) data = config + data
            if (config != null && (lastFlaggedConfig == null || !lastFlaggedConfig.contentEquals(config))) {
                flags = flags or VideoFrame.FLAG_CODEC_CONFIG
                if (lastFlaggedConfig != null) log("[VIDEO] SPS/PPS changed for $key - decoder will reconfigure")
                lastFlaggedConfig = config
            } else if (config != null) {
                configFlagsSuppressed++
            }
            if (awaitingIdr) {
                log("[VIDEO] IDR received (${data.size} B) - resuming after: $awaitingReason")
                awaitingIdr = false
            }
        } else if (hasSps) {
            val config = spsPpsByResolution[key]
            if (config != null && (lastFlaggedConfig == null || !lastFlaggedConfig.contentEquals(config))) {
                flags = flags or VideoFrame.FLAG_CODEC_CONFIG
                lastFlaggedConfig = config
            } else {
                // Repeated config-only access unit: nothing new for the decoder.
                configFlagsSuppressed++
                return Result(null, requestKeyframe, resolutionChanged, gap)
            }
        } else if (awaitingIdr) {
            framesDroppedAwaitingIdr++
            if (shouldRequestKeyframe(now)) requestKeyframe = true
            return Result(null, requestKeyframe, resolutionChanged, gap)
        }

        framesOut++
        return Result(VideoFrame(width, height, outPts, flags, data), requestKeyframe, resolutionChanged, gap)
    }

    private fun shouldRequestKeyframe(now: Long): Boolean {
        if (now - lastKeyframeRequestMs < KEYFRAME_REQUEST_COOLDOWN_MS) return false
        lastKeyframeRequestMs = now
        keyframeRequests++
        return true
    }
}
