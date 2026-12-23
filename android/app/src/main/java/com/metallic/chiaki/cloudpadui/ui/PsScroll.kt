package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.relocation.BringIntoViewResponder
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.tv.foundation.lazy.list.TvLazyListState
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * PS5 list scrolling, from the firmware's UI3.ListPanelBase (Sce.PlayStation.PUI): a list scrolls only when the focused
 * item would come closer than 150 px (1080p) to its edge, and then just enough to keep that margin (no pivot); the
 * scroll takes 250 ms (the static initialiser's default, the selector warp's duration too) on the list curve: a straight
 * line to 60% of the way at 23.2% of the time, then a cubic ease-out (FUN_0029bec0); it never aims past the ends.
 */

/** The PS5 list scroll curve (firmware FUN_0029bec0, defaultScrollLinerRatio 0.232 / defaultScrollLinerValue 0.6). */
internal object PsListEasing : Easing {
    override fun transform(fraction: Float): Float = when {
        fraction <= 0f -> 0f
        fraction >= 1f -> 1f
        fraction < 0.232f -> fraction * 2.586207f
        else -> { val u = (fraction - 0.232f) / 0.768f - 1f; (u * u * u + 1f) * 0.4f + 0.6f }
    }
}

internal const val PS_LIST_SCROLL_MS = 250

/** tv-foundation's default PivotOffsets parentFraction (childFraction 0), which the rows use */
private const val TV_PIVOT = 0.3f

/** defaultFocusScrollMargin, in PS5 1080p px */
private const val PS_FOCUS_SCROLL_MARGIN = 150f

/** The focus margin in this screen's px (the PS5 UI is 1920 wide). */
@Composable
internal fun psFocusScrollMarginPx(): Float = PS_FOCUS_SCROLL_MARGIN * LocalContext.current.resources.displayMetrics.widthPixels / 1920f

/**
 * How far to scroll so an item spanning [start, end] (viewport coordinates along the scroll axis) is at least [margin]
 * from both edges of a viewport [size] long: 0 when it already is. An item too big for the margin is centred.
 */
internal fun psScrollDelta(start: Float, end: Float, size: Float, margin: Float): Float {
    val m = min(margin, max(0f, (size - (end - start)) / 2f))
    return when {
        start < m -> start - m
        end > size - m -> end - (size - m)
        else -> 0f
    }
}

/** A TV lazy row/column whose items scroll it the PS5 way (set with [psList] on it, [psListItem] on each item). */
internal class PsListContext(val state: TvLazyListState, val horizontal: Boolean) {
    var coords: LayoutCoordinates? = null
    /** when the running scroll ends (nanoTime); a press before then is a held key interrupting it */
    var scrollEnd = 0L
    /** when the last scroll started (nanoTime): the pace of a held key */
    var scrollStart = 0L
    /** where the focused item sits (its own holder, see [psListItem]) */
    var focused: Array<LayoutCoordinates?>? = null

    /**
     * A D-pad press that would move the focus past what the list has scrolled into view. The TV list doesn't
     * scroll to an item it hasn't placed yet, so a held key ran the selection off the screen and the list stayed behind
     * for good. A held key waits for its next repeat instead (true: press used up); a fresh press moves the list
     * as far as the next item first. Goes by what's on screen, not by the scroll's time: after a few missed frames the
     * scroll is still behind when it should have ended.
     */
    fun tooFast(e: android.view.KeyEvent): Boolean {
        if (e.action != android.view.KeyEvent.ACTION_DOWN) return false
        val forward = when (e.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (horizontal) return false else true
            android.view.KeyEvent.KEYCODE_DPAD_UP -> if (horizontal) return false else false
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (!horizontal) return false else true
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (!horizontal) return false else false
            else -> return false
        }
        val ic = focused?.get(0) ?: return false
        val lc = coords ?: return false
        if (!ic.isAttached || !lc.isAttached) return false
        val b = lc.localBoundingBoxOf(ic, clipBounds = false)
        val gap = state.layoutInfo.mainAxisItemSpacing + 1f
        val size = (if (horizontal) lc.size.width else lc.size.height).toFloat()
        val start = if (horizontal) b.left else b.top
        val end = if (horizontal) b.right else b.bottom
        // how far the list still has to go before the next item shows
        val missing = if (forward) max(0f, end + gap - size) else min(0f, start - gap)
        val d = clampLazy(state, missing)
        if (abs(d) < 0.5f) return false   // it shows already, or the list is at its end
        if (e.repeatCount > 0 && state.isScrollInProgress) return true
        state.dispatchRawDelta(d)
        return false
    }
}

internal val LocalPsList = staticCompositionLocalOf<PsListContext?> { null }

/** On the TV lazy list itself: lets its items measure where they sit in it. */
internal fun Modifier.psList(ctx: PsListContext): Modifier = onGloballyPositioned { ctx.coords = it }
    .onPreviewKeyEvent { ctx.tooFast(it.nativeKeyEvent) }

/** A TV lazy list that scrolls the PS5 way: [content] gets the modifier for the list; its items use [psListItem]. */
@Composable
internal fun PsListScope(state: TvLazyListState, horizontal: Boolean = true, content: @Composable (Modifier) -> Unit) {
    val ctx = remember(state) { PsListContext(state, horizontal) }
    androidx.compose.runtime.CompositionLocalProvider(LocalPsList provides ctx) { content(Modifier.psList(ctx)) }
}

/** [delta] limited to what the list can still scroll (only known near its ends: the first or last item in view). */
private fun clampLazy(state: TvLazyListState, delta: Float): Float {
    val info = state.layoutInfo
    val items = info.visibleItemsInfo
    if (items.isEmpty()) return delta
    return if (delta > 0f) {
        val last = items.last()
        if (last.index == info.totalItemsCount - 1)
            min(delta, max(0f, (last.offset + last.size + info.afterContentPadding - info.viewportEndOffset).toFloat()))
        else delta
    } else {
        val first = items.first()
        if (first.index == 0)
            max(delta, min(0f, (first.offset - info.beforeContentPadding - info.viewportStartOffset).toFloat()))
        else delta
    }
}

/**
 * On a TV lazy list's item (inside a [LocalPsList]): the item scrolls its list the PS5 way when it takes focus, and
 * keeps the list's own pivot scrolling out of it. Outside a PS list it does nothing.
 */
@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.psListItem(): Modifier = composed {
    val ctx = LocalPsList.current ?: return@composed Modifier
    val margin = psFocusScrollMarginPx()
    val item = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val responder = remember(ctx, margin) {
        object : BringIntoViewResponder {
            // The TV list's own rule (TvBringIntoViewSpec) always moves the item's leading edge to its pivot, 30% in, even
            // when the item is fully in view. Hand it a zero-length rect sitting exactly on that pivot, so its distance is
            // 0 and it leaves the scrolling to us; the cross axis keeps the item's real extent for the parents above.
            override fun calculateRectForParent(localRect: Rect): Rect {
                val ic = item[0]; val lc = ctx.coords
                if (ic == null || lc == null || !ic.isAttached || !lc.isAttached) return localRect
                val b = lc.localBoundingBoxOf(ic, clipBounds = false)
                return if (ctx.horizontal) {
                    val x = TV_PIVOT * lc.size.width - b.left
                    Rect(x, localRect.top, x, localRect.bottom)
                } else {
                    val y = TV_PIVOT * lc.size.height - b.top
                    Rect(localRect.left, y, localRect.right, y)
                }
            }
            override suspend fun bringChildIntoView(localRect: () -> Rect?) {
                // an item the press itself brought into the list takes the focus before its position is reported: giving up
                // here left the list where it was, with the selection off the screen. It's there a frame later
                var frames = 0
                while (item[0]?.isAttached != true && frames++ < 5) androidx.compose.runtime.withFrameNanos { }
                val ic = item[0]; val lc = ctx.coords
                if (ic == null || lc == null || !ic.isAttached || !lc.isAttached) return
                val b = lc.localBoundingBoxOf(ic, clipBounds = false)
                val delta = if (ctx.horizontal) psScrollDelta(b.left, b.right, lc.size.width.toFloat(), margin)
                    else psScrollDelta(b.top, b.bottom, lc.size.height.toFloat(), margin)
                val d = clampLazy(ctx.state, delta)
                if (abs(d) < 0.5f) return
                val now = System.nanoTime()
                // a held key: every press cancelled the running scroll and started the next from a standstill (the list
                // stuttered along). Interrupting one carries on at a steady pace instead: linear, a bit longer than the
                // time between presses, so the list moves at the presses' own speed, about one item behind them
                val held = now < ctx.scrollEnd
                val ms = if (held) ((now - ctx.scrollStart) / 1_000_000L * 12 / 10).toInt().coerceIn(60, 160) else PS_LIST_SCROLL_MS
                ctx.scrollStart = now
                ctx.scrollEnd = now + ms * 1_000_000L
                ctx.state.animateScrollBy(d, if (held) tween(ms, easing = androidx.compose.animation.core.LinearEasing)
                    else tween(ms, easing = PsListEasing))
            }
        }
    }
    Modifier.onFocusChanged { if (it.hasFocus) ctx.focused = item }.onGloballyPositioned { item[0] = it }.bringIntoViewResponder(responder)
}
