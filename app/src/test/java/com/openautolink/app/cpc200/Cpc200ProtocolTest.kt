// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.transport.cpc200.CPC200_MAGIC
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Config
import com.openautolink.app.transport.cpc200.Cpc200File
import com.openautolink.app.transport.cpc200.Cpc200InitSequence
import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.transport.cpc200.Cpc200MessageType
import com.openautolink.app.transport.cpc200.Cpc200MultiTouchAction
import com.openautolink.app.transport.cpc200.Cpc200Parser
import com.openautolink.app.transport.cpc200.Cpc200PhoneType
import com.openautolink.app.transport.cpc200.Cpc200RawFrame
import com.openautolink.app.transport.cpc200.Cpc200Serializer
import com.openautolink.app.transport.cpc200.Cpc200StreamFramer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Cpc200ProtocolTest {

    private fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    private fun payloadInts(vararg v: Int): ByteArray =
        ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putInt(it) } }.array()

    /** Re-frame serialized bytes through the framer and return the one frame. */
    private fun roundTrip(bytes: ByteArray): Cpc200RawFrame = Cpc200StreamFramer().feed(bytes).single()

    // ---------------- serialization ----------------

    @Test
    fun headerLayoutIsMagicLengthTypeAndInvertedType() {
        val h = le(Cpc200Serializer.header(Cpc200MessageType.COMMAND, 4))
        assertEquals(CPC200_MAGIC, h.int)
        assertEquals(4, h.int)
        assertEquals(0x08, h.int)
        assertEquals(0x08.inv(), h.int)
    }

    @Test
    fun heartbeatIsHeaderOnly() {
        val hb = Cpc200Serializer.heartbeat()
        assertEquals(16, hb.size)
        val f = roundTrip(hb)
        assertEquals(Cpc200MessageType.HEARTBEAT, f.type)
        assertEquals(0, f.payload.size)
    }

    @Test
    fun commandCarriesId() {
        val f = roundTrip(Cpc200Serializer.command(Cpc200Command.AUTO_CONNECT_ENABLE))
        assertEquals(Cpc200MessageType.COMMAND, f.type)
        assertEquals(1001, le(f.payload).int)
    }

    @Test
    fun openRequests2400x960() {
        val f = roundTrip(Cpc200Serializer.open(Cpc200Config()))
        assertEquals(Cpc200MessageType.OPEN, f.type)
        val b = le(f.payload)
        assertEquals(2400, b.int)
        assertEquals(960, b.int)
        assertEquals(60, b.int)
        assertEquals(28, f.payload.size)
    }

    @Test
    fun sendFileLayout() {
        val f = roundTrip(Cpc200Serializer.sendInt(Cpc200File.ANDROID_WORK_MODE, 0))
        assertEquals(Cpc200MessageType.SEND_FILE, f.type)
        val b = le(f.payload)
        val nameLen = b.int
        val name = ByteArray(nameLen).also { b.get(it) }
        assertEquals("/etc/android_work_mode\u0000", String(name, Charsets.US_ASCII))
        assertEquals(4, b.int)
        assertEquals(0, b.int)
        assertEquals(0, b.remaining())
    }

    @Test
    fun boxSettingsHasAutoConnAndClampsCallQuality() {
        val json = Cpc200Serializer.boxSettingsJson(Cpc200Config(callQuality = 2), syncTimeSeconds = 1234)
        assertTrue(json, json.contains("\"autoConn\":true"))
        assertTrue(json, json.contains("\"callQuality\":1"))
        assertTrue(json, json.contains("\"syncTime\":1234"))
        assertTrue(json, json.contains("\"mediaSound\":1"))
        // Does not rename the dongle (an already-paired iPhone keeps finding it).
        assertTrue(json, !json.contains("boxName") && !json.contains("btName") && !json.contains("wifiName"))
        assertEquals(0, Cpc200Config(callQuality = 0).wireCallQuality)
        assertEquals(1, Cpc200Config(callQuality = 9).wireCallQuality)
    }

    @Test
    fun initSequenceEverySessionHasWorkModeZeroAutoConnectAndWifiEnableLast() {
        val steps = Cpc200InitSequence.build(Cpc200Config(), 1)
        val frames = steps.map { roundTrip(it.bytes) }
        // DPI file first, then OPEN.
        assertEquals(Cpc200MessageType.SEND_FILE, frames[0].type)
        assertEquals(Cpc200MessageType.OPEN, frames[1].type)
        assertTrue(frames.any { it.type == Cpc200MessageType.BOX_SETTINGS })
        val workMode = steps.indexOfFirst { it.label == "android_work_mode=0" }
        assertTrue(workMode >= 0)
        val wm = le(frames[workMode].payload)
        val nl = wm.int; wm.position(4 + nl)
        assertEquals(4, wm.int); assertEquals(0, wm.int)
        val commands = frames.filter { it.type == Cpc200MessageType.COMMAND }.map { le(it.payload).int }
        assertTrue(commands.contains(Cpc200Command.AUTO_CONNECT_ENABLE.id))
        assertTrue(commands.contains(Cpc200Command.MIC.id))
        assertTrue(commands.contains(Cpc200Command.AUDIO_TRANSFER_OFF.id))
        assertEquals(Cpc200Command.WIFI_ENABLE.id, commands.last())
        // Heartbeat is never part of the init list; the driver starts it first.
        assertTrue(frames.none { it.type == Cpc200MessageType.HEARTBEAT })
    }

    @Test
    fun dpiIs200ForThisCar() {
        val f = roundTrip(Cpc200InitSequence.build(Cpc200Config(), 1)[0].bytes)
        val b = le(f.payload)
        val nl = b.int
        val name = ByteArray(nl).also { b.get(it) }
        assertEquals("/tmp/screen_dpi\u0000", String(name, Charsets.US_ASCII))
        assertEquals(4, b.int)
        assertEquals(200, b.int)
    }

    @Test
    fun touchScalesTo10000AndClamps() {
        val b = le(roundTrip(Cpc200Serializer.touch(com.openautolink.app.transport.cpc200.Cpc200TouchAction.DOWN, 0.5f, 1.5f)).payload)
        assertEquals(14, b.int)
        assertEquals(5000, b.int)
        assertEquals(10000, b.int)
    }

    @Test
    fun multiTouchLayout() {
        val f = roundTrip(Cpc200Serializer.multiTouch(listOf(
            Cpc200Serializer.TouchPoint(0.25f, 0.75f, Cpc200MultiTouchAction.DOWN, 0),
            Cpc200Serializer.TouchPoint(0.5f, 0.5f, Cpc200MultiTouchAction.MOVE, 1),
        )))
        assertEquals(Cpc200MessageType.MULTI_TOUCH, f.type)
        val b = le(f.payload)
        assertEquals(0.25f, b.float); assertEquals(0.75f, b.float); assertEquals(1, b.int); assertEquals(0, b.int)
        assertEquals(0.5f, b.float); assertEquals(0.5f, b.float); assertEquals(2, b.int); assertEquals(1, b.int)
    }

    // ---------------- framing ----------------

    private fun frame(type: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CPC200_MAGIC).putInt(payload.size).putInt(type).putInt(type.inv()).array() + payload

    @Test
    fun framerHandlesByteAtATimeDelivery() {
        val bytes = frame(0x02, payloadInts(3, 1)) + frame(0x04, ByteArray(0))
        val framer = Cpc200StreamFramer()
        val out = bytes.flatMap { framer.feed(byteArrayOf(it)) }
        assertEquals(listOf(Cpc200MessageType.PLUGGED, Cpc200MessageType.UNPLUGGED), out.map { it.type })
    }

    @Test
    fun framerHandlesManyFramesInOneRead() {
        val bytes = (1..50).fold(ByteArray(0)) { acc, _ -> acc + Cpc200Serializer.heartbeat() }
        assertEquals(50, Cpc200StreamFramer().feed(bytes).size)
    }

    @Test
    fun framerResyncsAfterGarbage() {
        val framer = Cpc200StreamFramer()
        val bytes = byteArrayOf(1, 2, 3, 0x55, 0x55, 9) + frame(0x02, payloadInts(3, 0))
        val out = framer.feed(bytes)
        assertEquals(1, out.size)
        assertEquals(Cpc200MessageType.PLUGGED, out[0].type)
        assertTrue(framer.resyncEvents > 0)
    }

    @Test
    fun framerRejectsCorruptTypeCheck() {
        val bad = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CPC200_MAGIC).putInt(0).putInt(0x08).putInt(0x1234).array()
        val out = Cpc200StreamFramer().feed(bad + Cpc200Serializer.heartbeat())
        assertEquals(listOf(Cpc200MessageType.HEARTBEAT), out.map { it.type })
    }

    @Test
    fun framerReassemblesLargeVideoAcrossReads() {
        val payload = ByteArray(300_000) { (it % 251).toByte() }
        val bytes = frame(0x06, payload)
        val framer = Cpc200StreamFramer()
        val out = bytes.toList().chunked(16_384).flatMap { framer.feed(it.toByteArray()) }
        assertEquals(1, out.size)
        assertArrayEquals(payload, out[0].payload)
    }

    // ---------------- parsing ----------------

    @Test
    fun pluggedCarPlayWithWifiFlag() {
        val m = Cpc200Parser.parse(Cpc200RawFrame(0x02, payloadInts(3, 1))) as Cpc200Message.Plugged
        assertEquals(Cpc200PhoneType.CARPLAY, m.phoneType)
        assertEquals(1, m.wifi)
        assertEquals("wireless", m.transport)
        assertEquals(8, m.payloadSize)
    }

    @Test
    fun pluggedWiredAndShortForms() {
        val wired = Cpc200Parser.parsePlugged(payloadInts(3, 0))
        assertEquals("wired", wired.transport)
        val short = Cpc200Parser.parsePlugged(payloadInts(3))
        assertNull(short.wifi)
        assertEquals("unknown", short.transport)
        val empty = Cpc200Parser.parsePlugged(ByteArray(0))
        assertEquals(Cpc200PhoneType.UNKNOWN, empty.phoneType)
    }

    @Test
    fun videoHeaderFields() {
        val nal = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2)
        val p = payloadInts(2400, 960, 7, 123456, 0x10) + nal
        val v = Cpc200Parser.parse(Cpc200RawFrame(0x06, p)) as Cpc200Message.Video
        assertEquals(2400, v.width)
        assertEquals(960, v.height)
        assertEquals(7, v.encoderState)
        assertEquals(123456L, v.headerPtsMs)
        assertEquals(0x10, v.flags)
        assertArrayEquals(nal, v.h264)
    }

    @Test
    fun videoPtsIsUnsigned() {
        val p = payloadInts(1, 1, 0, -1, 0) + byteArrayOf(0, 0, 1, 0x41)
        val v = Cpc200Parser.parseVideo(p)!!
        assertEquals(0xFFFF_FFFFL, v.headerPtsMs)
    }

    @Test
    fun audioVariants() {
        val head = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(4).putFloat(0.5f).putInt(1).array()
        val cmd = Cpc200Parser.parseAudio(head + byteArrayOf(10))!!
        assertEquals(10, cmd.audioCommand)
        val pcm = Cpc200Parser.parseAudio(head + ByteArray(640))!!
        assertEquals(640, pcm.pcm!!.size)
        assertEquals(4, pcm.decodeType)
        val dur = Cpc200Parser.parseAudio(head + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(2f).array())!!
        assertEquals(2f, dur.volumeDuration)
    }

    @Test
    fun commandAndUnknown() {
        val c = Cpc200Parser.parse(Cpc200RawFrame(0x08, payloadInts(1010))) as Cpc200Message.Command
        assertEquals(Cpc200Command.PROJECTION_DISCONNECTED, c.command)
        val o = Cpc200Parser.parse(Cpc200RawFrame(0x77, ByteArray(3))) as Cpc200Message.Other
        assertEquals(Cpc200MessageType.UNKNOWN, o.type)
    }

    @Test
    fun nightModeSendsCommandAndFile() {
        val night = Cpc200Serializer.nightMode(true).map { roundTrip(it) }
        assertEquals(Cpc200MessageType.COMMAND, night[0].type)
        assertEquals(Cpc200Command.ENABLE_NIGHT_MODE.id, le(night[0].payload).int)
        val f = le(night[1].payload); val nl = f.int; val name = ByteArray(nl).also { f.get(it) }
        assertEquals("/tmp/night_mode\u0000", String(name, Charsets.US_ASCII))
        assertEquals(4, f.int); assertEquals(1, f.int)
        assertEquals(Cpc200Command.DISABLE_NIGHT_MODE.id, le(roundTrip(Cpc200Serializer.nightMode(false)[0]).payload).int)
    }
}
