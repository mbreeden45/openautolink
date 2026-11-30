// SPDX-License-Identifier: GPL-3.0-or-later
//
// Application class of the cpc200 build type (swapped in by app/src/cpc200/AndroidManifest.xml).
// It deliberately starts NOTHING from OalApplication: no Android Auto, no Bluetooth advertiser,
// no native CarPlay, no VHAL/EV runtimes, no network. Only the CPC200 USB session.
package com.openautolink.app

import android.app.Application
import com.openautolink.app.session.cpc200.Cpc200Session

class Cpc200Application : Application() {
    override fun onCreate() {
        super.onCreate()
        Cpc200Session.init(this)
    }
}
