// SPDX-License-Identifier: GPL-3.0-or-later
//
// Decides what to do with every AUDIO_DATA message and audio-related COMMAND from the dongle:
// which OAL playback purpose gets the PCM, when to take/abandon audio focus per stream, when the
// head-unit microphone runs and at which rate, and media ducking.
//
// Stream semantics ported from carlink_native CarlinkManager.processAudioData /
// handleAudioCommand and audio/AudioFocusController.kt (MIT License):
//   audioType 1 = media, 2 = navigation, 3 = phone call, 4 = Siri
//   AudioCommand 1..13 (output, input config, call, nav, siri, media, alert start/stop)
// Improvement over the reference: the mic stays open while ANY reason (Siri, call,
// START_RECORD_AUDIO) still needs it, so a Siri-stop during a call no longer kills the call mic.
//
// Pure Kotlin: produces [Cpc200AudioAction]s, executed by Cpc200AudioEngine.
package com.openautolink.app.audio.cpc200

import com.openautolink.app.transport.AudioPurpose
import com.openautolink.app.transport.cpc200.Cpc200AudioFormats
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Message

/** Audio focus channel per stream (matches the AAOS CarAudioContext of each usage). */
enum class FocusChannel { MEDIA, NAVIGATION, ASSISTANT, CALL }

sealed class Cpc200AudioAction {
    data class Play(val purpose: AudioPurpose, val sampleRate: Int, val channels: Int, val pcm: ByteArray) : Cpc200AudioAction()
    data class Stop(val purpose: AudioPurpose) : Cpc200AudioAction()
    data class SetVolume(val purpose: AudioPurpose, val volume: Float) : Cpc200AudioAction()
    data class RequestFocus(val channel: FocusChannel) : Cpc200AudioAction()
    data class AbandonFocus(val channel: FocusChannel) : Cpc200AudioAction()
    /** Start (or re-open at a new rate) the head-unit mic. decodeType is 3 (8 kHz) or 5 (16 kHz). */
    data class MicStart(val decodeType: Int, val reason: String) : Cpc200AudioAction()
    data class MicStop(val reason: String) : Cpc200AudioAction()
    data class SendCommand(val command: Cpc200Command) : Cpc200AudioAction()
    data class Log(val message: String) : Cpc200AudioAction()
}

object Cpc200AudioStream {
    const val MEDIA = 1
    const val NAVIGATION = 2
    const val PHONE_CALL = 3
    const val SIRI = 4

    fun purpose(audioType: Int): AudioPurpose = when (audioType) {
        NAVIGATION -> AudioPurpose.NAVIGATION
        PHONE_CALL -> AudioPurpose.PHONE_CALL
        SIRI -> AudioPurpose.ASSISTANT
        else -> AudioPurpose.MEDIA
    }

    fun focus(audioType: Int): FocusChannel? = when (audioType) {
        MEDIA -> FocusChannel.MEDIA
        NAVIGATION -> FocusChannel.NAVIGATION
        PHONE_CALL -> FocusChannel.CALL
        SIRI -> FocusChannel.ASSISTANT
        else -> null
    }
}

object Cpc200AudioCommand {
    const val OUTPUT_START = 1
    const val OUTPUT_STOP = 2
    const val INPUT_CONFIG = 3
    const val PHONECALL_START = 4
    const val PHONECALL_STOP = 5
    const val NAVI_START = 6
    const val NAVI_STOP = 7
    const val SIRI_START = 8
    const val SIRI_STOP = 9
    const val MEDIA_START = 10
    const val MEDIA_STOP = 11
    const val ALERT_START = 12
    const val ALERT_STOP = 13

    fun name(id: Int): String = when (id) {
        OUTPUT_START -> "OUTPUT_START"; OUTPUT_STOP -> "OUTPUT_STOP"; INPUT_CONFIG -> "INPUT_CONFIG"
        PHONECALL_START -> "PHONECALL_START"; PHONECALL_STOP -> "PHONECALL_STOP"
        NAVI_START -> "NAVI_START"; NAVI_STOP -> "NAVI_STOP"; SIRI_START -> "SIRI_START"; SIRI_STOP -> "SIRI_STOP"
        MEDIA_START -> "MEDIA_START"; MEDIA_STOP -> "MEDIA_STOP"; ALERT_START -> "ALERT_START"; ALERT_STOP -> "ALERT_STOP"
        else -> "AUDIO_CMD($id)"
    }
}

/** Mic uplink formats. The dongle's input buffer is a fixed 640 B (16 kHz x 20 ms x 2 B). */
object Cpc200MicFormat {
    const val CHUNK_MS = 20
    const val DEFAULT_DECODE_TYPE = 5

    fun isVoiceDecodeType(decodeType: Int): Boolean = decodeType == 3 || decodeType == 5 || decodeType == 6 || decodeType == 7

    /** Clamp to what the dongle accepts: 3 = 8 kHz stays, everything else becomes 5 = 16 kHz. */
    fun clamp(decodeType: Int): Int = if (decodeType == 3) 3 else DEFAULT_DECODE_TYPE

    fun sampleRate(decodeType: Int): Int = if (clamp(decodeType) == 3) 8_000 else 16_000

    /** 20 ms of mono 16-bit PCM: 320 B at 8 kHz, 640 B at 16 kHz. */
    fun chunkBytes(decodeType: Int): Int = sampleRate(decodeType) * 2 * CHUNK_MS / 1000
}

/** Pure helpers (unit-tested). */
object Cpc200MicSignal {
    /** True if any byte of [buf] up to [length] is non-zero (digital silence is all zeros). */
    fun hasSignal(buf: ByteArray, length: Int = buf.size): Boolean {
        for (i in 0 until length) if (buf[i].toInt() != 0) return true
        return false
    }

    /** Candidate order with the last proven source first. */
    fun order(preferred: Int?, sources: List<Int>): List<Int> =
        if (preferred == null || preferred !in sources) sources else listOf(preferred) + sources.filter { it != preferred }
}

class Cpc200AudioController(
    private val nowMs: () -> Long,
    private val mediaFocusCooldownMs: Long = 5_000L,
) {
    private val focusHeld = HashSet<FocusChannel>()
    private val micReasons = LinkedHashSet<String>()
    private var micDecodeType: Int? = null
    private var lastInputDecodeType = Cpc200MicFormat.DEFAULT_DECODE_TYPE
    private var mediaFocusSuppressedUntil = Long.MIN_VALUE
    private val seenFormats = HashSet<String>()

    val micRunning: Boolean get() = micDecodeType != null
    val currentMicDecodeType: Int? get() = micDecodeType
    val heldFocus: Set<FocusChannel> get() = focusHeld.toSet()

    /** New session / teardown: release everything. */
    fun reset(): List<Cpc200AudioAction> {
        val out = ArrayList<Cpc200AudioAction>()
        if (micDecodeType != null) out += Cpc200AudioAction.MicStop("session reset")
        micReasons.clear(); micDecodeType = null
        for (c in focusHeld.toList()) out += Cpc200AudioAction.AbandonFocus(c)
        focusHeld.clear()
        lastInputDecodeType = Cpc200MicFormat.DEFAULT_DECODE_TYPE
        seenFormats.clear()
        return out
    }

    fun onAudio(m: Cpc200Message.Audio): List<Cpc200AudioAction> {
        val out = ArrayList<Cpc200AudioAction>(2)
        // Only voice formats (3/5/6/7) steer the uplink rate; media uses 1/2/4.
        if (Cpc200MicFormat.isVoiceDecodeType(m.decodeType)) {
            lastInputDecodeType = m.decodeType
        }
        val cmd = m.audioCommand
        if (cmd != null) {
            out += Cpc200AudioAction.Log("[AUDIO] cmd ${Cpc200AudioCommand.name(cmd)} audioType=${m.audioType} decodeType=${m.decodeType}")
            onAudioCommand(cmd, m.audioType, out)
            return out
        }
        m.volumeDuration?.let { dur ->
            // Dongle-requested duck of media (e.g. under a nav prompt).
            out += Cpc200AudioAction.SetVolume(AudioPurpose.MEDIA, m.volume.coerceIn(0f, 1f))
            out += Cpc200AudioAction.Log("[AUDIO] duck media to ${m.volume} for ${dur}s")
            return out
        }
        val pcm = m.pcm ?: return out
        val purpose = Cpc200AudioStream.purpose(m.audioType)
        val fmt = Cpc200AudioFormats.fromDecodeType(m.decodeType)
        val rate = fmt?.sampleRate ?: 48_000
        val ch = fmt?.channels ?: 2
        if (seenFormats.add("$purpose/$rate/$ch")) {
            out += Cpc200AudioAction.Log("[AUDIO] $purpose stream ${rate}Hz ${ch}ch (audioType=${m.audioType} decodeType=${m.decodeType})")
        }
        Cpc200AudioStream.focus(m.audioType)?.let { requestFocus(it, out) }
        out += Cpc200AudioAction.Play(purpose, rate, ch, pcm)
        return out
    }

    /** COMMAND (0x08) START_RECORD_AUDIO / STOP_RECORD_AUDIO: an iPhone app opened the CarPlay mic. */
    fun onCommand(command: Cpc200Command): List<Cpc200AudioAction> {
        val out = ArrayList<Cpc200AudioAction>(1)
        when (command) {
            Cpc200Command.START_RECORD_AUDIO -> micAdd("record", out)
            Cpc200Command.STOP_RECORD_AUDIO -> micRemove("record", out)
            else -> {}
        }
        return out
    }

    /** The car took media focus away permanently (driver picked radio etc.): pause the phone. */
    fun onFocusLost(channel: FocusChannel, permanent: Boolean): List<Cpc200AudioAction> {
        focusHeld.remove(channel)
        if (channel == FocusChannel.MEDIA && permanent) {
            mediaFocusSuppressedUntil = nowMs() + mediaFocusCooldownMs
            return listOf(
                Cpc200AudioAction.Log("[FOCUS] MEDIA lost permanently - pausing the phone"),
                Cpc200AudioAction.SendCommand(Cpc200Command.PAUSE),
            )
        }
        return emptyList()
    }

    /** The user pressed play (steering wheel / media UI): allow media focus again at once. */
    fun onUserPlay() {
        mediaFocusSuppressedUntil = Long.MIN_VALUE
    }

    private fun requestFocus(c: FocusChannel, out: MutableList<Cpc200AudioAction>) {
        if (c in focusHeld) return
        if (c == FocusChannel.MEDIA && nowMs() < mediaFocusSuppressedUntil) return
        focusHeld += c
        out += Cpc200AudioAction.RequestFocus(c)
    }

    private fun abandon(c: FocusChannel, out: MutableList<Cpc200AudioAction>) {
        if (focusHeld.remove(c)) out += Cpc200AudioAction.AbandonFocus(c)
    }

    private fun onAudioCommand(cmd: Int, audioType: Int, out: MutableList<Cpc200AudioAction>) {
        when (cmd) {
            Cpc200AudioCommand.PHONECALL_START -> micAdd("call", out)
            Cpc200AudioCommand.PHONECALL_STOP -> {
                micRemove("call", out)
                out += Cpc200AudioAction.Stop(AudioPurpose.PHONE_CALL)
                abandon(FocusChannel.CALL, out)
            }
            Cpc200AudioCommand.SIRI_START -> micAdd("siri", out)
            Cpc200AudioCommand.SIRI_STOP -> {
                micRemove("siri", out)
                out += Cpc200AudioAction.Stop(AudioPurpose.ASSISTANT)
                abandon(FocusChannel.ASSISTANT, out)
            }
            Cpc200AudioCommand.NAVI_STOP -> {
                out += Cpc200AudioAction.Stop(AudioPurpose.NAVIGATION)
                abandon(FocusChannel.NAVIGATION, out)
                out += Cpc200AudioAction.SetVolume(AudioPurpose.MEDIA, 1f)
            }
            // Media paused on the phone: give the car's own sources the output back. The OAL
            // media slot idles itself out after 5 s, so a quick resume doesn't glitch.
            Cpc200AudioCommand.MEDIA_STOP -> abandon(FocusChannel.MEDIA, out)
            Cpc200AudioCommand.MEDIA_START -> onUserPlay()
            Cpc200AudioCommand.ALERT_STOP -> out += Cpc200AudioAction.Stop(AudioPurpose.ALERT)
            Cpc200AudioCommand.INPUT_CONFIG -> {
                val wanted = Cpc200MicFormat.clamp(lastInputDecodeType)
                if (micDecodeType != null && micDecodeType != wanted) {
                    micDecodeType = wanted
                    out += Cpc200AudioAction.MicStart(wanted, "input config ${micReasons.joinToString("+")}")
                }
            }
            else -> {} // OUTPUT_START/STOP, NAVI_START, ALERT_START: informational
        }
    }

    private fun micAdd(reason: String, out: MutableList<Cpc200AudioAction>) {
        micReasons += reason
        val wanted = Cpc200MicFormat.clamp(lastInputDecodeType)
        if (micDecodeType != wanted) {
            micDecodeType = wanted
            out += Cpc200AudioAction.MicStart(wanted, micReasons.joinToString("+"))
        }
    }

    private fun micRemove(reason: String, out: MutableList<Cpc200AudioAction>) {
        micReasons.remove(reason)
        if (micReasons.isEmpty() && micDecodeType != null) {
            micDecodeType = null
            out += Cpc200AudioAction.MicStop("$reason ended")
        }
    }
}
