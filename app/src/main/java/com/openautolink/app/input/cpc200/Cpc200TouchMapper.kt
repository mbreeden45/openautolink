// SPDX-License-Identifier: GPL-3.0-or-later
//
// Touch -> CPC200 MULTI_TOUCH points. Pure Kotlin (MotionEvent action codes as constants).
//
// Multi-touch bookkeeping ported from carlink_native ui/MainScreen.kt handleTouchEvent
// (MIT License), including its contiguous point ids (index in the active set), which is what
// the dongle has been driven with in this car.
package com.openautolink.app.input.cpc200

import com.openautolink.app.transport.cpc200.Cpc200MultiTouchAction
import com.openautolink.app.transport.cpc200.Cpc200Serializer

object Cpc200TouchMapper {
    /**
     * Map a view pixel to normalized video coordinates when the video is letterboxed (fit, never
     * stretched) inside a view of [viewW]x[viewH]. Returns null for touches on the black bars.
     */
    fun normalizeLetterboxed(
        x: Float, y: Float, viewW: Int, viewH: Int, videoW: Int, videoH: Int,
    ): Pair<Float, Float>? {
        if (viewW <= 0 || viewH <= 0) return null
        if (videoW <= 0 || videoH <= 0) return Pair((x / viewW).coerceIn(0f, 1f), (y / viewH).coerceIn(0f, 1f))
        val scale = minOf(viewW.toFloat() / videoW, viewH.toFloat() / videoH)
        val contentW = videoW * scale
        val contentH = videoH * scale
        val left = (viewW - contentW) / 2f
        val top = (viewH - contentH) / 2f
        val nx = (x - left) / contentW
        val ny = (y - top) / contentH
        if (nx < -0.001f || nx > 1.001f || ny < -0.001f || ny > 1.001f) return null
        return Pair(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
    }
}

/** Tracks active pointers and produces the full point list the dongle expects per event. */
class Cpc200TouchTracker {
    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6
        /** Ignore moves smaller than this (normalized * 1000), like carlink_native. */
        const val MOVE_THRESHOLD = 3f
    }

    /** One pointer of the event, coordinates already normalized 0..1. */
    data class Pointer(val id: Int, val x: Float, val y: Float)

    private data class Active(val x: Float, val y: Float, val action: Cpc200MultiTouchAction)

    private val active = LinkedHashMap<Int, Active>()

    fun clear() = active.clear()

    /**
     * @param actionIndexPointer the pointer that changed (for DOWN/UP), or null for MOVE.
     * @return points to send, or null if this event sends nothing.
     */
    fun onEvent(actionMasked: Int, actionIndexPointer: Pointer?, all: List<Pointer>): List<Cpc200Serializer.TouchPoint>? {
        when (actionMasked) {
            ACTION_DOWN, ACTION_POINTER_DOWN -> {
                val p = actionIndexPointer ?: return null
                active[p.id] = Active(p.x, p.y, Cpc200MultiTouchAction.DOWN)
            }
            ACTION_MOVE -> {
                var changed = false
                for (p in all) {
                    val existing = active[p.id] ?: continue
                    val dx = kotlin.math.abs(existing.x - p.x) * 1000
                    val dy = kotlin.math.abs(existing.y - p.y) * 1000
                    if (dx > MOVE_THRESHOLD || dy > MOVE_THRESHOLD) {
                        active[p.id] = Active(p.x, p.y, Cpc200MultiTouchAction.MOVE)
                        changed = true
                    }
                }
                if (!changed) return null
            }
            ACTION_UP, ACTION_POINTER_UP -> {
                val p = actionIndexPointer ?: return null
                active[p.id] = Active(p.x, p.y, Cpc200MultiTouchAction.UP)
            }
            ACTION_CANCEL -> {
                if (active.isEmpty()) return null
                for ((id, a) in active.entries.toList()) active[id] = a.copy(action = Cpc200MultiTouchAction.UP)
            }
            else -> return null
        }
        val out = active.values.mapIndexed { index, a -> Cpc200Serializer.TouchPoint(a.x, a.y, a.action, index) }
        active.entries.removeIf { it.value.action == Cpc200MultiTouchAction.UP }
        return out
    }
}
