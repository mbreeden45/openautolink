// SPDX-License-Identifier: GPL-3.0-or-later
//
// Head-unit microphone -> dongle uplink. The dongle has no mic ("Box No Mic!"), and the iPhone
// uses the CarPlay mic for Siri, calls and any app that records, so silence here is silence
// everywhere.
//
// Ported from carlink_native audio/MicrophoneCaptureManager.kt (MIT License):
//  - Source order tuned for GM gminfo37: VOICE_RECOGNITION (Built-In Mic, Harman AEC/NS chain)
//    -> MIC -> VOICE_COMMUNICATION (GM routes it to mic_for_vc, which is digital silence unless a
//    native telephony call is up) -> CAMCORDER.
//  - Each candidate is probed for 240 ms; all-zero sources are skipped; the winner is remembered.
//  - 20 ms chunks paced by the capture clock, sent straight to USB.
// Differences: AGC is attached best-effort as the brief asks (carlink dropped it), and the
// silence logic is shared with the JVM-tested [Cpc200MicSignal].
package com.openautolink.app.audio.cpc200

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import androidx.core.content.ContextCompat

class Cpc200MicCapture(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    companion object {
        private const val PROBE_MS = 240
        val SOURCES = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.CAMCORDER,
        )

        fun sourceName(s: Int): String = when (s) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
            else -> "source=$s"
        }
    }

    private val lock = Any()
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val effects = ArrayList<AudioEffect>()
    @Volatile private var validatedSource: Int? = null
    @Volatile var currentDecodeType: Int? = null
        private set

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Start (or restart at a new rate) capture. [sink] receives exact 20 ms chunks on the capture
     * thread; it must not block for long (a USB bulk write is fine).
     */
    fun start(decodeType: Int, sink: (ByteArray) -> Unit): Boolean = synchronized(lock) {
        val dt = Cpc200MicFormat.clamp(decodeType)
        if (running && currentDecodeType == dt) return true
        stopLocked()
        if (!hasPermission()) {
            log("[MIC] RECORD_AUDIO not granted - cannot capture. Allow the microphone for this app.")
            return false
        }
        val rate = Cpc200MicFormat.sampleRate(dt)
        val chunk = Cpc200MicFormat.chunkBytes(dt)
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            log("[MIC] invalid min buffer for ${rate}Hz: $minBuf")
            return false
        }
        val bufSize = maxOf(minBuf * 3, chunk * 8)

        var chosen: AudioRecord? = null
        var chosenSource = -1
        var fallback: AudioRecord? = null
        var fallbackSource = -1
        for (src in Cpc200MicSignal.order(validatedSource, SOURCES)) {
            val r = create(src, rate, bufSize) ?: continue
            if (src == validatedSource) { chosen = r; chosenSource = src; break }
            if (probe(r, chunk)) {
                log("[MIC] ${sourceName(src)} delivers audio - using it")
                validatedSource = src
                chosen = r; chosenSource = src
                break
            }
            log("[MIC] ${sourceName(src)} is silent - trying next")
            if (fallback == null) { fallback = r; fallbackSource = src } else release(r)
        }
        if (chosen == null) {
            if (fallback == null) {
                log("[MIC] no AudioRecord source could be opened")
                return false
            }
            log("[MIC] all sources silent during probe - keeping ${sourceName(fallbackSource)} (cabin may just be quiet)")
            logSilenceDiagnostics()
            chosen = fallback; chosenSource = fallbackSource
        } else if (fallback != null) {
            release(fallback)
        }
        try {
            if (chosen.recordingState != AudioRecord.RECORDSTATE_RECORDING) chosen.startRecording()
        } catch (e: IllegalStateException) {
            log("[MIC] startRecording failed: ${e.message}")
            release(chosen)
            return false
        }
        attachEffects(chosen.audioSessionId)
        record = chosen
        currentDecodeType = dt
        running = true
        val r = chosen
        thread = Thread({ captureLoop(r, chunk, sink) }, "Cpc200-Mic").apply { start() }
        log("[MIC] capture started ${rate}Hz mono decodeType=$dt chunk=${chunk}B src=${sourceName(chosenSource)}")
        true
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        if (!running && record == null) return
        running = false
        thread?.let { t -> t.interrupt(); runCatching { t.join(500) } }
        thread = null
        effects.forEach { runCatching { it.release() } }
        effects.clear()
        record?.let { release(it) }
        record = null
        currentDecodeType = null
        log("[MIC] capture stopped")
    }

    private fun captureLoop(r: AudioRecord, chunk: Int, sink: (ByteArray) -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var sent = 0L
        var silent = 0L
        var warned = false
        while (running) {
            val out = ByteArray(chunk)
            var filled = 0
            while (filled < chunk && running) {
                val n = r.read(out, filled, chunk - filled)
                if (n < 0) {
                    log("[MIC] read error $n - capture thread exiting")
                    running = false
                    return
                }
                filled += n
            }
            if (filled < chunk) break
            if (Cpc200MicSignal.hasSignal(out)) {
                warned = false
            } else {
                silent++
                if (!warned && silent % 100L == 0L) { // ~2 s of digital silence
                    warned = true
                    log("[MIC] WARNING $silent silent chunks so far")
                    logSilenceDiagnostics()
                }
            }
            try { sink(out) } catch (t: Throwable) { log("[MIC] send failed: ${t.message}") }
            sent++
        }
        log("[MIC] capture thread ended: chunks=$sent silent=$silent")
    }

    private fun create(src: Int, rate: Int, bufSize: Int): AudioRecord? = try {
        val r = AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        if (r.state == AudioRecord.STATE_INITIALIZED) r else {
            log("[MIC] ${sourceName(src)} failed to initialise"); r.release(); null
        }
    } catch (e: Exception) {
        log("[MIC] ${sourceName(src)}: ${e.javaClass.simpleName}: ${e.message}"); null
    }

    private fun probe(r: AudioRecord, chunk: Int): Boolean = try {
        r.startRecording()
        val buf = ByteArray(chunk)
        var elapsed = 0
        var heard = false
        while (elapsed < PROBE_MS && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            val n = r.read(buf, 0, buf.size)
            if (n <= 0) break
            if (Cpc200MicSignal.hasSignal(buf, n)) { heard = true; break }
            elapsed += Cpc200MicFormat.CHUNK_MS
        }
        heard
    } catch (e: IllegalStateException) {
        log("[MIC] probe failed: ${e.message}"); false
    }

    /** Best effort: each effect is optional; the handle is kept BEFORE enabling so it is always released. */
    private fun attachEffects(sessionId: Int) {
        fun attach(name: String, available: Boolean, create: () -> AudioEffect?) {
            if (!available) { log("[MIC] $name not available"); return }
            try {
                val fx = create() ?: run { log("[MIC] $name create returned null"); return }
                effects += fx
                val rc = fx.setEnabled(true)
                log("[MIC] $name ${if (fx.enabled) "enabled" else "not enabled (rc=$rc)"}")
            } catch (e: Exception) {
                log("[MIC] $name attach failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        attach("AEC", AcousticEchoCanceler.isAvailable()) { AcousticEchoCanceler.create(sessionId) }
        attach("NS", NoiseSuppressor.isAvailable()) { NoiseSuppressor.create(sessionId) }
        attach("AGC", AutomaticGainControl.isAvailable()) { AutomaticGainControl.create(sessionId) }
    }

    private fun release(r: AudioRecord) {
        runCatching { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() }
        runCatching { r.release() }
    }

    /** Explain silence: Android marks clients it silences (background mic restriction). */
    private fun logSilenceDiagnostics() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val configs = am.activeRecordingConfigurations
            log("[MIC] active recording sessions: ${configs.size}")
            for (c in configs) log("[MIC]   source=${sourceName(c.clientAudioSource)} silenced=${c.isClientSilenced} device=${c.audioDevice?.type}")
            if (configs.any { it.isClientSilenced }) {
                log("[MIC] Android is SILENCING this app's capture: the microphone foreground service must be running (open the app once while parked).")
            }
        } catch (e: Exception) {
            log("[MIC] diagnostics unavailable: ${e.message}")
        }
    }
}
