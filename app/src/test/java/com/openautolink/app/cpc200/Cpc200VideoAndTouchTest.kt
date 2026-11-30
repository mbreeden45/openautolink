// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.input.cpc200.Cpc200TouchMapper
import com.openautolink.app.input.cpc200.Cpc200TouchTracker
import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.transport.cpc200.Cpc200MultiTouchAction
import com.openautolink.app.video.VideoFrame
import com.openautolink.app.video.cpc200.AnnexB
import com.openautolink.app.video.cpc200.Cpc200VideoAdapter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Cpc200VideoAndTouchTest {
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x32)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte(), 0x3C)
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
    private val p = byteArrayOf(0, 0, 1, 0x41, 9, 9)

    private var now = 0L
    private fun adapter() = Cpc200VideoAdapter(log = {}, nowMs = { now })
    private fun v(data: ByteArray, pts: Long, w: Int = 2400, h: Int = 960) =
        Cpc200Message.Video(w, h, 0, pts, 0, data)

    @Test
    fun annexBSplitFindsTypes() {
        val nals = AnnexB.split(sps + pps + idr + p)
        assertEquals(listOf(7, 8, 5, 1), nals.map { it.type })
        assertEquals(0, nals[0].start)
    }

    @Test
    fun firstIdrWithConfigIsFlaggedAndPtsStartsAtZero() {
        val a = adapter()
        val r = a.onVideo(v(sps + pps + idr, 1000))
        val f = r.frame!!
        assertTrue(f.isKeyframe && f.isCodecConfig)
        assertEquals(0L, f.ptsMs)
        assertEquals(2400, f.width)
    }

    @Test
    fun headerPtsDrivesTimestamps() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 1000)); now += 40
        val r = a.onVideo(v(p, 1033))
        assertEquals(33L, r.frame!!.ptsMs)
        assertEquals("header", a.ptsSource)
    }

    @Test
    fun brokenHeaderPtsFallsBackToMonotonicClock() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 500))
        var last = 0L
        repeat(10) {
            now += 33
            val f = a.onVideo(v(p, 500)).frame!! // header PTS never advances
            assertTrue(f.ptsMs > last)
            last = f.ptsMs
        }
        assertEquals("monotonic", a.ptsSource)
    }

    @Test
    fun pFramesBeforeFirstIdrAreDroppedAndAskForKeyframe() {
        val a = adapter()
        val r = a.onVideo(v(p, 0))
        assertNull(r.frame)
        assertTrue(r.requestKeyframe)
        assertEquals(1, a.framesDroppedAwaitingIdr)
    }

    @Test
    fun cachedSpsPpsIsPrependedToBareIdrWithoutReconfigureFlag() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0)); now += 33
        val f = a.onVideo(v(idr, 33)).frame!!
        assertTrue(f.isKeyframe)
        // Same config as already given to the decoder: in-band only, no CODEC_CONFIG flag,
        // so a decoder that is still starting is not torn down (the post-connect flicker).
        assertFalse(f.isCodecConfig)
        assertArrayEquals(sps + pps + idr, f.data)
        assertEquals(1, a.configFlagsSuppressed)
        assertNotNull(a.cachedConfigFor(2400, 960))
        assertNull(a.cachedConfigFor(1920, 720))
    }

    @Test
    fun repeatedKeyframesRightAfterConnectFlagConfigOnlyOnce() {
        val a = adapter()
        val flagged = (0 until 4).count {
            now += 100
            a.onVideo(v(sps + pps + idr, now)).frame!!.isCodecConfig
        }
        assertEquals(1, flagged)
    }

    @Test
    fun changedSpsOrForcedConfigIsFlaggedAgain() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0)); now += 33
        val sps2 = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x33)
        assertTrue(a.onVideo(v(sps2 + pps + idr, 33)).frame!!.isCodecConfig)
        now += 33
        assertFalse(a.onVideo(v(idr, 66)).frame!!.isCodecConfig)
        a.forceConfigOnNextIdr()
        now += 33
        assertTrue(a.onVideo(v(idr, 99)).frame!!.isCodecConfig)
    }

    @Test
    fun repeatedConfigOnlyUnitIsDropped() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0)); now += 33
        assertNull(a.onVideo(v(sps + pps, 33)).frame)
    }

    @Test
    fun gapOver50IsCountedOver500RequestsKeyframe() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0))
        now += 80
        val r1 = a.onVideo(v(p, 80))
        assertFalse(r1.requestKeyframe)
        assertEquals(1, a.gapDrops)
        now += 700
        val r2 = a.onVideo(v(p, 780))
        assertTrue(r2.requestKeyframe)
        assertEquals(700L, r2.gapMs)
        assertEquals(2, a.gapDrops)
    }

    @Test
    fun keyframeRequestsAreRateLimited() {
        val a = adapter()
        assertTrue(a.onVideo(v(p, 0)).requestKeyframe)
        now += 100
        assertFalse(a.onVideo(v(p, 100)).requestKeyframe)
        now += 1_000
        assertTrue(a.onVideo(v(p, 1100)).requestKeyframe)
    }

    @Test
    fun resolutionChangeIsReportedAndGatesUntilIdr() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0)); now += 33
        val r = a.onVideo(v(p, 33, w = 1920, h = 720))
        assertTrue(r.resolutionChanged)
        assertNull(r.frame)
        now += 33
        val k = a.onVideo(v(sps + pps + idr, 66, w = 1920, h = 720))
        assertNotNull(k.frame)
        assertEquals(1920, k.frame!!.width)
    }

    @Test
    fun discontinuityDropsPUntilIdr() {
        val a = adapter()
        a.onVideo(v(sps + pps + idr, 0)); now += 33
        assertNotNull(a.onVideo(v(p, 33)).frame)
        now += 2_000
        assertTrue(a.markDiscontinuity("surface recreated"))
        now += 33
        assertNull(a.onVideo(v(p, 2066)).frame)
        now += 33
        val k = a.onVideo(v(idr, 2099)).frame!!
        assertTrue(k.flags and VideoFrame.FLAG_KEYFRAME != 0)
    }

    // ---------------- touch ----------------

    @Test
    fun letterboxMappingIgnoresBars() {
        // 2400x960 video in a 2400x1200 view: 120 px bars top and bottom.
        assertNull(Cpc200TouchMapper.normalizeLetterboxed(100f, 50f, 2400, 1200, 2400, 960))
        val c = Cpc200TouchMapper.normalizeLetterboxed(1200f, 600f, 2400, 1200, 2400, 960)!!
        assertEquals(0.5f, c.first, 1e-4f)
        assertEquals(0.5f, c.second, 1e-4f)
        val tl = Cpc200TouchMapper.normalizeLetterboxed(0f, 120f, 2400, 1200, 2400, 960)!!
        assertEquals(0f, tl.second, 1e-4f)
    }

    @Test
    fun exactAspectViewMapsLinearly() {
        val c = Cpc200TouchMapper.normalizeLetterboxed(600f, 240f, 2400, 960, 2400, 960)!!
        assertEquals(0.25f, c.first, 1e-4f)
        assertEquals(0.25f, c.second, 1e-4f)
    }

    @Test
    fun trackerDownMoveUp() {
        val t = Cpc200TouchTracker()
        val p0 = Cpc200TouchTracker.Pointer(0, 0.1f, 0.1f)
        val down = t.onEvent(Cpc200TouchTracker.ACTION_DOWN, p0, listOf(p0))!!
        assertEquals(Cpc200MultiTouchAction.DOWN, down.single().action)
        // Tiny move is suppressed.
        assertNull(t.onEvent(Cpc200TouchTracker.ACTION_MOVE, null, listOf(p0.copy(x = 0.1001f))))
        val mv = t.onEvent(Cpc200TouchTracker.ACTION_MOVE, null, listOf(p0.copy(x = 0.2f)))!!
        assertEquals(Cpc200MultiTouchAction.MOVE, mv.single().action)
        val up = t.onEvent(Cpc200TouchTracker.ACTION_UP, p0.copy(x = 0.2f), listOf(p0))!!
        assertEquals(Cpc200MultiTouchAction.UP, up.single().action)
        // After UP the pointer is forgotten.
        assertNull(t.onEvent(Cpc200TouchTracker.ACTION_MOVE, null, listOf(p0.copy(x = 0.9f))))
    }

    @Test
    fun trackerTwoFingersUseContiguousIds() {
        val t = Cpc200TouchTracker()
        val a = Cpc200TouchTracker.Pointer(0, 0.1f, 0.1f)
        val b = Cpc200TouchTracker.Pointer(3, 0.5f, 0.5f)
        t.onEvent(Cpc200TouchTracker.ACTION_DOWN, a, listOf(a))
        val two = t.onEvent(Cpc200TouchTracker.ACTION_POINTER_DOWN, b, listOf(a, b))!!
        assertEquals(listOf(0, 1), two.map { it.id })
        val cancel = t.onEvent(Cpc200TouchTracker.ACTION_CANCEL, null, listOf(a, b))!!
        assertTrue(cancel.all { it.action == Cpc200MultiTouchAction.UP })
    }
}
