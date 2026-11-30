// SPDX-License-Identifier: GPL-3.0-or-later
//
// Protocol driver for an opened CPC200 link: heartbeat-first startup, init sequence, read loop.
//
// Heartbeat-first ordering ported from carlink_native protocol/AdapterDriver.kt (MIT License):
// the dongle's firmware fails ~11.7 s into a cold boot when it runs without heartbeat
// supervision (documents/reference/Firmware/firmware_initialization.md in carlink_native).
//
// Pure Kotlin: the USB side is behind [Cpc200Link].
package com.openautolink.app.transport.cpc200

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A claimed bulk IN/OUT pair. Implemented over UsbDeviceConnection in the app. */
interface Cpc200Link {
    /** Device path, e.g. /dev/bus/usb/001/007. Named in every USB log line. */
    val path: String

    /** Bytes written, or a negative value on failure. Thread-safe is NOT required. */
    fun write(bytes: ByteArray, timeoutMs: Int): Int

    /** Bytes read into [buffer] (> 0), or <= 0 on timeout/error. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    fun close()
}

class Cpc200AdapterDriver(
    private val link: Cpc200Link,
    private val config: Cpc200Config,
    private val log: (String) -> Unit,
    private val onMessage: (Cpc200Message) -> Unit,
    /** Called once when the link is judged dead (write/read failures). */
    private val onLinkDead: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    companion object {
        const val HEARTBEAT_INTERVAL_MS = 2_000L
        const val INIT_STEP_SPACING_MS = 120L
        const val WIFI_CONNECT_DELAY_MS = 600L
        const val WRITE_TIMEOUT_MS = 1_000
        const val READ_TIMEOUT_MS = 1_000
        const val READ_BUFFER_SIZE = 64 * 1024
        /** Consecutive heartbeat write failures that mean the link is gone. */
        const val MAX_HEARTBEAT_FAILURES = 3
        /** A failing read that returns faster than this is an error, not a timeout. */
        const val FAST_FAIL_MS = 5L
        const val MAX_FAST_READ_FAILURES = 50
    }

    private val writeLock = Any()
    private val running = AtomicBoolean(false)
    private val deadReported = AtomicBoolean(false)
    private var heartbeatJob: Job? = null
    private var initJob: Job? = null
    private val framer = Cpc200StreamFramer()

    val heartbeatsSent = AtomicInteger(0)
    private val heartbeatFailures = AtomicInteger(0)
    val startedAtMs = AtomicLong(0)
    /** Uptime of the last frame of any kind from the dongle, 0 if none yet this session. */
    val lastRxMs = AtomicLong(0)
    val framesReceived = AtomicLong(0)
    val bytesReceived = AtomicLong(0)

    val isRunning: Boolean get() = running.get()

    /**
     * Start the heartbeat FIRST, then the init sequence. Returns immediately; the work runs in
     * [scope]. The read loop is separate ([runReadLoop]) because it blocks a thread.
     */
    fun start(scope: CoroutineScope) {
        if (running.getAndSet(true)) return
        startedAtMs.set(nowMs())
        log("[PROTO] ${link.path} start: heartbeat first (every ${HEARTBEAT_INTERVAL_MS}ms), then init")
        heartbeatJob = scope.launch {
            while (isActive && running.get()) {
                val ok = send(Cpc200Serializer.heartbeat())
                if (ok) {
                    heartbeatsSent.incrementAndGet()
                    heartbeatFailures.set(0)
                } else if (heartbeatFailures.incrementAndGet() >= MAX_HEARTBEAT_FAILURES) {
                    reportDead("heartbeat write failed ${heartbeatFailures.get()}x")
                    break
                }
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
        initJob = scope.launch {
            // Let the first heartbeat hit the wire before any init byte.
            while (isActive && running.get() && heartbeatsSent.get() == 0 && heartbeatFailures.get() == 0) {
                delay(10)
            }
            val steps = Cpc200InitSequence.build(config, wallClockSeconds())
            steps.forEachIndexed { i, step ->
                if (!running.get()) return@launch
                val ok = send(step.bytes)
                log("[PROTO] ${link.path} init ${i + 1}/${steps.size} ${step.label} -> ${if (ok) "ok" else "FAILED"}")
                delay(INIT_STEP_SPACING_MS)
            }
            delay(WIFI_CONNECT_DELAY_MS)
            if (running.get()) {
                val ok = sendCommand(Cpc200Command.WIFI_CONNECT)
                log("[PROTO] ${link.path} WIFI_CONNECT(dongle->phone) -> ${if (ok) "ok" else "FAILED"}")
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        heartbeatJob?.cancel()
        initJob?.cancel()
        log("[PROTO] ${link.path} stop: heartbeats=${heartbeatsSent.get()} rxFrames=${framesReceived.get()} " +
            "rxBytes=${bytesReceived.get()} resync=${framer.resyncEvents}/${framer.resyncBytes}B")
    }

    fun send(bytes: ByteArray): Boolean {
        if (!running.get()) return false
        val n = synchronized(writeLock) {
            try {
                link.write(bytes, WRITE_TIMEOUT_MS)
            } catch (t: Throwable) {
                log("[USB] ${link.path} write threw ${t.javaClass.simpleName}: ${t.message}")
                -1
            }
        }
        return n == bytes.size
    }

    fun sendCommand(command: Cpc200Command): Boolean = send(Cpc200Serializer.command(command))

    /**
     * Blocking read loop; run it on a dedicated thread. Returns when [stop] is called or the
     * link dies.
     */
    fun runReadLoop() {
        val buffer = ByteArray(READ_BUFFER_SIZE)
        var fastFailures = 0
        log("[USB] ${link.path} read loop started")
        try {
            while (running.get()) {
                val t0 = nowMs()
                val n = try {
                    link.read(buffer, READ_TIMEOUT_MS)
                } catch (t: Throwable) {
                    log("[USB] ${link.path} read threw ${t.javaClass.simpleName}: ${t.message}")
                    -1
                }
                if (n <= 0) {
                    if (nowMs() - t0 < FAST_FAIL_MS) {
                        if (++fastFailures >= MAX_FAST_READ_FAILURES) {
                            reportDead("read failing immediately ${fastFailures}x (device gone?)")
                            break
                        }
                    } else {
                        fastFailures = 0 // a normal timeout: the dongle is just quiet
                    }
                    continue
                }
                fastFailures = 0
                bytesReceived.addAndGet(n.toLong())
                for (frame in framer.feed(buffer, 0, n)) {
                    framesReceived.incrementAndGet()
                    lastRxMs.set(nowMs())
                    val msg = try {
                        Cpc200Parser.parse(frame)
                    } catch (t: Throwable) {
                        log("[PROTO] ${link.path} parse error type=0x${frame.typeId.toString(16)}: ${t.message}")
                        continue
                    }
                    try {
                        onMessage(msg)
                    } catch (t: Throwable) {
                        log("[PROTO] handler error for ${msg.javaClass.simpleName}: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }
        } finally {
            log("[USB] ${link.path} read loop ended")
        }
    }

    private fun reportDead(reason: String) {
        if (deadReported.getAndSet(true)) return
        log("[USB] ${link.path} link dead: $reason")
        onLinkDead(reason)
    }
}
