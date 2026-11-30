// SPDX-License-Identifier: GPL-3.0-or-later
//
// Pure decision logic for USB permission on GM's head unit. No android.* imports.
//
// GM behaviour this exists for (observed in carlink_native field logs):
//  - Permission is per device INSTANCE. The dongle re-enumerates with a new path
//    (/dev/bus/usb/001/007 -> 001/005) on mode switches and USB power cuts.
//  - GM's permission dialog does NOT close when its device detaches. Tapping that stale dialog
//    delivers granted=true for the DEAD path, while a wait on the live path never completes.
//
// Rules implemented here:
//  - Only one wait at a time, bound to one path.
//  - An answer for any path other than the waited one (or for a path that is gone) ends the
//    wait immediately with RETRY_STALE_ANSWER so the caller re-prompts for the live device.
//  - The waited device detaching ends the wait with RETRY_DEVICE_GONE.
//  - No answer within [timeoutMs] (~12 s) ends the wait with RETRY_TIMEOUT.
//  - After GONE or TIMEOUT an unanswered dialog may still be on screen; [staleDialogPossible]
//    stays true until some dialog answer arrives, and the UI then says
//    "close the old USB dialog first".
package com.openautolink.app.transport.cpc200.usb

enum class PermissionDecision {
    /** Still waiting (or nothing to decide). */
    NONE,
    GRANTED,
    /** The user pressed Deny on the dialog for the live device. */
    DENIED,
    /** A denial so fast it was the system dismissing the dialog, not a person. Short retry. */
    RETRY_DISMISSED,
    /** An answer arrived for a different / dead device instance. Re-prompt now. */
    RETRY_STALE_ANSWER,
    /** The device we were waiting on detached. Re-prompt the next live instance. */
    RETRY_DEVICE_GONE,
    /** Nobody answered within the timeout. Re-prompt. */
    RETRY_TIMEOUT,
}

class UsbPermissionArbiter(
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val dismissWindowMs: Long = DISMISS_WINDOW_MS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 12_000L
        const val DISMISS_WINDOW_MS = 1_500L
    }

    private data class Wait(val path: String, val startedAtMs: Long)

    private var wait: Wait? = null
    private var stalePath: String? = null
    private var lastDecision: PermissionDecision = PermissionDecision.NONE

    @get:Synchronized
    val waitingFor: String? get() = wait?.path

    /** True while an earlier dialog may still be on screen with nobody having answered it. */
    @get:Synchronized
    val staleDialogPossible: Boolean get() = stalePath != null

    @get:Synchronized
    val staleDialogPath: String? get() = stalePath

    @Synchronized
    fun beginWait(path: String, nowMs: Long) {
        wait = Wait(path, nowMs)
        lastDecision = PermissionDecision.NONE
    }

    /** The system delivered an answer (ACTION_USB_PERMISSION) for [path]. */
    @Synchronized
    fun onResult(path: String, granted: Boolean, pathIsLive: Boolean, nowMs: Long): PermissionDecision {
        // Any answer means that dialog is now closed.
        if (path == stalePath) stalePath = null
        val w = wait ?: return PermissionDecision.NONE
        if (path != w.path || !pathIsLive) {
            // Classic GM failure: the old dialog was tapped; the live device was never prompted
            // for in a way the user could see. Stop waiting and ask again for the live one.
            return end(PermissionDecision.RETRY_STALE_ANSWER)
        }
        if (granted) return end(PermissionDecision.GRANTED)
        return end(
            if (nowMs - w.startedAtMs < dismissWindowMs) PermissionDecision.RETRY_DISMISSED
            else PermissionDecision.DENIED,
        )
    }

    /** hasPermission() turned true for the waited path without a broadcast (attach grant). */
    @Synchronized
    fun onGrantedOutOfBand(path: String): PermissionDecision {
        val w = wait ?: return PermissionDecision.NONE
        if (w.path != path) return PermissionDecision.NONE
        return end(PermissionDecision.GRANTED)
    }

    @Synchronized
    fun onDetached(path: String): PermissionDecision {
        val w = wait ?: return PermissionDecision.NONE
        if (w.path != path) return PermissionDecision.NONE
        // GM leaves this device's dialog up. Remember it so the UI can warn about it.
        stalePath = path
        return end(PermissionDecision.RETRY_DEVICE_GONE)
    }

    /** Call periodically while waiting. */
    @Synchronized
    fun poll(nowMs: Long): PermissionDecision {
        val w = wait ?: return PermissionDecision.NONE
        if (nowMs - w.startedAtMs >= timeoutMs) {
            stalePath = w.path
            return end(PermissionDecision.RETRY_TIMEOUT)
        }
        return PermissionDecision.NONE
    }

    /** The caller gave up on the wait (session cancelled). Dialog may still be up. */
    @Synchronized
    fun abandon() {
        wait?.let { stalePath = it.path }
        wait = null
    }

    @Synchronized
    fun secondsLeft(nowMs: Long): Long {
        val w = wait ?: return 0
        return ((timeoutMs - (nowMs - w.startedAtMs)).coerceAtLeast(0) + 999) / 1000
    }

    private fun end(d: PermissionDecision): PermissionDecision {
        wait = null
        lastDecision = d
        return d
    }

    /** On-screen text. Every sentence describes something the code actually does. */
    @Synchronized
    fun uiHint(nowMs: Long): String? {
        val w = wait ?: return if (stalePath != null)
            "An old USB dialog may still be open. Close the old USB dialog first; the app will ask again."
        else null
        val left = secondsLeft(nowMs)
        val base = "Tap Allow on the USB prompt for the CarPlay dongle (${w.path}). " +
            "If there is no answer the app asks again in ${left}s."
        return if (stalePath != null) "Close the old USB dialog first. $base" else base
    }
}
