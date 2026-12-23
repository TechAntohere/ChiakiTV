package com.metallic.chiaki.cloudpadui.data

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Android's microphone permission. Nothing in the app ever asked for it, so the microphone could not work anywhere: not
 * in a party, and not in Remote Play with the Microphone switch on. Asked when voice is first used.
 */
object MicPermission {
    private const val REQUEST = 4207

    /** The stream on screen: the Microphone switch applies to it at once (it was only read when a stream connected). */
    @Volatile var onSwitch: ((Boolean) -> Unit)? = null

    /** The Microphone switch slides to [on] by itself, as player 1's mute button says (Debug "Controller: mute button").
     *  Main thread. The running stream is not told here: the caller does that. */
    fun followButton(prefs: com.metallic.chiaki.common.Preferences, on: Boolean) {
        prefs.micEnabled = on
        Settings.item("aud", 2).v = if (on) 1 else 0
    }

    fun granted(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Shows Android's question if it can still be asked, and waits for the answer (at most a minute). */
    suspend fun ask(ctx: Context): Boolean {
        if (granted(ctx)) return true
        val activity = activityOf(ctx) ?: return false
        withContext(Dispatchers.Main) {
            if (!activity.isFinishing) ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST)
        }
        // the question is a window of the system's over ours: ours loses focus, and has it back once it was answered.
        // Refused for good, nothing is shown and it never loses it
        var waited = 0L
        while (activity.hasWindowFocus() && waited < 1_200L && !granted(ctx)) { delay(100); waited += 100 }
        waited = 0L
        while (!activity.hasWindowFocus() && waited < 60_000L && !granted(ctx) && !activity.isFinishing) { delay(150); waited += 150 }
        return granted(ctx)
    }

    private fun activityOf(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
