// SPDX-License-Identifier: GPL-3.0-or-later
//
// Launcher + USB-attach entry point of the cpc200 build (declared only in
// app/src/cpc200/AndroidManifest.xml). singleTask: the attach intent on every car start lands
// in onCreate (cold) or onNewIntent (warm); both feed the same session.
package com.openautolink.app.ui.cpc200

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.openautolink.app.session.cpc200.Cpc200ConnectionService
import com.openautolink.app.session.cpc200.Cpc200Session
import com.openautolink.app.ui.theme.OpenAutoLinkTheme

class Cpc200Activity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Cpc200Session.init(applicationContext)
        Cpc200Session.log("[APP] activity onCreate action=${intent?.action}")
        Cpc200ConnectionService.start(this)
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
        Cpc200Session.ensureRunning("activity-start")
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        @Suppress("DEPRECATION")
        val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        Cpc200Session.onAttachIntent(device)
    }
}
