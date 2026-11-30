// SPDX-License-Identifier: GPL-3.0-or-later
//
// On-device copy of the CPC200 log so a drive's log survives an app restart, a crash or the car
// cutting power. Kept in the app's private files dir; nothing leaves the car.
//
//   cpc200-log.txt       this run (appended line by line, capped at MAX_BYTES, then rotated)
//   cpc200-log.prev.txt  the previous run, shown on the diagnostics screen as "Previous run"
//
// Pure java.io: no android.* imports, unit-testable.
package com.openautolink.app.diagnostics.cpc200

import java.io.File
import java.io.FileWriter
import java.util.concurrent.Executors

class Cpc200LogFile(private val dir: File, private val maxBytes: Long = MAX_BYTES) {
    companion object {
        const val MAX_BYTES = 2L * 1024 * 1024
        const val CURRENT = "cpc200-log.txt"
        const val PREVIOUS = "cpc200-log.prev.txt"
    }

    private val current = File(dir, CURRENT)
    private val previous = File(dir, PREVIOUS)
    private val writerThread = Executors.newSingleThreadExecutor { r -> Thread(r, "Cpc200-LogFile").apply { isDaemon = true } }
    private var writer: FileWriter? = null
    private var written = 0L

    /** Start a new run: the last run becomes "previous". */
    fun startRun() {
        dir.mkdirs()
        if (current.exists() && current.length() > 0) {
            previous.delete()
            current.renameTo(previous)
        }
        writer = FileWriter(current, false)
        written = 0
    }

    /** Queue one already-timestamped line. Never throws, never blocks the caller. */
    fun append(line: String) {
        runCatching { writerThread.execute { writeNow(line) } }
    }

    /** Synchronous write for the crash handler (the process is about to die). */
    fun appendNow(line: String) = synchronized(this) { writeNow(line) }

    @Synchronized
    private fun writeNow(line: String) {
        val w = writer ?: return
        try {
            w.write(line); w.write("\n"); w.flush()
            written += line.length + 1
            if (written > maxBytes) {
                // Keep the newest half: roll this file to previous and start again.
                w.close()
                previous.delete()
                current.renameTo(previous)
                writer = FileWriter(current, false)
                written = 0
            }
        } catch (_: Exception) {
        }
    }

    fun readPrevious(maxLines: Int = 2_000): List<String> = readTail(previous, maxLines)

    fun readCurrent(maxLines: Int = 2_000): List<String> = readTail(current, maxLines)

    private fun readTail(f: File, maxLines: Int): List<String> =
        runCatching { if (f.exists()) f.readLines().takeLast(maxLines) else emptyList() }.getOrDefault(emptyList())
}
