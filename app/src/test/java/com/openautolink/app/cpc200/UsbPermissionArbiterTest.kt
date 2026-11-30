// SPDX-License-Identifier: GPL-3.0-or-later
package com.openautolink.app.cpc200

import com.openautolink.app.transport.cpc200.usb.Cpc200UsbSelection
import com.openautolink.app.transport.cpc200.usb.PermissionDecision
import com.openautolink.app.transport.cpc200.usb.UsbDeviceInfo
import com.openautolink.app.transport.cpc200.usb.UsbInterfaceInfo
import com.openautolink.app.transport.cpc200.usb.UsbPermissionArbiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbPermissionArbiterTest {
    private val old = "/dev/bus/usb/001/007"
    private val live = "/dev/bus/usb/001/005"

    @Test
    fun grantForTheWaitedLiveDeviceIsGranted() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.GRANTED, a.onResult(live, granted = true, pathIsLive = true, nowMs = 3_000))
        assertNull(a.waitingFor)
    }

    @Test
    fun gmStaleDialogGrantForDeadPathEndsTheWaitImmediately() {
        // Dongle re-enumerated 007 -> 005 while 007's dialog was up. We now wait on 005.
        // User taps the stale 007 dialog: system says granted=true for 007.
        val a = UsbPermissionArbiter()
        a.beginWait(old, 0)
        assertEquals(PermissionDecision.RETRY_DEVICE_GONE, a.onDetached(old))
        assertTrue(a.staleDialogPossible)
        a.beginWait(live, 1_000)
        val d = a.onResult(old, granted = true, pathIsLive = false, nowMs = 4_000)
        assertEquals(PermissionDecision.RETRY_STALE_ANSWER, d)
        assertNull("wait must end, not hang", a.waitingFor)
        assertFalse("the stale dialog was answered, so it is closed", a.staleDialogPossible)
    }

    @Test
    fun answerForAnyOtherPathWhileWaitingIsStale() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.RETRY_STALE_ANSWER, a.onResult(old, true, pathIsLive = true, nowMs = 5_000))
    }

    @Test
    fun answerForWaitedPathThatIsNoLongerLiveIsStale() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.RETRY_STALE_ANSWER, a.onResult(live, true, pathIsLive = false, nowMs = 5_000))
    }

    @Test
    fun noAnswerTimesOutAt12sAndFlagsPossibleStaleDialog() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.NONE, a.poll(11_999))
        assertEquals(PermissionDecision.RETRY_TIMEOUT, a.poll(12_000))
        assertTrue(a.staleDialogPossible)
        assertTrue(a.uiHint(12_000)!!.contains("Close the old USB dialog first"))
    }

    @Test
    fun hintWhileWaitingMatchesBehaviour() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        val hint = a.uiHint(2_000)!!
        assertTrue(hint, hint.contains(live))
        assertTrue(hint, hint.contains("asks again in 10s"))
        assertFalse(hint.contains("old USB dialog"))
        // After a detach (GM keeps that dialog up) the next wait warns about it.
        a.onDetached(live)
        a.beginWait(old, 3_000)
        assertTrue(a.uiHint(3_000)!!.startsWith("Close the old USB dialog first."))
    }

    @Test
    fun fastDenialIsSystemDismissalSlowDenialIsUser() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.RETRY_DISMISSED, a.onResult(live, false, true, 300))
        a.beginWait(live, 10_000)
        assertEquals(PermissionDecision.DENIED, a.onResult(live, false, true, 14_000))
    }

    @Test
    fun outOfBandGrantOnlyForWaitedPath() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.NONE, a.onGrantedOutOfBand(old))
        assertEquals(PermissionDecision.GRANTED, a.onGrantedOutOfBand(live))
    }

    @Test
    fun detachOfAnotherDeviceDoesNotEndWait() {
        val a = UsbPermissionArbiter()
        a.beginWait(live, 0)
        assertEquals(PermissionDecision.NONE, a.onDetached(old))
        assertEquals(live, a.waitingFor)
    }

    @Test
    fun resultWithNoWaitIsIgnored() {
        val a = UsbPermissionArbiter()
        assertEquals(PermissionDecision.NONE, a.onResult(live, true, true, 0))
    }

    // ---------------- device selection ----------------

    private fun dev(vararg ifs: UsbInterfaceInfo, pid: Int = 0x1520) = UsbDeviceInfo(live, 0x1314, pid, ifs.toList())
    private val vendor = UsbInterfaceInfo(0, 0xFF, 0, 0, hasBulkIn = true, hasBulkOut = true)
    private val storage = UsbInterfaceInfo(1, 0x08, 6, 0x50, hasBulkIn = true, hasBulkOut = true)

    @Test
    fun selectsVendorInterfaceNeverStorage() {
        val d = dev(storage, vendor)
        assertEquals(Cpc200UsbSelection.Kind.PROTOCOL, Cpc200UsbSelection.classify(d))
        assertEquals(0, Cpc200UsbSelection.protocolInterface(d)!!.index)
    }

    @Test
    fun storageOnlyDongleIsReportedNotClaimed() {
        val d = dev(storage, pid = 0x1521)
        assertEquals(Cpc200UsbSelection.Kind.STORAGE_ONLY, Cpc200UsbSelection.classify(d))
        assertNull(Cpc200UsbSelection.protocolInterface(d))
    }

    @Test
    fun otherVendorsAreIgnored() {
        val other = UsbDeviceInfo("/dev/bus/usb/001/002", 0x05ac, 0x12a8, listOf(vendor))
        assertEquals(Cpc200UsbSelection.Kind.NOT_DONGLE, Cpc200UsbSelection.classify(other))
        assertNull(Cpc200UsbSelection.pick(listOf(other)))
        assertEquals(live, Cpc200UsbSelection.pick(listOf(other, dev(vendor)))!!.path)
    }
}
