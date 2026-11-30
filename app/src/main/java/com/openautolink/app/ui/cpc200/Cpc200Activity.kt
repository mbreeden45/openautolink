// SPDX-License-Identifier: GPL-3.0-or-later
//
// Launcher + USB-attach entry point of the cpc200 build (declared only in
// app/src/cpc200/AndroidManifest.xml). singleTask: the attach intent on every car start lands
// in onCreate (cold) or onNewIntent (warm); both feed the same session.
package com.openautolink.app.ui.cpc200

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.openautolink.app.session.cpc200.Cpc200ConnectionService
import com.openautolink.app.session.cpc200.Cpc200Session
import com.openautolink.app.ui.theme.OpenAutoLinkTheme

class Cpc200Activity : ComponentActivity() {

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Cpc200Session.log("[MIC] RECORD_AUDIO ${if (granted) "granted" else "DENIED - Siri and calls will have no microphone"}")
        // Restart the foreground service now, while visible, so it gains the microphone type.
        if (granted) Cpc200ConnectionService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Cpc200Session.init(applicationContext)
        Cpc200Session.log("[APP] activity onCreate action=${intent?.action}")
        Cpc200ConnectionService.start(this)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Cpc200Session.log("[MIC] asking for microphone permission (one time)")
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        handleIntent(intent)
        setContent { OpenAutoLinkTheme { Cpc200Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Cpc200Session.log("[APP] activity onNewIntent action=${intent.action}")
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Re-assert the foreground service (and its microphone type) every time we are visible.
        Cpc200ConnectionService.start(this)
        Cpc200Session.ensureRunning("activity-start")
    }

    /**
     * Voice keys delivered to the focused app (some GM builds do, most send them to the assistant;
     * for those, choose OAL CarPlay as the car's digital assistant). While an iPhone is connected,
     * the key goes to Siri and is consumed so GM's assistant does not also start.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in VOICE_KEYS) {
            if (event.repeatCount == 0) Cpc200Session.log("[KEY] ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action}")
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                if (Cpc200Session.requestSiri("steering-wheel key")) return true
            } else if (event.action == KeyEvent.ACTION_DOWN && Cpc200Session.status.value.phone != null) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private companion object {
        val VOICE_KEYS = setOf(KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        @Suppress("DEPRECATION")
        val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        Cpc200Session.onAttachIntent(device)
    }
}
