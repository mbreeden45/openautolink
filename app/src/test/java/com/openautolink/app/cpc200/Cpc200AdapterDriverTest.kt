// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.transport.cpc200.Cpc200AdapterDriver
import com.openautolink.app.transport.cpc200.Cpc200Command
import com.openautolink.app.transport.cpc200.Cpc200Config
import com.openautolink.app.transport.cpc200.Cpc200Link
import com.openautolink.app.transport.cpc200.Cpc200Message
import com.openautolink.app.transport.cpc200.Cpc200MessageType
import com.openautolink.app.transport.cpc200.Cpc200Serializer
import com.openautolink.app.transport.cpc200.Cpc200StreamFramer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue

@OptIn(ExperimentalCoroutinesApi::class)
class Cpc200AdapterDriverTest {

    private class FakeLink(var failWrites: Boolean = false) : Cpc200Link {
        override val path = "/dev/bus/usb/001/007"
        val writes = mutableListOf<ByteArray>()
        val reads = ConcurrentLinkedQueue<ByteArray>()
        var closed = false
        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            if (failWrites) return -1
            writes += bytes
            return bytes.size
        }
        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            val next = reads.poll() ?: return -1
            System.arraycopy(next, 0, buffer, 0, next.size)
            return next.size
        }
        override fun close() { closed = true }

        fun writtenTypes(): List<Cpc200MessageType> =
            writes.flatMap { Cpc200StreamFramer().feed(it) }.map { it.type }

        fun writtenCommands(): List<Int> = writes.flatMap { Cpc200StreamFramer().feed(it) }
            .filter { it.type == Cpc200MessageType.COMMAND }
            .map { ByteBuffer.wrap(it.payload).order(ByteOrder.LITTLE_ENDIAN).int }
    }

    private fun driver(link: FakeLink, scope: TestScope, msgs: MutableList<Cpc200Message> = mutableListOf(),
                       dead: MutableList<String> = mutableListOf(), now: () -> Long = { scope.testScheduler.currentTime }) =
        Cpc200AdapterDriver(link, Cpc200Config(), log = {}, onMessage = { msgs += it }, onLinkDead = { dead += it },
            nowMs = now, wallClockSeconds = { 1L })

    @Test
    fun heartbeatIsTheFirstThingOnTheWire() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink()
        val d = driver(link, scope)
        d.start(scope)
        scope.runCurrent()
        assertEquals(Cpc200MessageType.HEARTBEAT, link.writtenTypes().first())
        scope.advanceTimeBy(5_000)
        val types = link.writtenTypes()
        assertEquals(Cpc200MessageType.HEARTBEAT, types[0])
        assertTrue("init follows heartbeat", types.drop(1).contains(Cpc200MessageType.OPEN))
        d.stop()
    }

    @Test
    fun heartbeatKeepsRunningEvery2sDuringAndAfterInit() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink()
        val d = driver(link, scope)
        d.start(scope)
        scope.advanceTimeBy(12_100) // covers the 11.7 s cold-boot failure window
        val hb = link.writtenTypes().count { it == Cpc200MessageType.HEARTBEAT }
        assertTrue("expected >= 7 heartbeats in 12.1 s, got $hb", hb >= 7)
        assertEquals(hb, d.heartbeatsSent.get())
        d.stop()
    }

    @Test
    fun everySessionSendsWorkModeAutoConnectAndWifiConnect() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink()
        val d = driver(link, scope)
        d.start(scope)
        scope.advanceTimeBy(3_000)
        val types = link.writtenTypes()
        assertTrue(types.contains(Cpc200MessageType.BOX_SETTINGS))
        assertTrue(types.count { it == Cpc200MessageType.SEND_FILE } >= 2) // dpi + android_work_mode
        val cmds = link.writtenCommands()
        assertTrue(cmds.contains(Cpc200Command.AUTO_CONNECT_ENABLE.id))
        assertTrue(cmds.contains(Cpc200Command.WIFI_ENABLE.id))
        assertEquals(Cpc200Command.WIFI_CONNECT.id, cmds.last())
        d.stop()
    }

    @Test
    fun stopHaltsHeartbeat() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink()
        val d = driver(link, scope)
        d.start(scope)
        scope.advanceTimeBy(4_100)
        d.stop()
        val before = link.writes.size
        scope.advanceTimeBy(10_000)
        assertEquals(before, link.writes.size)
        assertTrue(!d.send(Cpc200Serializer.heartbeat()))
    }

    @Test
    fun repeatedHeartbeatFailureReportsLinkDead() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink(failWrites = true)
        val dead = mutableListOf<String>()
        val d = driver(link, scope, dead = dead)
        d.start(scope)
        scope.advanceTimeBy(10_000)
        assertEquals(1, dead.size)
        d.stop()
    }

    @Test
    fun readLoopParsesAndDispatchesThenStopsOnFastFailures() {
        val scope = TestScope(StandardTestDispatcher())
        val link = FakeLink()
        val msgs = mutableListOf<Cpc200Message>()
        val dead = mutableListOf<String>()
        val plugged = Cpc200Serializer.header(Cpc200MessageType.PLUGGED, 8) +
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(1).array()
        // Split one frame across two reads.
        link.reads += plugged.copyOfRange(0, 10)
        link.reads += plugged.copyOfRange(10, plugged.size)
        // Constant clock => every empty read counts as a fast failure => loop ends.
        val d = driver(link, scope, msgs, dead, now = { 1_000L })
        d.start(scope)
        d.runReadLoop()
        val p = msgs.filterIsInstance<Cpc200Message.Plugged>().single()
        assertEquals(1, p.wifi)
        assertEquals(1, dead.size)
        assertTrue(d.lastRxMs.get() > 0)
        d.stop()
    }
}
