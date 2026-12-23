package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Compose's Crossfade, with each side's fade applied to its draw calls (CompositingStrategy.ModulateAlpha) instead of
 * an offscreen layer per side. For content that is one picture (nothing in it overlapping) it looks exactly the same;
 * the TV's GPU skips a full-screen layer and its copy back per side, every frame of the fade.
 */
@Composable
internal fun <T> ModulateCrossfade(
    targetState: T,
    animationSpec: FiniteAnimationSpec<Float>,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit
) {
    val transition = updateTransition(targetState, label = label)
    val shown = remember { mutableStateListOf<T>().apply { add(transition.currentState) } }
    if (transition.currentState == transition.targetState) {
        if (shown.size != 1 || shown[0] != transition.currentState) {
            shown.removeAll { it != transition.currentState }
            if (shown.isEmpty()) shown.add(transition.currentState)
        }
    }
    if (!shown.contains(transition.targetState)) shown.add(transition.targetState)
    Box(modifier) {
        shown.forEach { s ->
            key(s) {
                val a by transition.animateFloat(transitionSpec = { animationSpec }, label = "$label-alpha") { if (it == s) 1f else 0f }
                Box(Modifier.graphicsLayer { alpha = a; compositingStrategy = CompositingStrategy.ModulateAlpha }) { content(s) }
            }
        }
    }
}
