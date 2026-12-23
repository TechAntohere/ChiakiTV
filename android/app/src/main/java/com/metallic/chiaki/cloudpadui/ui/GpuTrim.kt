package com.metallic.chiaki.cloudpadui.ui

import android.content.Context

/**
 * The Mi TV (2 GB, its swap nearly full) stalled the whole display for seconds at a time while a stream ran and after it
 * closed: the system was paging. This app was the biggest user, and 77 MB of that was the renderer's leftover offscreen
 * buffers (each fade or crossfade's full-screen layer, kept up to its ~100 MB cap). This hands those back once a
 * transition is over: Android's own "UI hidden" trim, which frees only unused scratch buffers (layers in use and loaded
 * pictures stay), as it does when the app goes to the background. Nothing on screen changes. TV only.
 */
internal object GpuTrim {
    private const val TRIM_MEMORY_UI_HIDDEN = 20
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** Trims [delayMs] from now (after the transition's last frames). */
    fun later(context: Context, why: String, delayMs: Long = 1200L) {
        if (!com.metallic.chiaki.cloudpadui.data.Device.isTv(context)) return
        main.postDelayed({ now(why) }, delayMs)
    }

    private fun now(why: String) {
        runCatching {
            val c = Class.forName("android.view.WindowManagerGlobal")
            val wmg = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(c, null, "getInstance")
            org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(c, wmg, "trimMemory", TRIM_MEMORY_UI_HIDDEN)
            android.util.Log.i("MemoryRelief", "renderer scratch buffers trimmed ($why)")
        }.onFailure { android.util.Log.w("MemoryRelief", "renderer trim failed ($why): $it") }
    }
}
