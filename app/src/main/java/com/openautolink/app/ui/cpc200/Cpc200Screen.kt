// SPDX-License-Identifier: GPL-3.0-or-later
//
// Projection screen for the cpc200 build: one SurfaceView locked to the decoded (crop-corrected)
// aspect ratio and letterboxed in black, never stretched; a status card until video flows; and
// an in-car readable log panel.
//
// The SurfaceView is created once (AndroidView factory). Aspect changes resize it, which only
// fires surfaceChanged: the Surface and the codec survive, so a size change cannot flicker.
package com.openautolink.app.ui.cpc200

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.openautolink.app.diagnostics.cpc200.Cpc200Log
import com.openautolink.app.input.cpc200.Cpc200TouchMapper
import com.openautolink.app.input.cpc200.Cpc200TouchTracker
import com.openautolink.app.session.cpc200.Cpc200Phase
import com.openautolink.app.session.cpc200.Cpc200Session

@Composable
fun Cpc200Screen() {
    val status by Cpc200Session.status.collectAsState()
    var showLog by remember { mutableStateOf(false) }
    val vw = if (status.videoWidth > 0) status.videoWidth else Cpc200Session.config.width
    val vh = if (status.videoHeight > 0) status.videoHeight else Cpc200Session.config.height
    val streaming = status.phase == Cpc200Phase.STREAMING

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        ProjectionSurface(
            Modifier.aspectRatio(vw.toFloat() / vh.toFloat(), matchHeightConstraintsFirst = false),
            videoW = vw, videoH = vh,
        )
        if (!streaming) StatusCard(status, Modifier.align(Alignment.Center))
        if (showLog || !streaming) {
            LogPanel(
                Modifier.align(Alignment.BottomStart)
                    .fillMaxWidth(if (streaming) 0.6f else 1f)
                    .fillMaxHeight(if (streaming) 0.6f else 0.45f)
                    .background(Color(0xCC000000)),
            )
        }
        if (status.micActive) {
            Text("● MIC", color = Color(0xFFFF5252), fontSize = 18.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp).background(Color(0x99000000)).padding(6.dp))
        }
        Button(
            onClick = { showLog = !showLog },
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
        ) { Text(if (showLog) "Hide log" else "Log") }
    }
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun ProjectionSurface(modifier: Modifier, videoW: Int, videoH: Int) {
    val tracker = remember { Cpc200TouchTracker() }
    // Read the latest video size inside the touch listener without recreating the view.
    val size = remember { intArrayOf(videoW, videoH) }
    size[0] = videoW; size[1] = videoH
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) {
                        val r = h.surfaceFrame
                        Cpc200Session.onSurfaceCreated(h.surface, r.width(), r.height())
                    }
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) =
                        Cpc200Session.onSurfaceChanged(w, hgt)
                    override fun surfaceDestroyed(h: SurfaceHolder) = Cpc200Session.onSurfaceDestroyed()
                })
                setOnTouchListener { v, e ->
                    fun pointer(i: Int): Cpc200TouchTracker.Pointer? {
                        val n = Cpc200TouchMapper.normalizeLetterboxed(e.getX(i), e.getY(i), v.width, v.height, size[0], size[1])
                            ?: return null
                        return Cpc200TouchTracker.Pointer(e.getPointerId(i), n.first, n.second)
                    }
                    val all = (0 until e.pointerCount).mapNotNull { pointer(it) }
                    val changed = when (e.actionMasked) {
                        MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL -> null
                        else -> pointer(e.actionIndex)
                    }
                    tracker.onEvent(e.actionMasked, changed, all)?.let { Cpc200Session.sendTouch(it) }
                    true
                }
            }
        },
    )
}

@Composable
private fun StatusCard(status: com.openautolink.app.session.cpc200.Cpc200Status, modifier: Modifier) {
    Column(modifier.background(Color(0xE0202020)).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(status.detail, color = Color.White, fontSize = 26.sp)
        status.permissionHint?.let { Text(it, color = Color(0xFFFFD54F), fontSize = 22.sp, modifier = Modifier.padding(top = 12.dp)) }
        status.devicePath?.let { Text("USB: $it", color = Color.LightGray, fontSize = 18.sp, modifier = Modifier.padding(top = 8.dp)) }
        status.phone?.let { Text("Phone: $it", color = Color.LightGray, fontSize = 18.sp) }
    }
}

@Composable
private fun LogPanel(modifier: Modifier) {
    val version by Cpc200Log.version.collectAsState()
    val lines = remember(version) { Cpc200Log.snapshot().takeLast(300) }
    val state = rememberLazyListState()
    LaunchedEffect(lines.size, version) { if (lines.isNotEmpty()) state.scrollToItem(lines.size - 1) }
    LazyColumn(modifier.padding(8.dp), state = state) {
        items(lines) { line ->
            Text(line, color = Color(0xFFB2FF59), fontSize = 15.sp, fontFamily = FontFamily.Monospace)
        }
    }
}
