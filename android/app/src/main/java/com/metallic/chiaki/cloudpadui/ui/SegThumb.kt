package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlinx.coroutines.launch

private const val SEG_SLIDE_MS = 220

private class SegThumbState {
    val bounds = mutableStateMapOf<Any, Rect>()
    var selected by mutableStateOf<Any?>(null)
}

private val LocalSegThumb = compositionLocalOf<SegThumbState?> { null }

/**
 * A row of options whose selected one sits on a white pill that slides over when the selection changes. The options use
 * [segThumbItem] and keep their own background transparent while selected. The pill is read while drawing, so the slide
 * recomposes nothing.
 */
@Composable
internal fun SegThumbTrack(modifier: Modifier, horizontalArrangement: Arrangement.Horizontal,
                           /** the sliding piece's corners; null = a pill */
                           corner: Dp? = null, content: @Composable () -> Unit) {
    val cornerPx = corner?.let { with(LocalDensity.current) { it.toPx() } }
    val thumb = remember { SegThumbState() }
    val target = thumb.selected?.let { thumb.bounds[it] }
    val left = remember { Animatable(0f) }
    val width = remember { Animatable(0f) }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        if (!placed) {
            // first layout: already there, nothing to slide from
            left.snapTo(target.left)
            width.snapTo(target.width)
            placed = true
            return@LaunchedEffect
        }
        val spec = tween<Float>(SEG_SLIDE_MS, easing = FastOutSlowInEasing)
        launch { left.animateTo(target.left, spec) }
        launch { width.animateTo(target.width, spec) }
    }
    Row(
        // after the caller's padding: the options' positions in this row start from here too
        modifier.drawBehind {
            val t = target
            if (placed && t != null) drawRoundRect(
                Palette.Text,
                topLeft = Offset(left.value, t.top),
                size = Size(width.value, t.height),
                cornerRadius = CornerRadius(cornerPx ?: (t.height / 2))
            )
        },
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CompositionLocalProvider(LocalSegThumb provides thumb) { content() }
    }
}

/** One option of a [SegThumbTrack]: tells the track where it is, and whether the pill belongs under it. [inset] = the room
 *  around the option inside this box (for its selector), which the pill leaves out. */
@Composable
internal fun Modifier.segThumbItem(key: Any, selected: Boolean, inset: Dp = 0.dp): Modifier {
    val thumb = LocalSegThumb.current ?: return this
    SideEffect { if (selected) thumb.selected = key }
    val px = with(LocalDensity.current) { inset.toPx() }
    return onPlaced {
        val size = it.size.toSize()
        thumb.bounds[key] = Rect(it.positionInParent() + Offset(px, px), Size(size.width - 2 * px, size.height - 2 * px))
    }
}
