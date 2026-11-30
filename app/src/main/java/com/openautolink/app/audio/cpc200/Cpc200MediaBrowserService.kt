// SPDX-License-Identifier: GPL-3.0-or-later
//
// Makes the CPC200 build an AAOS media source so the car routes steering-wheel media keys to it
// and can show now-playing. The browse tree is intentionally empty: CarPlay's own UI is the
// browser; this service only publishes the session token.
package com.openautolink.app.audio.cpc200

import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import androidx.media.MediaBrowserServiceCompat
import com.openautolink.app.session.cpc200.Cpc200Session

class Cpc200MediaBrowserService : MediaBrowserServiceCompat() {
    override fun onCreate() {
        super.onCreate()
        Cpc200Session.init(applicationContext)
        Cpc200MediaSession.token?.let { sessionToken = it }
        Cpc200Session.log("[MEDIA] browser service bound (token ${if (sessionToken != null) "set" else "MISSING"})")
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot =
        BrowserRoot("cpc200_root", null)

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        result.sendResult(mutableListOf())
    }
}
