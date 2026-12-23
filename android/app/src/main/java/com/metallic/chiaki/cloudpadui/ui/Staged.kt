package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.collectLatest

/** How many frames ago the tab around this was switched to; null: not being switched to, everything at once. */
private val LocalStage = compositionLocalOf<State<Int>?> { null }
private const val LAST_STAGE = 12

/**
 * A tab being switched to: its [Staged] parts are built over the next few frames, while it's still fading in from
 * nothing. All of them in one frame froze the TV for ~80 ms at the start of every switch. Once it's left and faded out
 * ([gone]) they go the same way: all at once was another ~20 ms frame, at the end.
 */
@Composable
internal fun StagedTab(staged: Boolean, gone: () -> Boolean, content: @Composable () -> Unit) {
    val stage = remember { mutableIntStateOf(if (staged) 0 else LAST_STAGE) }
    val goneNow = rememberUpdatedState(gone)
    LaunchedEffect(Unit) {
        snapshotFlow { goneNow.value() }.collectLatest { out ->
            if (out) while (stage.intValue > 0) { withFrameNanos { }; stage.intValue-- }
            else while (stage.intValue < LAST_STAGE) { withFrameNanos { }; stage.intValue++ }
        }
    }
    CompositionLocalProvider(LocalStage provides stage, content = content)
}

/** [content] from the tab's [order]th frame on (0: at once); until then its place is kept, [width] x [height]. */
@Composable
internal fun Staged(order: Int, width: Dp, height: Dp, content: @Composable () -> Unit) {
    val stage = LocalStage.current
    val on by remember(stage) { derivedStateOf { stage == null || stage.value >= minOf(order, LAST_STAGE) } }
    if (on) content() else Spacer(Modifier.size(width, height))
}
