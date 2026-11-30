// SPDX-License-Identifier: GPL-3.0-or-later
//
// Dongle -> host framing and message parsing for the CPC200-CCPA.
//
// Message layouts ported from carlink_native protocol/MessageParser.kt (MIT License).
// The stream framer is new: it accepts USB bulk reads of any size and alignment, so a short
// read, a header and payload in one transfer, or garbage between frames never desyncs the link.
//
// Pure Kotlin: no android.* imports.
package com.openautolink.app.transport.cpc200

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One complete frame off the wire, before type-specific parsing. */
class Cpc200RawFrame(val typeId: Int, val payload: ByteArray) {
    val type: Cpc200MessageType get() = Cpc200MessageType.fromId(typeId)
}

/**
 * Reassembles frames from arbitrary chunks. Not thread-safe: feed it from the single USB read
 * thread.
 */
class Cpc200StreamFramer(private val maxPayload: Int = CPC200_MAX_PAYLOAD) {
    private var buf = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    /** Bytes skipped while hunting for the next magic (link noise or a lost frame). */
    var resyncBytes: Long = 0
        private set
    var resyncEvents: Long = 0
        private set

    fun reset() {
        start = 0
        end = 0
    }

    /** Append [len] bytes and return every frame that is now complete. */
    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size): List<Cpc200RawFrame> {
        if (len <= 0) return emptyList()
        ensureCapacity(len)
        System.arraycopy(data, off, buf, end, len)
        end += len
        val out = ArrayList<Cpc200RawFrame>(2)
        while (true) {
            val frame = tryExtract() ?: break
            out += frame
        }
        compact()
        return out
    }

    private fun available() = end - start

    private fun intAt(pos: Int): Int =
        (buf[pos].toInt() and 0xFF) or
            ((buf[pos + 1].toInt() and 0xFF) shl 8) or
            ((buf[pos + 2].toInt() and 0xFF) shl 16) or
            ((buf[pos + 3].toInt() and 0xFF) shl 24)

    private fun tryExtract(): Cpc200RawFrame? {
        while (available() >= CPC200_HEADER_SIZE) {
            val magic = intAt(start)
            val length = intAt(start + 4)
            val type = intAt(start + 8)
            val check = intAt(start + 12)
            // Like carlink_native, only enforce the ~type check for types we know; the firmware
            // has not been observed to send unknown types, but they must not wedge the link.
            val typeOk = check == type.inv() || Cpc200MessageType.fromId(type) == Cpc200MessageType.UNKNOWN
            val headerOk = magic == CPC200_MAGIC && length in 0..maxPayload && typeOk
            if (!headerOk) {
                skipToNextMagic()
                continue
            }
            if (available() < CPC200_HEADER_SIZE + length) return null
            val payload = buf.copyOfRange(start + CPC200_HEADER_SIZE, start + CPC200_HEADER_SIZE + length)
            start += CPC200_HEADER_SIZE + length
            return Cpc200RawFrame(type, payload)
        }
        return null
    }

    private fun skipToNextMagic() {
        resyncEvents++
        var p = start + 1
        while (p + 4 <= end && intAt(p) != CPC200_MAGIC) p++
        // Keep up to 3 trailing bytes: they may be the start of a magic split across reads.
        val newStart = if (p + 4 <= end) p else maxOf(start + 1, end - 3)
        resyncBytes += (newStart - start)
        start = newStart
    }

    private fun compact() {
        if (start == end) {
            start = 0
            end = 0
        } else if (start > buf.size / 2) {
            System.arraycopy(buf, start, buf, 0, end - start)
            end -= start
            start = 0
        }
    }

    private fun ensureCapacity(extra: Int) {
        if (end + extra <= buf.size) return
        val live = end - start
        val needed = live + extra
        if (needed > buf.size) {
            var cap = buf.size
            while (cap < needed) cap *= 2
            val nb = ByteArray(cap)
            System.arraycopy(buf, start, nb, 0, live)
            buf = nb
        } else {
            System.arraycopy(buf, start, buf, 0, live)
        }
        start = 0
        end = live
    }
}

sealed class Cpc200Message {
    /**
     * PLUGGED (0x02). carlink_native reads the payload as phoneType + optional wifi flag; the
     * firmware notes call the same fields status/extra. Both raw ints are kept so the in-car log
     * settles which reading is right.
     */
    data class Plugged(
        val phoneTypeRaw: Int,
        val phoneType: Cpc200PhoneType,
        val wifi: Int?,
        val payloadSize: Int,
        val payloadHex: String,
    ) : Cpc200Message() {
        /** null = the dongle did not say. 0 = wired, 1 = wireless per carlink_native's reading. */
        val transport: String
            get() = when (wifi) {
                null -> "unknown"
                0 -> "wired"
                1 -> "wireless"
                else -> "wifi=$wifi"
            }
    }

    object Unplugged : Cpc200Message()

    data class Opened(
        val width: Int, val height: Int, val fps: Int, val format: Int,
        val packetMax: Int, val iBox: Int, val phoneMode: Int,
    ) : Cpc200Message()

    data class Command(val id: Int, val command: Cpc200Command) : Cpc200Message()

    data class Phase(val phase: Int) : Cpc200Message()

    /**
     * VIDEO_DATA (0x06). 20-byte sub-header: width, height, encoderState, PTS (ms, per OAL's
     * gminfo notes; carlink_native named this field "length"), flags. [h264] is a view-free copy
     * of the access unit.
     */
    class Video(
        val width: Int,
        val height: Int,
        val encoderState: Int,
        val headerPtsMs: Long,
        val flags: Int,
        val h264: ByteArray,
    ) : Cpc200Message()

    class Audio(
        val decodeType: Int,
        val volume: Float,
        val audioType: Int,
        /** Non-null for 1-byte stream commands (start/stop of media, siri, call...). */
        val audioCommand: Int?,
        val volumeDuration: Float?,
        val pcm: ByteArray?,
    ) : Cpc200Message()

    data class Text(val type: Cpc200MessageType, val text: String) : Cpc200Message()

    /** MEDIA_DATA (0x2A): now-playing JSON (subtype 1) or album cover image (subtype 3). */
    class MediaData(val subtype: Int, val fields: Map<String, String>, val albumCover: ByteArray?) : Cpc200Message()

    data class Other(val typeId: Int, val type: Cpc200MessageType, val payloadSize: Int) : Cpc200Message()
}

object Cpc200Parser {

    private fun le(p: ByteArray) = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)

    fun hex(bytes: ByteArray, max: Int = 32): String =
        bytes.take(max).joinToString("") { "%02x".format(it) } + if (bytes.size > max) "…" else ""

    fun parse(frame: Cpc200RawFrame): Cpc200Message {
        val p = frame.payload
        return when (frame.type) {
            Cpc200MessageType.PLUGGED -> parsePlugged(p)
            Cpc200MessageType.UNPLUGGED -> Cpc200Message.Unplugged
            Cpc200MessageType.OPEN ->
                if (p.size >= 28) le(p).let {
                    Cpc200Message.Opened(it.int, it.int, it.int, it.int, it.int, it.int, it.int)
                } else Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.COMMAND ->
                if (p.size >= 4) le(p).int.let { Cpc200Message.Command(it, Cpc200Command.fromId(it)) }
                else Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.PHASE ->
                if (p.size >= 4) Cpc200Message.Phase(le(p).int)
                else Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.VIDEO_DATA -> parseVideo(p) ?: Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.AUDIO_DATA -> parseAudio(p) ?: Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.MEDIA_DATA -> parseMediaData(p) ?: Cpc200Message.Other(frame.typeId, frame.type, p.size)
            Cpc200MessageType.SOFTWARE_VERSION,
            Cpc200MessageType.BLUETOOTH_DEVICE_NAME,
            Cpc200MessageType.WIFI_DEVICE_NAME,
            Cpc200MessageType.MANUFACTURER_INFO,
            Cpc200MessageType.BOX_SETTINGS ->
                Cpc200Message.Text(frame.type, printable(p))
            else -> Cpc200Message.Other(frame.typeId, frame.type, p.size)
        }
    }

    fun parsePlugged(p: ByteArray): Cpc200Message.Plugged {
        if (p.size < 4) return Cpc200Message.Plugged(-1, Cpc200PhoneType.UNKNOWN, null, p.size, hex(p))
        val b = le(p)
        val raw = b.int
        val wifi = if (p.size >= 8) b.int else null
        return Cpc200Message.Plugged(raw, Cpc200PhoneType.fromId(raw), wifi, p.size, hex(p))
    }

    fun parseVideo(p: ByteArray): Cpc200Message.Video? {
        if (p.size <= CPC200_VIDEO_HEADER_SIZE) return null
        val b = le(p)
        val w = b.int
        val h = b.int
        val enc = b.int
        val pts = b.int.toLong() and 0xFFFF_FFFFL
        val flags = b.int
        return Cpc200Message.Video(w, h, enc, pts, flags, p.copyOfRange(CPC200_VIDEO_HEADER_SIZE, p.size))
    }

    fun parseAudio(p: ByteArray): Cpc200Message.Audio? {
        if (p.size < 12) return null
        val b = le(p)
        val decodeType = b.int
        val volume = b.float
        val audioType = b.int
        val rest = p.size - 12
        return when {
            rest == 1 -> Cpc200Message.Audio(decodeType, volume, audioType, p[12].toInt() and 0xFF, null, null)
            rest == 4 -> Cpc200Message.Audio(decodeType, volume, audioType, null, b.float, null)
            rest > 0 -> Cpc200Message.Audio(decodeType, volume, audioType, null, null, p.copyOfRange(12, p.size))
            else -> Cpc200Message.Audio(decodeType, volume, audioType, null, null, null)
        }
    }

    fun parseMediaData(p: ByteArray): Cpc200Message.MediaData? {
        if (p.size < 4) return null
        val subtype = le(p).int
        return when (subtype) {
            3 -> Cpc200Message.MediaData(3, emptyMap(), p.copyOfRange(4, p.size))
            1 -> {
                val text = String(p, 4, p.size - 4, Charsets.UTF_8).trimEnd('\u0000')
                Cpc200Message.MediaData(1, FlatJson.parse(text), null)
            }
            else -> Cpc200Message.MediaData(subtype, emptyMap(), null)
        }
    }

    private fun printable(p: ByteArray): String =
        String(p, Charsets.UTF_8).trimEnd('\u0000').filter { it >= ' ' || it == '\n' }.take(200)
}

/**
 * Minimal parser for the dongle's flat now-playing JSON ({"MediaSongName":"..","MediaSongDuration":123}).
 * Values become strings; nested objects/arrays are skipped. Never throws: bad input -> what parsed so far.
 */
object FlatJson {
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var i = text.indexOf('{')
        if (i < 0) return out
        i++
        fun ws() { while (i < text.length && text[i].isWhitespace()) i++ }
        fun str(): String? {
            if (i >= text.length || text[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < text.length) {
                val c = text[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' && i < text.length -> {
                        when (val e = text[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> if (i + 4 <= text.length) {
                                text.substring(i, i + 4).toIntOrNull(16)?.let { sb.append(it.toChar()) }; i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }
        fun skipValue() {
            var depth = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '"') { str(); continue }
                if (c == '{' || c == '[') depth++
                if (c == '}' || c == ']') { if (depth == 0) return; depth-- }
                if (c == ',' && depth == 0) return
                i++
            }
        }
        while (i < text.length) {
            ws()
            if (i >= text.length || text[i] == '}') break
            if (text[i] == ',') { i++; continue }
            val key = str() ?: break
            ws()
            if (i >= text.length || text[i] != ':') break
            i++
            ws()
            if (i >= text.length) break
            when (text[i]) {
                '"' -> str()?.let { out[key] = it }
                '{', '[' -> skipValue()
                else -> {
                    val start = i
                    while (i < text.length && text[i] != ',' && text[i] != '}') i++
                    out[key] = text.substring(start, i).trim()
                }
            }
        }
        return out
    }
}
