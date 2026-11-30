// SPDX-License-Identifier: GPL-3.0-or-later
//
// The ONE connection state machine for the CPC200 backend.
//
// Ported from carlink_native connection/ConnectionSupervisor.kt (MIT License), which fixed
// "stuck on Connecting" bugs caused by connecting inside UI coroutine scopes.
//
// Guarantees:
//  - Runs in its own scope (never a UI scope). The caller passes a process-lifetime scope.
//  - Single flight: at most one attempt runs; concurrent requests coalesce.
//  - Cancellation safe: an interrupted attempt always tears down and reports disconnected.
//  - Retries forever with capped backoff (a car can sit with USB power cut for minutes).
//  - Watchdog: a silent dongle at startup, or a stalled stream, is restarted.
//
// Pure Kotlin + coroutines; no android.* imports.
package com.openautolink.app.session.cpc200

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ConnectResult {
    /** Link open and protocol started. The phone may not be connected yet. */
    CONNECTED,
    /** No 1314:1520/1521 device on the bus (dongle booting, or USB power cut). */
    NO_DEVICE,
    /** The dongle is present but exposes no vendor (0xff) interface: storage-only / U-Disk. */
    NO_PROTOCOL_INTERFACE,
    /** The user pressed Deny. */
    PERMISSION_DENIED,
    /** Stale dialog answer, device re-enumerated, dismissal or timeout: re-prompt soon. */
    PERMISSION_RETRY,
    /** Anything else: open/claim failed, adapter error. */
    FAILED,
}

enum class WatchdogAction { NONE, RESTART, CONNECT }

data class WatchdogSnapshot(
    val wanted: Boolean,
    val attemptActive: Boolean,
    val reconnectPending: Boolean,
    val disconnected: Boolean,
    val streaming: Boolean,
    /** Uptime when the protocol was started, or 0 when not running. */
    val adapterStartedAtMs: Long,
    /** Uptime of the last frame from the dongle, or 0. */
    val lastRxMs: Long,
    val nowMs: Long,
)

object ReconnectPolicy {
    const val INITIAL_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 30_000L
    /** Re-prompt quickly after a stale/dismissed/timed-out dialog. */
    const val PERMISSION_RETRY_DELAY_MS = 750L
    /** After a real "Deny", don't nag: ask again in a minute. */
    const val PERMISSION_DENIED_DELAY_MS = 60_000L
    /** Settle time between tear-down and reopen on a forced restart. */
    const val RESTART_SETTLE_MS = 2_000L

    fun delayMs(attempt: Int, result: ConnectResult): Long = when (result) {
        ConnectResult.PERMISSION_DENIED -> PERMISSION_DENIED_DELAY_MS
        ConnectResult.PERMISSION_RETRY -> PERMISSION_RETRY_DELAY_MS
        else -> minOf(INITIAL_DELAY_MS * (1L shl attempt.coerceIn(0, 4)), MAX_DELAY_MS)
    }
}

object WatchdogPolicy {
    /** The dongle must say something within this long after the protocol starts. */
    const val STARTUP_SILENCE_MS = 25_000L
    /** While streaming, total silence this long means the link is stalled. */
    const val STREAM_STALL_MS = 20_000L

    fun evaluate(s: WatchdogSnapshot): WatchdogAction {
        if (!s.wanted || s.attemptActive) return WatchdogAction.NONE
        if (s.disconnected && !s.reconnectPending) return WatchdogAction.CONNECT
        if (s.adapterStartedAtMs > 0L) {
            val silentSinceStart = s.lastRxMs < s.adapterStartedAtMs
            if (silentSinceStart && s.nowMs - s.adapterStartedAtMs > STARTUP_SILENCE_MS) return WatchdogAction.RESTART
            if (s.streaming && s.nowMs - s.lastRxMs > STREAM_STALL_MS) return WatchdogAction.RESTART
        }
        return WatchdogAction.NONE
    }
}

interface SupervisorHooks {
    /** Find, permission, open, start protocol. Runs on the supervisor's scope. */
    suspend fun connect(): ConnectResult
    /** Release everything. Idempotent; safe at any time. */
    fun teardown()
    fun markDisconnected()
    fun snapshot(nowMs: Long): WatchdogSnapshot
    fun log(message: String)
    /** Next retry time for the UI ("retrying in 8 s"). */
    fun onRetryScheduled(result: ConnectResult, delayMs: Long) {}
}

class Cpc200Supervisor(
    private val scope: CoroutineScope,
    private val hooks: SupervisorHooks,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val watchdogIntervalMs: Long = 5_000L,
) {
    private val mutex = Mutex()
    @Volatile private var wanted = false
    @Volatile private var attemptJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile private var attempts = 0
    @Volatile private var lastRestartRequestMs = 0L

    val isWanted: Boolean get() = wanted
    val isAttemptActive: Boolean get() = attemptJob?.isActive == true
    val isReconnectPending: Boolean get() = reconnectJob?.isActive == true
    val attemptCount: Int get() = attempts

    /** Start the watchdog. Idempotent. */
    fun start() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(watchdogIntervalMs)
                runWatchdog()
            }
        }
    }

    fun close() {
        stop()
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /**
     * Ask for a connection; safe from any thread, any number of times.
     * @param skipIfHealthy leave a running session alone (UI re-entry). Pass false when the
     *   hardware changed (USB attach).
     */
    fun connect(reason: String, skipIfHealthy: Boolean = true): Job? {
        wanted = true
        attemptJob?.let {
            if (it.isActive) {
                hooks.log("[SUPERVISOR] connect($reason): attempt already running")
                return it
            }
        }
        if (skipIfHealthy) {
            val snap = hooks.snapshot(clock())
            if (!snap.disconnected && snap.adapterStartedAtMs > 0L) {
                hooks.log("[SUPERVISOR] connect($reason): session already running")
                return null
            }
        }
        cancelReconnect()
        return launchAttempt(reason, fresh = false)
    }

    /** Tear down and connect again; bursts inside the settle window coalesce. */
    fun restart(reason: String, settle: Boolean = true): Job? {
        wanted = true
        val now = clock()
        val active = attemptJob
        if (active?.isActive == true && now - lastRestartRequestMs < ReconnectPolicy.RESTART_SETTLE_MS * 2) {
            hooks.log("[SUPERVISOR] restart($reason): coalesced into running restart")
            return active
        }
        lastRestartRequestMs = now
        cancelReconnect()
        return launchAttempt(reason, fresh = settle)
    }

    /** Intentional stop: no reconnect until [connect]/[restart]. */
    fun stop() {
        wanted = false
        cancelReconnect()
        attemptJob?.cancel()
        attemptJob = null
        attempts = 0
    }

    /** Hard failure observed by the owner (detach, link dead). */
    fun onConnectionLost(reason: String) {
        if (!wanted) return
        if (isAttemptActive || isReconnectPending) return
        hooks.log("[SUPERVISOR] connection lost: $reason")
        hooks.teardown()
        hooks.markDisconnected()
        scheduleReconnect(ConnectResult.FAILED)
    }

    /** Healthy session confirmed (phone plugged / video flowing): reset backoff. */
    fun onHealthy() {
        attempts = 0
    }

    private fun launchAttempt(reason: String, fresh: Boolean): Job {
        attemptJob?.cancel()
        val job = scope.launch {
            mutex.withLock {
                var result = ConnectResult.FAILED
                try {
                    hooks.log("[SUPERVISOR] attempt start (reason=$reason, fresh=$fresh, attempt=${attempts + 1})")
                    hooks.teardown()
                    if (fresh) {
                        hooks.markDisconnected()
                        delay(ReconnectPolicy.RESTART_SETTLE_MS)
                    }
                    result = hooks.connect()
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        hooks.teardown()
                        hooks.markDisconnected()
                    }
                    throw ce
                } catch (t: Throwable) {
                    hooks.log("[SUPERVISOR] attempt crashed: ${t.javaClass.simpleName}: ${t.message}")
                }
                if (result == ConnectResult.CONNECTED) {
                    hooks.log("[SUPERVISOR] attempt connected")
                } else {
                    hooks.log("[SUPERVISOR] attempt failed: $result")
                    hooks.teardown()
                    hooks.markDisconnected()
                    if (wanted) scheduleReconnect(result)
                }
            }
        }
        attemptJob = job
        return job
    }

    private fun scheduleReconnect(result: ConnectResult) {
        cancelReconnect()
        val delayMs = ReconnectPolicy.delayMs(attempts, result)
        if (result != ConnectResult.PERMISSION_RETRY) attempts++
        hooks.log("[SUPERVISOR] retry #$attempts in ${delayMs}ms (after $result)")
        hooks.onRetryScheduled(result, delayMs)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (wanted && !isAttemptActive) launchAttempt("backoff", fresh = false)
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun runWatchdog() {
        val snap = hooks.snapshot(clock())
        when (WatchdogPolicy.evaluate(snap)) {
            WatchdogAction.NONE -> {}
            WatchdogAction.CONNECT -> {
                hooks.log("[WATCHDOG] wanted but idle with no retry scheduled - connecting")
                connect("watchdog-idle")
            }
            WatchdogAction.RESTART -> {
                hooks.log("[WATCHDOG] dongle silent/stalled (lastRx=${snap.lastRxMs} start=${snap.adapterStartedAtMs} now=${snap.nowMs}) - restarting")
                restart("watchdog-stall")
            }
        }
    }
}
