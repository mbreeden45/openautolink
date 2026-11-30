// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.audio.cpc200.Cpc200AudioAction
import com.openautolink.app.audio.cpc200.Cpc200AudioCommand
import com.openautolink.app.audio.cpc200.Cpc200AudioController
import com.openautolink.app.audio.cpc200.Cpc200MicFormat
import com.openautolink.app.audio.cpc200.Cpc200MicSignal
import com.openautolink.app.audio.cpc200.FocusChannel
import com.openautolink.app.transport.AudioPurpose
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.transport.cpc200.Cpc200Parser
import com.openautolink.app.transport.cpc200.FlatJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Cpc200AudioControllerTest {
    private var now = 0L
    private fun c() = Cpc200AudioController(nowMs = { now })

    private fun pcm(audioType: Int, decodeType: Int, bytes: Int = 64) =
        Cpc200Message.Audio(decodeType, 1f, audioType, null, null, ByteArray(bytes))

    private fun cmd(id: Int, decodeType: Int = 5, audioType: Int = 1) =
        Cpc200Message.Audio(decodeType, 0f, audioType, id, null, null)

    private inline fun <reified T> List<Cpc200AudioAction>.of(): List<T> = filterIsInstance<T>()

    @Test
    fun mediaPcmPlaysAs48kStereoAndTakesMediaFocusOnce() {
        val c = c()
        val a1 = c.onAudio(pcm(1, 4))
        val play = a1.of<Cpc200AudioAction.Play>().single()
        assertEquals(AudioPurpose.MEDIA, play.purpose)
        assertEquals(48_000, play.sampleRate)
        assertEquals(2, play.channels)
        assertEquals(listOf(FocusChannel.MEDIA), a1.of<Cpc200AudioAction.RequestFocus>().map { it.channel })
        // Second frame: no second focus request.
        assertTrue(c.onAudio(pcm(1, 4)).of<Cpc200AudioAction.RequestFocus>().isEmpty())
    }

    @Test
    fun streamsMapToPurposes() {
        val c = c()
        assertEquals(AudioPurpose.NAVIGATION, c.onAudio(pcm(2, 5)).of<Cpc200AudioAction.Play>().single().purpose)
        assertEquals(AudioPurpose.PHONE_CALL, c.onAudio(pcm(3, 3)).of<Cpc200AudioAction.Play>().single().purpose)
        val siri = c.onAudio(pcm(4, 5)).of<Cpc200AudioAction.Play>().single()
        assertEquals(AudioPurpose.ASSISTANT, siri.purpose)
        assertEquals(16_000, siri.sampleRate)
        assertEquals(1, siri.channels)
        assertEquals(setOf(FocusChannel.NAVIGATION, FocusChannel.CALL, FocusChannel.ASSISTANT), c.heldFocus)
    }

    @Test
    fun mediaStopAbandonsMediaFocus() {
        val c = c()
        c.onAudio(pcm(1, 4))
        val a = c.onAudio(cmd(Cpc200AudioCommand.MEDIA_STOP))
        assertEquals(FocusChannel.MEDIA, a.of<Cpc200AudioAction.AbandonFocus>().single().channel)
        assertTrue(FocusChannel.MEDIA !in c.heldFocus)
    }

    @Test
    fun navStopStopsNavAbandonsFocusAndUnducksMedia() {
        val c = c()
        c.onAudio(pcm(2, 5))
        val a = c.onAudio(cmd(Cpc200AudioCommand.NAVI_STOP, audioType = 2))
        assertEquals(AudioPurpose.NAVIGATION, a.of<Cpc200AudioAction.Stop>().single().purpose)
        assertEquals(FocusChannel.NAVIGATION, a.of<Cpc200AudioAction.AbandonFocus>().single().channel)
        assertEquals(1f, a.of<Cpc200AudioAction.SetVolume>().single().volume)
    }

    @Test
    fun siriStartsMicAt16kAndStopsIt() {
        val c = c()
        val start = c.onAudio(cmd(Cpc200AudioCommand.SIRI_START, decodeType = 5, audioType = 4))
        assertEquals(5, start.of<Cpc200AudioAction.MicStart>().single().decodeType)
        assertTrue(c.micRunning)
        val stop = c.onAudio(cmd(Cpc200AudioCommand.SIRI_STOP, audioType = 4))
        assertEquals(1, stop.of<Cpc200AudioAction.MicStop>().size)
        assertFalse(c.micRunning)
    }

    @Test
    fun narrowbandCallUses8kMic() {
        val c = c()
        val a = c.onAudio(cmd(Cpc200AudioCommand.PHONECALL_START, decodeType = 3, audioType = 3))
        assertEquals(3, a.of<Cpc200AudioAction.MicStart>().single().decodeType)
        assertEquals(320, Cpc200MicFormat.chunkBytes(3))
        assertEquals(640, Cpc200MicFormat.chunkBytes(5))
    }

    @Test
    fun micRateIsClampedTo8kOr16k() {
        assertEquals(5, Cpc200MicFormat.clamp(6)) // 24 kHz would overflow the 640 B buffer
        assertEquals(5, Cpc200MicFormat.clamp(7)) // stereo
        assertEquals(5, Cpc200MicFormat.clamp(1)) // media type, never a mic format
        assertEquals(3, Cpc200MicFormat.clamp(3))
        val c = c()
        val a = c.onAudio(cmd(Cpc200AudioCommand.SIRI_START, decodeType = 6, audioType = 4))
        assertEquals(5, a.of<Cpc200AudioAction.MicStart>().single().decodeType)
    }

    @Test
    fun siriEndingDuringCallKeepsTheCallMic() {
        val c = c()
        c.onAudio(cmd(Cpc200AudioCommand.PHONECALL_START, decodeType = 5, audioType = 3))
        c.onAudio(cmd(Cpc200AudioCommand.SIRI_START, decodeType = 5, audioType = 4))
        val a = c.onAudio(cmd(Cpc200AudioCommand.SIRI_STOP, audioType = 4))
        assertTrue(a.of<Cpc200AudioAction.MicStop>().isEmpty())
        assertTrue(c.micRunning)
        val b = c.onAudio(cmd(Cpc200AudioCommand.PHONECALL_STOP, audioType = 3))
        assertEquals(1, b.of<Cpc200AudioAction.MicStop>().size)
        assertEquals(FocusChannel.CALL, b.of<Cpc200AudioAction.AbandonFocus>().singleOrNull()?.channel ?: FocusChannel.CALL)
    }

    @Test
    fun startRecordAudioCommandOpensMicForApps() {
        val c = c()
        assertEquals(1, c.onCommand(Cpc200Command.START_RECORD_AUDIO).of<Cpc200AudioAction.MicStart>().size)
        assertEquals(1, c.onCommand(Cpc200Command.STOP_RECORD_AUDIO).of<Cpc200AudioAction.MicStop>().size)
        assertTrue(c.onCommand(Cpc200Command.HOME).isEmpty())
    }

    @Test
    fun inputConfigSwitchesRunningMicRate() {
        val c = c()
        c.onAudio(cmd(Cpc200AudioCommand.PHONECALL_START, decodeType = 5, audioType = 3))
        val a = c.onAudio(cmd(Cpc200AudioCommand.INPUT_CONFIG, decodeType = 3, audioType = 3))
        assertEquals(3, a.of<Cpc200AudioAction.MicStart>().single().decodeType)
        // Same rate again: nothing to do.
        assertTrue(c.onAudio(cmd(Cpc200AudioCommand.INPUT_CONFIG, decodeType = 3, audioType = 3)).of<Cpc200AudioAction.MicStart>().isEmpty())
    }

    @Test
    fun permanentMediaFocusLossPausesPhoneAndSuppressesRegrabFor5s() {
        val c = c()
        c.onAudio(pcm(1, 4))
        val a = c.onFocusLost(FocusChannel.MEDIA, permanent = true)
        assertEquals(Cpc200Command.PAUSE, a.of<Cpc200AudioAction.SendCommand>().single().command)
        now += 1_000
        assertTrue("straggler packets must not steal focus back",
            c.onAudio(pcm(1, 4)).of<Cpc200AudioAction.RequestFocus>().isEmpty())
        now += 5_000
        assertEquals(1, c.onAudio(pcm(1, 4)).of<Cpc200AudioAction.RequestFocus>().size)
    }

    @Test
    fun userPlayClearsTheCooldown() {
        val c = c()
        c.onAudio(pcm(1, 4))
        c.onFocusLost(FocusChannel.MEDIA, permanent = true)
        c.onUserPlay()
        assertEquals(1, c.onAudio(pcm(1, 4)).of<Cpc200AudioAction.RequestFocus>().size)
    }

    @Test
    fun duckMessageSetsMediaVolume() {
        val c = c()
        val a = c.onAudio(Cpc200Message.Audio(4, 0.2f, 1, null, 0.5f, null))
        assertEquals(0.2f, a.of<Cpc200AudioAction.SetVolume>().single().volume)
        assertTrue(a.of<Cpc200AudioAction.Play>().isEmpty())
    }

    @Test
    fun resetReleasesMicAndFocus() {
        val c = c()
        c.onAudio(pcm(1, 4))
        c.onAudio(cmd(Cpc200AudioCommand.SIRI_START, audioType = 4))
        val a = c.reset()
        assertEquals(1, a.of<Cpc200AudioAction.MicStop>().size)
        assertEquals(FocusChannel.MEDIA, a.of<Cpc200AudioAction.AbandonFocus>().single().channel)
        assertFalse(c.micRunning)
        assertTrue(c.heldFocus.isEmpty())
    }

    @Test
    fun micSignalHelpers() {
        assertFalse(Cpc200MicSignal.hasSignal(ByteArray(640)))
        assertTrue(Cpc200MicSignal.hasSignal(ByteArray(640).also { it[639] = 1 }))
        assertFalse(Cpc200MicSignal.hasSignal(ByteArray(640).also { it[639] = 1 }, 600))
        assertEquals(listOf(6, 1, 7, 5), Cpc200MicSignal.order(6, listOf(1, 7, 6, 5)))
        assertEquals(listOf(1, 7), Cpc200MicSignal.order(null, listOf(1, 7)))
    }

    // ---------------- MEDIA_DATA ----------------

    @Test
    fun nowPlayingJsonParses() {
        val json = """{"MediaSongName":"Song \"A\"","MediaArtistName":"Arté","MediaSongDuration":215000,"MediaAPPName":"Music","nested":{"x":[1,2]},"MediaAlbumName":"Alb"}"""
        val p = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array() + json.toByteArray() + byteArrayOf(0)
        val m = Cpc200Parser.parseMediaData(p)!!
        assertEquals("Song \"A\"", m.fields["MediaSongName"])
        assertEquals("Arté", m.fields["MediaArtistName"])
        assertEquals("215000", m.fields["MediaSongDuration"])
        assertEquals("Alb", m.fields["MediaAlbumName"])
        assertNull(m.fields["nested"])
        assertNull(m.albumCover)
    }

    @Test
    fun albumCoverAndGarbage() {
        val img = byteArrayOf(1, 2, 3)
        val cover = Cpc200Parser.parseMediaData(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(3).array() + img)!!
        assertTrue(cover.albumCover!!.contentEquals(img))
        assertTrue(FlatJson.parse("not json").isEmpty())
        assertEquals(mapOf("a" to "1"), FlatJson.parse("{\"a\":1,\"b\""))
    }
}
