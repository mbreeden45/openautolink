// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.diagnostics.cpc200.Cpc200LogFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class Cpc200LogFileTest {
    @Test
    fun previousRunSurvivesRestart() {
        val dir = Files.createTempDirectory("cpc200log").toFile()
        Cpc200LogFile(dir).apply { startRun(); appendNow("run1 a"); appendNow("run1 b") }
        val second = Cpc200LogFile(dir).apply { startRun(); appendNow("run2 a") }
        assertEquals(listOf("run1 a", "run1 b"), second.readPrevious())
        assertEquals(listOf("run2 a"), second.readCurrent())
        dir.deleteRecursively()
    }

    @Test
    fun rotatesWhenFull() {
        val dir = Files.createTempDirectory("cpc200log").toFile()
        val f = Cpc200LogFile(dir, maxBytes = 50).apply { startRun() }
        repeat(10) { f.appendNow("line-$it-xxxxxxxxxx") }
        assertTrue(f.readCurrent().size < 10)
        assertTrue(f.readPrevious().isNotEmpty())
        dir.deleteRecursively()
    }
}
