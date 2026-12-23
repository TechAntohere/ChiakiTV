package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metallic.chiaki.cloudpadui.data.SItem

/**
 * tv-material Surfaces are D-pad driven and ignore raw touch taps. This adds a touch/click tap
 * that fires the same action, so the app is usable on a touchscreen (tablet/phone) as well as a
 * TV remote. D-pad still uses the Surface's own onClick; this only adds the pointer path.
 */
fun Modifier.tap(onClick: () -> Unit): Modifier =
    pointerInput(onClick) { detectTapGestures(onTap = { onClick() }) }

/** SliderTrack's knob stops this far from each end */
private val SLIDER_END = 5.dp
/** While a finger slides, the new value is acted on this often at most (saved, sent to the controller), and at the end */
private const val SLIDE_APPLY_MS = 60L

/**
 * A finger sliding sideways anywhere on a slider's row moves its knob along with it ([trackWidth]: the drawn track, whose
 * ends stand for [range]). Up and down still scrolls the menu.
 */
fun Modifier.slide(item: SItem, trackWidth: Dp, range: () -> IntRange, onSliding: (Boolean) -> Unit): Modifier =
    pointerInput(item) {
        val travel = (trackWidth - SLIDER_END * 2).toPx()
        var start = 0
        var moved = 0f
        var applied = 0
        var appliedAt = 0L
        fun apply() {
            if (item.v == applied) return
            applied = item.v
            appliedAt = android.os.SystemClock.uptimeMillis()
            item.onChanged?.invoke(item.v)
        }
        detectHorizontalDragGestures(
            onDragStart = { start = item.v; applied = item.v; moved = 0f; onSliding(true) },
            onDragEnd = { apply(); onSliding(false) },
            onDragCancel = { apply(); onSliding(false) }
        ) { change, dx ->
            change.consume()
            moved += dx
            val r = range()
            item.v = item.snapped(start + moved / travel * (r.last - r.first))
            if (android.os.SystemClock.uptimeMillis() - appliedAt >= SLIDE_APPLY_MS) apply()
        }
    }

/** A tap on the track itself: the knob goes there. */
fun Modifier.tapTrack(item: SItem, range: () -> IntRange): Modifier =
    pointerInput(item) {
        detectTapGestures(onTap = { at ->
            val end = SLIDER_END.toPx()
            val r = range()
            val to = item.snapped(r.first + (at.x - end) / (size.width - 2 * end) * (r.last - r.first))
            if (to != item.v) { item.v = to; item.onChanged?.invoke(to) }
        })
    }
