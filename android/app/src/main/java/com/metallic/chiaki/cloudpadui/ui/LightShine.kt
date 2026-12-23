package com.metallic.chiaki.cloudpadui.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.exp

/* PS5 welcome-screen light: soft volumetric shafts pouring from a source just off the top-left corner,
   slowly drifting and breathing, plus a wide haze and a hot core. Output is premultiplied light, drawn
   additively. */
private const val SHINE_AGSL = """
uniform float2 iRes;
uniform float iTime;
uniform float2 src;
uniform float3 tint;
uniform float amount;

half4 main(float2 p) {
    float2 d = p - src;
    float r = length(d) / iRes.y;
    float a = atan(d.y, d.x);
    // one continuous cone of light (down-right through down-left), soft edges
    float fan = smoothstep(0.20, 0.75, a) * (1.0 - smoothstep(1.85, 2.45, a));
    // overlapping, slowly drifting shafts at three widths (broad / medium / thin)
    float s = 0.0;
    s += pow(0.5 + 0.5 * sin(a * 6.0 + iTime * 0.10), 2.0) * 0.50;
    s += pow(0.5 + 0.5 * sin(a * 11.0 - iTime * 0.07 + 1.7), 3.0) * 0.35;
    s += pow(0.5 + 0.5 * sin(a * 17.0 + iTime * 0.05 + 0.6), 4.0) * 0.15;
    s = clamp(s * 1.3, 0.0, 1.0);
    // rays are SUBTLE: only a gentle variation inside the light (merged at the base, faint in the middle,
    // diffusing back into haze further out)
    float sep = smoothstep(0.03, 0.30, r) * (1.0 - smoothstep(0.45, 0.95, r));
    float rays = mix(1.0, 0.40 + 0.60 * s, sep);
    float cone = fan * rays * exp(-r * 2.3) * 0.90;
    // soft wide haze
    float haze = exp(-r * 1.4) * 0.12;
    // fade the whole light out toward the bottom of the screen (into the cards)
    float down = 1.0 - smoothstep(0.25, 0.80, p.y / iRes.y);
    // the top-left reads as one large, smooth, combined pool of light: a wide gaussian (no point core)
    float2 e = d / iRes.y;
    e.x *= 0.6;
    float base = exp(-dot(e, e) * 6.0) * 0.85;
    float breathe = 0.90 + 0.10 * sin(iTime * 0.35);
    float v = clamp(((cone + haze) * down + base) * amount * breathe, 0.0, 1.0);
    return half4(half3(tint * v), half(v));
}
"""

/**
 * [tint] light colour, [amount] 0..1 overall intensity (0 = not drawn), [srcX] light source x as a fraction
 * of width, [lift] -1..1 controller tilt nudging the source up/down. Source/lift/amount are eased.
 */
/** The shine's AGSL program, built once per process. [warm] builds it on a background thread at app start —
 *  constructing it on the first frame of Home was part of the app-open hitch. */
object ShineProgram {
    @Volatile private var shader: RuntimeShader? = null
    fun get(): RuntimeShader = shader ?: synchronized(this) { shader ?: RuntimeShader(SHINE_AGSL).also { shader = it } }
    fun warm() { if (android.os.Build.VERSION.SDK_INT >= 33) Thread { runCatching { get() } }.apply { name = "shine-warm" }.start() }
}

@Composable
fun LightShine(tint: Color, amount: Float, srcX: Float, lift: () -> Float = { 0f }, modifier: Modifier = Modifier) {
    val target = rememberUpdatedState(srcX to amount)
    // lift is read in the frame loop (not in composition) so controller tilt never recomposes
    val liftNow = rememberUpdatedState(lift)
    // [0]=srcX, [1]=lift, [2]=time (s), [3]=amount — all eased
    val st = remember { floatArrayOf(srcX, 0f, 0f, amount) }
    val tick = remember { mutableLongStateOf(0L) }
    val tv = com.metallic.chiaki.cloudpadui.data.Device.isTv(androidx.compose.ui.platform.LocalContext.current)
    LaunchedEffect(Unit) {
        var last = 0L
        var drawn = true                                 // something (or the empty frame) still to draw
        while (true) withFrameNanos { now ->
            traceTick("cp:shine")
            val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.05f)
            last = now
            val (sx, am) = target.value
            val lt = liftNow.value()
            val k = 1f - exp(-dt * 1.5f)
            st[0] += (sx - st[0]) * k
            st[1] += (lt - st[1]) * (1f - exp(-dt * 2.5f))
            st[3] = am                                  // already tweened by the caller — don't ease twice
            st[2] += dt
            // hidden (New Gen Wave / Classic Wave): no redraw each frame for a light that draws nothing; the frame it
            // goes out of sight is still drawn (empty), and it picks up again as it fades in
            val on = am >= 0.01f
            if (on || drawn) tick.longValue = now
            drawn = on
        }
    }
    if (Build.VERSION.SDK_INT >= 33 && tv) ShineShaderCached(tint, st, tick, modifier)
    else if (Build.VERSION.SDK_INT >= 33) ShineShader(tint, st, tick, modifier)
    else ShineFallback(tint, st, tick, modifier)
}

@RequiresApi(33)
@Composable
private fun ShineShader(tint: Color, st: FloatArray, tick: androidx.compose.runtime.MutableLongState, modifier: Modifier) {
    val shader = remember { ShineProgram.get() }
    val brush = remember { ShaderBrush(shader) }
    Spacer(modifier.fillMaxSize().drawBehind {
        tick.longValue                                   // draw-only invalidation
        val am = st[3]
        if (am < 0.01f) return@drawBehind
        shader.setFloatUniform("iRes", size.width, size.height)
        shader.setFloatUniform("iTime", st[2])
        // source right at the top edge (reference: light enters at the top, ~17% across)
        shader.setFloatUniform("src", st[0] * size.width, (-0.05f + st[1] * 0.05f) * size.height)
        shader.setFloatUniform("tint", tint.red, tint.green, tint.blue)
        shader.setFloatUniform("amount", am)
        drawRect(brush, blendMode = BlendMode.Plus)
    })
}

/**
 * TV version of [ShineShader]: the same program and uniforms, evaluated into a half-resolution RenderNode
 * layer and composited additively at full size. The light is a smooth, low-frequency field, so the result is
 * visually the same while the GPU shades a quarter of the pixels; the layer is a cached texture, so frames
 * where the light did not move (anything else redrawing) cost one textured quad instead of a full shader pass.
 */
@RequiresApi(33)
@Composable
private fun ShineShaderCached(tint: Color, st: FloatArray, tick: androidx.compose.runtime.MutableLongState, modifier: Modifier) {
    val shader = remember { ShineProgram.get() }
    val fill = remember { android.graphics.Paint().apply { this.shader = shader } }
    val node = remember {
        android.graphics.RenderNode("cloudpad-shine").apply {
            setUseCompositingLayer(true, android.graphics.Paint().apply { blendMode = android.graphics.BlendMode.PLUS })
        }
    }
    Spacer(modifier.fillMaxSize().drawBehind {
        tick.longValue                                   // draw-only invalidation
        val am = st[3]
        if (am < 0.01f) return@drawBehind
        val k = SHINE_LAYER_SCALE
        val w = (size.width * k).toInt().coerceAtLeast(1)
        val h = (size.height * k).toInt().coerceAtLeast(1)
        shader.setFloatUniform("iRes", w.toFloat(), h.toFloat())
        shader.setFloatUniform("iTime", st[2])
        shader.setFloatUniform("src", st[0] * w, (-0.05f + st[1] * 0.05f) * h)
        shader.setFloatUniform("tint", tint.red, tint.green, tint.blue)
        shader.setFloatUniform("amount", am)
        node.setPosition(0, 0, w, h)
        val rc = node.beginRecording(w, h)
        rc.drawRect(0f, 0f, w.toFloat(), h.toFloat(), fill)
        node.endRecording()
        drawIntoCanvas { cv ->
            val nc = cv.nativeCanvas
            nc.save()
            nc.scale(size.width / w, size.height / h)
            nc.drawRenderNode(node)
            nc.restore()
        }
    })
}

private const val SHINE_LAYER_SCALE = 0.5f

/** pre-Android 13: no AGSL — a soft radial bloom from the same source */
@Composable
private fun ShineFallback(tint: Color, st: FloatArray, tick: androidx.compose.runtime.MutableLongState, modifier: Modifier) {
    Spacer(modifier.fillMaxSize().drawBehind {
        tick.longValue
        val am = st[3]
        if (am < 0.01f) return@drawBehind
        val c = Offset(st[0] * size.width, (-0.05f + st[1] * 0.05f) * size.height)
        drawRect(
            Brush.radialGradient(listOf(tint.copy(alpha = 0.45f * am), Color.Transparent), center = c, radius = size.height * 1.1f),
            blendMode = BlendMode.Plus
        )
    })
}
