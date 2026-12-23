package com.metallic.chiaki.stream

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import java.util.Locale

/**
 * Stream stats, drawn as plain text on a flat square fill: one View, one Paint, no child views, no rounded corners, no
 * sparkline. A refresh only redraws when the text actually changed, and only re-measures when the width did, so it
 * costs next to nothing over the video.
 */
class PerformanceOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** MINIMAL is one line (FPS, bitrate, resolution, ping, loss, drops); FULL adds the header and a latency line. */
    enum class OverlayMode { FULL, MINIMAL }

    private class Seg(val text: String, val color: Int)

    private val textColor = Color.WHITE
    private val labelColor = Color.rgb(0x8A, 0x8F, 0x99)
    private val good = Color.rgb(0x0D, 0xD4, 0x74)
    private val warn = Color.rgb(0xFC, 0xC7, 0x1D)
    private val bad = Color.rgb(0xFF, 0x14, 0x3F)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        fontFeatureSettings = "tnum"
    }
    private val bgPaint = Paint()
    private val padX = dpToPx(8)
    private val padY = dpToPx(5)
    private val lineGap = dpToPx(3)
    private val lineHeight = (paint.fontMetrics.descent - paint.fontMetrics.ascent).toInt()

    private var mode = OverlayMode.MINIMAL
    private var lines: List<List<Seg>> = listOf(listOf(Seg("—", textColor)))
    private var lastKey = ""
    private var contentWidth = 0

    init {
        setOpacityPercent(50)
        visibility = GONE
    }

    /** 0 (fully transparent) – 100 (fully opaque), the fill only; the text stays fully legible. */
    fun setOpacityPercent(percent: Int) {
        bgPaint.color = ((percent.coerceIn(0, 100) * 255 / 100) shl 24)   // black
        invalidate()
    }

    fun setMode(mode: OverlayMode) {
        this.mode = mode
        lastKey = ""
        requestLayout()
        invalidate()
    }

    private fun msColor(ms: Double) = when { ms < 30.0 -> good; ms < 50.0 -> warn; else -> bad }

    /** [frameGen]: the frames actually on screen while frame generation runs, null = off */
    fun updateOverlay(data: OverlayData, frameGen: FrameGenStats? = null) {
        val m = data.metrics
        val res = when {
            m.height >= 2160 -> "4K"
            m.height >= 1440 -> "1440p"
            m.height >= 1080 -> "1080p"
            m.height >= 720 -> "720p"
            m.height >= 540 -> "540p"
            else -> "${m.width}x${m.height}"
        }
        val loss = m.packetLoss * 100.0
        val main = listOfNotNull(
            Seg(String.format(Locale.US, "%.0f", m.fps), when { m.fps >= 55f -> good; m.fps >= 30f -> warn; else -> bad }),
            Seg(" fps  ", labelColor),
            frameGen?.let { Seg("${it.shownFps}", good) },
            frameGen?.let { Seg(" with frame gen  ", labelColor) },
            Seg(String.format(Locale.US, "%.1f", m.bitrate), textColor),
            Seg(" Mbps  ", labelColor),
            Seg(res, textColor),
            Seg("  ", labelColor),
            Seg(String.format(Locale.US, "%.0f", data.smoothedPing),
                when { data.smoothedPing < 30.0 -> good; data.smoothedPing < 80.0 -> warn; else -> bad }),
            Seg(" ms  ", labelColor),
            Seg(String.format(Locale.US, "%.1f%%", loss), when { loss <= 0.01 -> good; loss <= 1.0 -> warn; else -> bad }),
            Seg(" loss  ", labelColor),
            Seg(m.drops.toString(), textColor),
            Seg(" drops", labelColor),
        )
        val next = if (mode == OverlayMode.MINIMAL) listOf(main) else {
            val oneWay = data.smoothedPing / 2.0
            val total = oneWay + m.decodeTime
            listOfNotNull(
                listOf(Seg(data.header, textColor)),
                main,
                listOf(
                    Seg("total ", labelColor), Seg(String.format(Locale.US, "%.1f", total), msColor(total)),
                    Seg("  net ", labelColor), Seg(String.format(Locale.US, "%.1f", oneWay), msColor(oneWay)),
                    Seg("  decode ", labelColor), Seg(String.format(Locale.US, "%.1f", m.decodeTime), msColor(m.decodeTime)),
                    Seg("  jitter ", labelColor), Seg(String.format(Locale.US, "%.1f", data.jitter),
                        when { data.jitter < 15.0 -> good; data.jitter < 30.0 -> warn; else -> bad }),
                    Seg("  ", labelColor),
                    Seg(String.format(Locale.US, "%.0f", m.decodedFps), textColor), Seg(" decoded  ", labelColor),
                    Seg(if (data.adaptiveFramePacingEnabled) "adaptive" else "vsync", textColor),
                ),
                frameGen?.let {
                    listOf(
                        Seg("frame gen  game ", labelColor), Seg("${it.gameFps}", textColor),
                        Seg("  shown ", labelColor), Seg("${it.shownFps}", textColor),
                        Seg("  added delay ", labelColor), Seg(String.format(Locale.US, "%.1f", it.checkMs), textColor),
                    )
                }
            )
        }
        val key = next.joinToString("\n") { l -> l.joinToString("") { it.text + it.color } }
        if (key == lastKey) return
        lastKey = key
        lines = next
        val w = lines.maxOf { l -> l.sumOf { paint.measureText(it.text).toDouble() } }.toInt() + 1
        if (w != contentWidth) {
            contentWidth = w
            requestLayout()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = lines.size * lineHeight + (lines.size - 1) * lineGap + 2 * padY
        setMeasuredDimension(contentWidth + 2 * padX, h)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        var y = padY - paint.fontMetrics.ascent
        for (line in lines) {
            var x = padX.toFloat()
            for (s in line) {
                paint.color = s.color
                canvas.drawText(s.text, x, y, paint)
                x += paint.measureText(s.text)
            }
            y += lineHeight + lineGap
        }
    }

    private fun dpToPx(dp: Int) = (dp * resources.displayMetrics.density).toInt()
}
