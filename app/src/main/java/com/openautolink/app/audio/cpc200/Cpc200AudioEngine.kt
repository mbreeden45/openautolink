// SPDX-License-Identifier: GPL-3.0-or-later
//
// Executes [Cpc200AudioAction]s: playback through OAL's AudioPlayerImpl (five pre-allocated
// per-purpose AudioTracks with ducking), per-stream audio focus, and the mic uplink.
//
// Focus handling ported from carlink_native audio/AudioFocusController.kt (MIT License): each
// CarPlay stream holds focus with the usage/gain of its AAOS CarAudioContext while it plays; a
// permanent media loss (driver switched to radio) pauses the phone.
package com.openautolink.app.audio.cpc200

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import com.openautolink.app.audio.AudioFrame
import com.openautolink.app.audio.AudioPlayerImpl
import com.openautolink.app.transport.AudioPurpose
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Message

class Cpc200AudioEngine(
    context: Context,
    private val log: (String) -> Unit,
    /** Send a command to the dongle (e.g. PAUSE on permanent media focus loss). */
    private val sendCommand: (Cpc200Command) -> Unit,
    /** Send one 20 ms mic chunk to the dongle at the given decodeType. */
    private val sendMic: (ByteArray, Int) -> Unit,
    /** Mic started/stopped: lets the owner upgrade the foreground service type. */
    private val onMicActive: (Boolean) -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val player = AudioPlayerImpl(audioManager, holdSessionFocus = false).also { it.initialize() }
    private val mic = Cpc200MicCapture(context, log)
    private val controller = Cpc200AudioController(nowMs = { SystemClock.uptimeMillis() })
    private val lock = Any()
    private val focusRequests = HashMap<FocusChannel, AudioFocusRequest>()

    val micPermissionGranted: Boolean get() = mic.hasPermission()
    val micDecodeType: Int? get() = synchronized(lock) { controller.currentMicDecodeType }
    val focusHeld: Set<FocusChannel> get() = synchronized(lock) { controller.heldFocus }
    val activePurposes: Set<AudioPurpose> get() = player.stats.value.activePurposes
    val underruns: Map<AudioPurpose, Long> get() = player.stats.value.underruns

    fun onAudio(m: Cpc200Message.Audio) = run(synchronized(lock) { controller.onAudio(m) })

    fun onCommand(c: Cpc200Command) = run(synchronized(lock) { controller.onCommand(c) })

    fun onUserPlay() = synchronized(lock) { controller.onUserPlay() }

    /** Session ended: mic off, focus released, tracks stopped. */
    fun reset() {
        run(synchronized(lock) { controller.reset() })
        for (p in AudioPurpose.entries) player.stopPurpose(p)
    }

    private fun run(actions: List<Cpc200AudioAction>) {
        for (a in actions) {
            try {
                execute(a)
            } catch (t: Throwable) {
                log("[AUDIO] action ${a.javaClass.simpleName} failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun execute(a: Cpc200AudioAction) {
        when (a) {
            is Cpc200AudioAction.Play -> player.onAudioFrame(
                AudioFrame(AudioFrame.DIRECTION_PLAYBACK, a.purpose, a.sampleRate, a.channels, a.pcm),
            )
            is Cpc200AudioAction.Stop -> player.stopPurpose(a.purpose)
            is Cpc200AudioAction.SetVolume -> player.setVolume(a.purpose, a.volume)
            is Cpc200AudioAction.RequestFocus -> requestFocus(a.channel)
            is Cpc200AudioAction.AbandonFocus -> abandonFocus(a.channel)
            is Cpc200AudioAction.MicStart -> {
                val dt = a.decodeType
                val ok = mic.start(dt) { pcm -> sendMic(pcm, dt) }
                log("[MIC] start for ${a.reason} decodeType=$dt (${Cpc200MicFormat.sampleRate(dt)} Hz) -> ${if (ok) "capturing" else "FAILED"}")
                if (ok) onMicActive(true)
            }
            is Cpc200AudioAction.MicStop -> {
                mic.stop()
                log("[MIC] stop (${a.reason})")
                onMicActive(false)
            }
            is Cpc200AudioAction.SendCommand -> sendCommand(a.command)
            is Cpc200AudioAction.Log -> log(a.message)
        }
    }

    private fun attributes(c: FocusChannel): Pair<Int, AudioAttributes> {
        val (gain, usage, content) = when (c) {
            FocusChannel.MEDIA -> Triple(AudioManager.AUDIOFOCUS_GAIN, AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC)
            FocusChannel.NAVIGATION -> Triple(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.CONTENT_TYPE_SPEECH)
            FocusChannel.ASSISTANT -> Triple(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, AudioAttributes.USAGE_ASSISTANT, AudioAttributes.CONTENT_TYPE_SPEECH)
            FocusChannel.CALL -> Triple(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.CONTENT_TYPE_SPEECH)
        }
        return gain to AudioAttributes.Builder().setUsage(usage).setContentType(content).build()
    }

    private fun requestFocus(c: FocusChannel) {
        val (gain, attrs) = attributes(c)
        val req = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { change -> onFocusChange(c, change) }
            .build()
        val result = audioManager.requestAudioFocus(req)
        synchronized(lock) { focusRequests[c] = req }
        log("[FOCUS] $c request -> ${when (result) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "GRANTED"
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "DELAYED"
            else -> "FAILED (playing anyway)"
        }}")
    }

    private fun abandonFocus(c: FocusChannel) {
        val req = synchronized(lock) { focusRequests.remove(c) } ?: return
        audioManager.abandonAudioFocusRequest(req)
        log("[FOCUS] $c abandoned")
    }

    private fun onFocusChange(c: FocusChannel, change: Int) {
        val name = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
            else -> change.toString()
        }
        log("[FOCUS] $c change=$name")
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            synchronized(lock) { focusRequests.remove(c) }
            run(synchronized(lock) { controller.onFocusLost(c, permanent = true) })
        }
    }
}
