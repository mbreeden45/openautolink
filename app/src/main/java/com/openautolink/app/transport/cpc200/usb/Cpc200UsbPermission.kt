// SPDX-License-Identifier: GPL-3.0-or-later
//
// Android side of USB permission for the dongle. The decisions live in [UsbPermissionArbiter];
// this class only talks to UsbManager and the permission broadcast.
//
// Order per attempt:
//  1. hasPermission() -> done (GM's attach prompt usually grants it).
//  2. Poll hasPermission() for ~1.5 s (an attach-launch grant can land late). Abort, without
//     prompting, the moment the device is no longer on the bus.
//  3. requestPermission() once for this device instance, then wait <= 12 s, ending early on:
//     an answer for this path, an answer for ANY other/dead path (GM stale dialog), this
//     device detaching, or hasPermission() turning true out of band.
package com.openautolink.app.transport.cpc200.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

class Cpc200UsbPermission(
    private val context: Context,
    private val usbManager: UsbManager,
    private val log: (String) -> Unit,
    val arbiter: UsbPermissionArbiter = UsbPermissionArbiter(),
) {
    companion object {
        const val IMPLICIT_GRANT_POLL_MS = 1_500L
        private const val POLL_STEP_MS = 100L
        private const val WAIT_STEP_MS = 250L
    }

    private val action = context.packageName + ".CPC200_USB_PERMISSION"
    @Volatile private var pending: CompletableDeferred<PermissionDecision>? = null
    @Volatile private var registered = false

    private fun now() = SystemClock.uptimeMillis()

    fun isAttached(path: String): Boolean = runCatching { usbManager.deviceList.containsKey(path) }.getOrDefault(false)

    private fun has(device: UsbDevice): Boolean = runCatching { usbManager.hasPermission(device) }.getOrDefault(false)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != action) return
            @Suppress("DEPRECATION")
            val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val path = dev?.deviceName ?: "?"
            val live = isAttached(path)
            val waiting = arbiter.waitingFor
            val d = arbiter.onResult(path, granted, live, now())
            log("[USB_PERM] $path answer granted=$granted live=$live waitingFor=$waiting -> $d")
            if (d != PermissionDecision.NONE) pending?.complete(d)
        }
    }

    /** Process lifetime: register once so no answer is ever lost between attempts. */
    fun register() {
        if (registered) return
        registered = true
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** From the USB_DEVICE_DETACHED broadcast. */
    fun onDetached(path: String) {
        val d = arbiter.onDetached(path)
        if (d != PermissionDecision.NONE) {
            log("[USB_PERM] $path detached while its dialog was pending -> $d (GM keeps that dialog open)")
            pending?.complete(d)
        }
    }

    suspend fun obtain(device: UsbDevice): PermissionDecision {
        val path = device.deviceName
        if (has(device)) {
            log("[USB_PERM] $path already granted")
            return PermissionDecision.GRANTED
        }
        // Brief poll: the attach-dialog grant can land a moment after the attach intent.
        var waited = 0L
        while (waited < IMPLICIT_GRANT_POLL_MS) {
            delay(POLL_STEP_MS)
            waited += POLL_STEP_MS
            if (!isAttached(path)) {
                log("[USB_PERM] $path detached before prompting - not prompting a dead device")
                return PermissionDecision.RETRY_DEVICE_GONE
            }
            if (has(device)) {
                log("[USB_PERM] $path granted by attach prompt after ${waited}ms")
                return PermissionDecision.GRANTED
            }
        }
        if (!isAttached(path)) return PermissionDecision.RETRY_DEVICE_GONE

        val def = CompletableDeferred<PermissionDecision>()
        pending = def
        arbiter.beginWait(path, now())
        val stale = arbiter.staleDialogPath
        log("[USB_PERM] $path requestPermission (wait <= ${arbiter.timeoutMs / 1000}s" +
            (if (stale != null) "; old dialog for $stale may still be open" else "") + ")")
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            usbManager.requestPermission(device, pi)
        } catch (t: Throwable) {
            log("[USB_PERM] $path requestPermission threw ${t.javaClass.simpleName}: ${t.message}")
            arbiter.abandon()
            pending = null
            return PermissionDecision.RETRY_DEVICE_GONE
        }
        try {
            while (true) {
                if (def.isCompleted) return def.await()
                if (has(device)) {
                    val d = arbiter.onGrantedOutOfBand(path)
                    log("[USB_PERM] $path granted (hasPermission poll)")
                    return if (d == PermissionDecision.NONE) PermissionDecision.GRANTED else d
                }
                if (!isAttached(path)) {
                    val d = arbiter.onDetached(path)
                    log("[USB_PERM] $path vanished while waiting -> $d")
                    if (d != PermissionDecision.NONE) return d
                }
                val t = arbiter.poll(now())
                if (t != PermissionDecision.NONE) {
                    log("[USB_PERM] $path no answer in ${arbiter.timeoutMs / 1000}s -> $t (re-prompting)")
                    return t
                }
                withTimeoutOrNull(WAIT_STEP_MS) { def.await() }?.let { return it }
            }
        } finally {
            pending = null
            if (arbiter.waitingFor == path) arbiter.abandon()
        }
    }
}
