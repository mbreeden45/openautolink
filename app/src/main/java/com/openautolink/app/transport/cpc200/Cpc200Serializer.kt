// SPDX-License-Identifier: GPL-3.0-or-later
//
// Host -> dongle message serialization for the CPC200-CCPA.
//
// Portions ported from carlink_native protocol/MessageSerializer.kt (MIT License).
// See THIRD_PARTY_LICENSES.md.
//
// Pure Kotlin (no org.json, no android.*), so every byte is unit-testable on the JVM.
package com.openautolink.app.transport.cpc200

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Cpc200Serializer {

    fun header(type: Cpc200MessageType, payloadLength: Int): ByteArray =
        ByteBuffer.allocate(CPC200_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CPC200_MAGIC)
            .putInt(payloadLength)
            .putInt(type.id)
            .putInt(type.id.inv())
            .array()

    fun message(type: Cpc200MessageType, payload: ByteArray = ByteArray(0)): ByteArray =
        header(type, payload.size) + payload

    private fun le(capacity: Int): ByteBuffer = ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN)

    fun heartbeat(): ByteArray = message(Cpc200MessageType.HEARTBEAT)

    fun command(command: Cpc200Command): ByteArray =
        message(Cpc200MessageType.COMMAND, le(4).putInt(command.id).array())

    fun open(config: Cpc200Config): ByteArray =
        message(
            Cpc200MessageType.OPEN,
            le(28)
                .putInt(config.width)
                .putInt(config.height)
                .putInt(config.fps)
                .putInt(config.format)
                .putInt(config.packetMax)
                .putInt(config.iBoxVersion)
                .putInt(config.phoneWorkMode)
                .array(),
        )

    /** SEND_FILE: nameLen(4, incl. NUL) + name + NUL + contentLen(4) + content. */
    fun sendFile(path: String, content: ByteArray): ByteArray {
        val name = (path + "\u0000").toByteArray(Charsets.US_ASCII)
        return message(
            Cpc200MessageType.SEND_FILE,
            le(4 + name.size + 4 + content.size)
                .putInt(name.size)
                .put(name)
                .putInt(content.size)
                .put(content)
                .array(),
        )
    }

    fun sendInt(file: Cpc200File, value: Int): ByteArray = sendFile(file.path, le(4).putInt(value).array())

    /**
     * BOX_SETTINGS JSON. Deliberately minimal: it does not rename the dongle (box/BT/Wi-Fi names)
     * or change its radio channel, so an already-paired iPhone keeps recognizing it.
     */
    fun boxSettingsJson(config: Cpc200Config, syncTimeSeconds: Long): String {
        val fields = linkedMapOf<String, Any>(
            "mediaDelay" to config.mediaDelay,
            "syncTime" to syncTimeSeconds,
            // Firmware expects the AA size keys to exist; AA is disabled (android_work_mode = 0).
            "androidAutoSizeW" to 1920,
            "androidAutoSizeH" to 1080,
            "mediaSound" to if (config.mediaSampleRate == 44_100) 0 else 1,
            "callQuality" to config.wireCallQuality,
            "autoConn" to true,
            "autoPlay" to false,
        )
        return fields.entries.joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
            "\"$k\":" + when (v) {
                is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
                else -> v.toString()
            }
        }
    }

    fun boxSettings(config: Cpc200Config, syncTimeSeconds: Long): ByteArray =
        message(
            Cpc200MessageType.BOX_SETTINGS,
            boxSettingsJson(config, syncTimeSeconds).toByteArray(Charsets.US_ASCII),
        )

    /** Single touch, coordinates normalized 0..1, sent as 0..10000. */
    fun touch(action: Cpc200TouchAction, x: Float, y: Float): ByteArray =
        message(
            Cpc200MessageType.TOUCH,
            le(16)
                .putInt(action.id)
                .putInt((x * 10_000).toInt().coerceIn(0, 10_000))
                .putInt((y * 10_000).toInt().coerceIn(0, 10_000))
                .putInt(0)
                .array(),
        )

    data class TouchPoint(val x: Float, val y: Float, val action: Cpc200MultiTouchAction, val id: Int)

    /** Multi touch: per point x(float) y(float) action(int) id(int), coordinates 0..1. */
    fun multiTouch(points: List<TouchPoint>): ByteArray {
        val buf = le(points.size * 16)
        for (p in points) {
            buf.putFloat(p.x.coerceIn(0f, 1f))
            buf.putFloat(p.y.coerceIn(0f, 1f))
            buf.putInt(p.action.id)
            buf.putInt(p.id)
        }
        return message(Cpc200MessageType.MULTI_TOUCH, buf.array())
    }

    /**
     * Day/night for CarPlay's map and UI. Sent two ways because firmwares differ: the
     * ENABLE/DISABLE_NIGHT_MODE command, and the /tmp/night_mode file (1 = night).
     */
    fun nightMode(night: Boolean): List<ByteArray> = listOf(
        command(if (night) Cpc200Command.ENABLE_NIGHT_MODE else Cpc200Command.DISABLE_NIGHT_MODE),
        sendInt(Cpc200File.NIGHT_MODE, if (night) 1 else 0),
    )

    /** Mic uplink PCM (used from Milestone 2). audioType 3 = voice input. */
    fun micAudio(pcm: ByteArray, decodeType: Int, audioType: Int = 3): ByteArray =
        message(
            Cpc200MessageType.AUDIO_DATA,
            le(12 + pcm.size).putInt(decodeType).putFloat(0f).putInt(audioType).put(pcm).array(),
        )
}

/**
 * The messages sent at the start of EVERY session, in order. The heartbeat is NOT part of this
 * list: [Cpc200AdapterDriver] starts it before the first of these is written.
 *
 * Every session re-asserts the choices that decide whether this app works at all, because the
 * dongle persists them and may have drifted (another app, a reset):
 *  - DPI file (lives in /tmp, lost on every dongle power cycle)
 *  - OPEN with the panel size
 *  - BOX_SETTINGS with autoConn=true and callQuality <= 1
 *  - android_work_mode = 0 (CarPlay only, no Android Auto negotiation)
 *  - host microphone, audio over USB (not Bluetooth)
 *  - AUTO_CONNECT_ENABLE, then WIFI_ENABLE last (the dongle's own radio toward the iPhone)
 */
object Cpc200InitSequence {
    data class Step(val label: String, val bytes: ByteArray)

    fun build(config: Cpc200Config, syncTimeSeconds: Long): List<Step> = buildList {
        add(Step("DPI=${config.dpi}", Cpc200Serializer.sendInt(Cpc200File.DPI, config.dpi)))
        add(Step("OPEN ${config.width}x${config.height}@${config.fps}", Cpc200Serializer.open(config)))
        add(Step("BOX_SETTINGS ${Cpc200Serializer.boxSettingsJson(config, syncTimeSeconds)}",
            Cpc200Serializer.boxSettings(config, syncTimeSeconds)))
        add(Step("android_work_mode=0", Cpc200Serializer.sendInt(Cpc200File.ANDROID_WORK_MODE, 0)))
        add(Step(if (config.useHostMic) "MIC(host)" else "BOX_MIC",
            Cpc200Serializer.command(if (config.useHostMic) Cpc200Command.MIC else Cpc200Command.BOX_MIC)))
        add(Step("AUDIO_TRANSFER_OFF(usb audio)", Cpc200Serializer.command(Cpc200Command.AUDIO_TRANSFER_OFF)))
        add(Step(if (config.dongleWifi5g) "WIFI_5G(dongle radio)" else "WIFI_24G(dongle radio)",
            Cpc200Serializer.command(if (config.dongleWifi5g) Cpc200Command.WIFI_5G else Cpc200Command.WIFI_24G)))
        add(Step("AUTO_CONNECT_ENABLE", Cpc200Serializer.command(Cpc200Command.AUTO_CONNECT_ENABLE)))
        add(Step("WIFI_ENABLE(dongle radio)", Cpc200Serializer.command(Cpc200Command.WIFI_ENABLE)))
    }
}
