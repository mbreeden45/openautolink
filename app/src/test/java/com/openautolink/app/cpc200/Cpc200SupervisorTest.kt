// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.session.cpc200.ConnectResult
import com.openautolink.app.session.cpc200.Cpc200Supervisor
import com.openautolink.app.session.cpc200.ReconnectPolicy
import com.openautolink.app.session.cpc200.SupervisorHooks
import com.openautolink.app.session.cpc200.WatchdogAction
import com.openautolink.app.session.cpc200.WatchdogPolicy
import com.openautolink.app.session.cpc200.WatchdogSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Cpc200SupervisorTest {

    private class Hooks(val scope: TestScope) : SupervisorHooks {
        val results = ArrayDeque<ConnectResult>()
        var connects = 0
        var teardowns = 0
        var gate: CompletableDeferred<Unit>? = null
        var connected = false
        var startedAt = 0L
        var lastRx = 0L
        var streaming = false
        val retries = mutableListOf<Pair<ConnectResult, Long>>()
        override suspend fun connect(): ConnectResult {
            connects++
            gate?.await()
            val r = results.removeFirstOrNull() ?: ConnectResult.CONNECTED
            if (r == ConnectResult.CONNECTED) {
                connected = true
                startedAt = scope.testScheduler.currentTime + 1 // uptime is never 0 on a device
            }
            return r
        }
        override fun teardown() { teardowns++; connected = false; startedAt = 0 }
        override fun markDisconnected() { connected = false }
        override fun snapshot(nowMs: Long) = WatchdogSnapshot(
            wanted = true, attemptActive = false, reconnectPending = false,
            disconnected = !connected, streaming = streaming,
            adapterStartedAtMs = startedAt, lastRxMs = lastRx, nowMs = nowMs,
        )
        override fun log(message: String) {}
        override fun onRetryScheduled(result: ConnectResult, delayMs: Long) { retries += result to delayMs }
    }

    private fun setup(): Triple<TestScope, Hooks, Cpc200Supervisor> {
        val scope = TestScope(StandardTestDispatcher())
        val hooks = Hooks(scope)
        val sup = Cpc200Supervisor(scope, hooks, clock = { scope.testScheduler.currentTime })
        return Triple(scope, hooks, sup)
    }

    @Test
    fun concurrentConnectsAreSingleFlight() {
        val (scope, hooks, sup) = setup()
        hooks.gate = CompletableDeferred()
        sup.connect("a")
        scope.runCurrent()
        sup.connect("b")
        sup.connect("c", skipIfHealthy = false)
        scope.runCurrent()
        assertEquals(1, hooks.connects)
        hooks.gate!!.complete(Unit)
        scope.runCurrent()
        assertTrue(hooks.connected)
        sup.close()
    }

    @Test
    fun healthySessionIsLeftAloneOnUiReentry() {
        val (scope, hooks, sup) = setup()
        sup.connect("first"); scope.runCurrent()
        assertEquals(1, hooks.connects)
        sup.connect("ui-reentry"); scope.runCurrent()
        assertEquals(1, hooks.connects)
        sup.close()
    }

    @Test
    fun retriesForeverWithCappedBackoff() {
        val (scope, hooks, sup) = setup()
        repeat(40) { hooks.results += ConnectResult.NO_DEVICE }
        sup.connect("boot")
        scope.advanceTimeBy(40L * ReconnectPolicy.MAX_DELAY_MS + 10_000)
        assertEquals(41, hooks.connects)
        assertTrue(hooks.connected)
        assertTrue(hooks.retries.all { it.second <= ReconnectPolicy.MAX_DELAY_MS })
        assertEquals(ReconnectPolicy.MAX_DELAY_MS, hooks.retries.maxOf { it.second })
        sup.close()
    }

    @Test
    fun permissionRetryIsFastAndDoesNotGrowBackoff() {
        val (scope, hooks, sup) = setup()
        hooks.results += ConnectResult.PERMISSION_RETRY
        hooks.results += ConnectResult.PERMISSION_RETRY
        sup.connect("attach")
        scope.advanceTimeBy(2 * ReconnectPolicy.PERMISSION_RETRY_DELAY_MS + 100)
        assertEquals(3, hooks.connects)
        assertTrue(hooks.connected)
        assertEquals(0, sup.attemptCount)
        sup.close()
    }

    @Test
    fun deniedWaitsAMinute() {
        assertEquals(60_000L, ReconnectPolicy.delayMs(0, ConnectResult.PERMISSION_DENIED))
    }

    @Test
    fun usbPowerCutThenReturnRecovers() {
        val (scope, hooks, sup) = setup()
        sup.start()
        sup.connect("boot"); scope.runCurrent()
        assertTrue(hooks.connected)
        // Car cuts USB power: link dies, dongle absent for 3 minutes.
        repeat(12) { hooks.results += ConnectResult.NO_DEVICE }
        sup.onConnectionLost("detached")
        assertTrue(!hooks.connected)
        scope.advanceTimeBy(6 * 60_000L)
        assertTrue("reconnects after power returns", hooks.connected)
        sup.close()
    }

    @Test
    fun stopCancelsRetries() {
        val (scope, hooks, sup) = setup()
        repeat(5) { hooks.results += ConnectResult.FAILED }
        sup.connect("x"); scope.runCurrent()
        sup.stop()
        scope.advanceTimeBy(120_000)
        assertEquals(1, hooks.connects)
    }

    @Test
    fun watchdogRestartsSilentDongle() {
        val (scope, hooks, sup) = setup()
        sup.start()
        sup.connect("boot"); scope.runCurrent()
        assertEquals(1, hooks.connects)
        // Dongle never says anything (lastRx stays 0 < startedAt).
        hooks.startedAt = 1 // ensure lastRx(0) < startedAt
        scope.advanceTimeBy(WatchdogPolicy.STARTUP_SILENCE_MS + 10_000 + ReconnectPolicy.RESTART_SETTLE_MS)
        assertTrue("watchdog restarted", hooks.connects >= 2)
        sup.close()
    }

    @Test
    fun watchdogPolicyCases() {
        fun snap(disconnected: Boolean = false, pending: Boolean = false, streaming: Boolean = false,
                 start: Long = 1_000, rx: Long = 0, now: Long = 2_000, active: Boolean = false, wanted: Boolean = true) =
            WatchdogSnapshot(wanted, active, pending, disconnected, streaming, start, rx, now)
        assertEquals(WatchdogAction.NONE, WatchdogPolicy.evaluate(snap(wanted = false, disconnected = true)))
        assertEquals(WatchdogAction.NONE, WatchdogPolicy.evaluate(snap(active = true, disconnected = true)))
        assertEquals(WatchdogAction.CONNECT, WatchdogPolicy.evaluate(snap(disconnected = true, start = 0)))
        assertEquals(WatchdogAction.NONE, WatchdogPolicy.evaluate(snap(disconnected = true, pending = true, start = 0)))
        assertEquals(WatchdogAction.RESTART, WatchdogPolicy.evaluate(snap(now = 1_000 + WatchdogPolicy.STARTUP_SILENCE_MS + 1)))
        assertEquals(WatchdogAction.NONE, WatchdogPolicy.evaluate(snap(rx = 1_500, now = 60_000)))
        assertEquals(WatchdogAction.RESTART, WatchdogPolicy.evaluate(snap(streaming = true, rx = 1_500, now = 1_500 + WatchdogPolicy.STREAM_STALL_MS + 1)))
    }
}
