// SPDX-License-Identifier: GPL-3.0-or-later
//
// In-car readable event log for the CPC200 backend: USB, permission, PLUGGED, mic, video and
// supervisor events, each with a wall-clock timestamp. Every USB line names the device path
// (callers include it; see Cpc200UsbLink / Cpc200Session).
//
// Pure Kotlin core. The app installs [sink] to also forward to logcat + OAL's DiagnosticLog.
package com.openautolink.app.diagnostics.cpc200

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter

object Cpc200Log {
    const val CAPACITY = 1_000
    private val fmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val lines = ArrayDeque<String>(CAPACITY)
    private val _version = MutableStateFlow(0L)
    /** Bumps on every new line; the UI collects this and calls [snapshot]. */
    val version: StateFlow<Long> = _version.asStateFlow()

    /** Receives each full timestamped line (the on-device log file). Must not throw or block. */
    @Volatile var lineSink: ((String) -> Unit)? = null

    /** Extra destination (logcat, DiagnosticLog). Must not throw. */
    @Volatile var sink: ((String) -> Unit)? = null

    /** Clock seam for tests. */
    @Volatile var timeSource: () -> LocalTime = { LocalTime.now() }

    fun log(message: String) {
        val line = "${fmt.format(timeSource())} $message"
        synchronized(lines) {
            if (lines.size >= CAPACITY) lines.removeFirst()
            lines.addLast(line)
        }
        _version.value = _version.value + 1
        runCatching { lineSink?.invoke(line) }
        runCatching { sink?.invoke(message) }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() {
        synchronized(lines) { lines.clear() }
        _version.value = _version.value + 1
    }
}
