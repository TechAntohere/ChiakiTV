package com.metallic.chiaki.cloudpadui.data

import android.app.Activity
import android.view.KeyEvent
import androidx.activity.ComponentDialog

/**
 * ✕ (BUTTON_A) presses what has focus, on every device.
 *
 * The UI's buttons answer OK (DPAD_CENTER), not ✕. Most Androids turn an unhandled ✕ into OK themselves: Generic.kcm
 * has `key BUTTON_A { base: fallback DPAD_CENTER }` (the Tab S9's does). The Mi TV's Generic.kcm has no BUTTON_A entry
 * at all, so there ✕ did nothing anywhere a screen didn't handle it itself: Stream, the widgets, pop-up buttons.
 *
 * Here: a ✕ nothing took is sent on as OK, its release too, the same pairing the system fallback does. ✕ is then always
 * claimed, so where the system has the fallback it never fires on top of ours. ○ (BUTTON_B) the same way as Back: the
 * Mi TV has no `fallback BACK` for it either.
 */
object ConfirmKey {
    /** The system's fallbacks for the pad's face buttons (Generic.kcm on most devices). */
    private val FALLBACK = mapOf(KeyEvent.KEYCODE_BUTTON_A to KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BUTTON_B to KeyEvent.KEYCODE_BACK)

    /** (pad, button) presses that went on as their fallback: their release (and repeats) follow them. */
    private val translated = HashSet<Long>()

    fun dispatch(event: KeyEvent, send: (KeyEvent) -> Boolean): Boolean {
        val to = FALLBACK[event.keyCode] ?: return send(event)
        val id = (event.deviceId.toLong() shl 32) or event.keyCode.toLong()
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) translated.remove(id)
                when {
                    id in translated -> { send(`as`(event, to)); true }
                    send(event) -> true
                    else -> { translated.add(id); send(`as`(event, to)); true }
                }
            }
            KeyEvent.ACTION_UP ->
                if (translated.remove(id)) { send(`as`(event, to)); true } else send(event)
            else -> send(event)
        }
    }

    private fun `as`(e: KeyEvent, code: Int) = KeyEvent(
        e.downTime, e.eventTime, e.action, code, e.repeatCount, e.metaState,
        e.deviceId, e.scanCode, e.flags, e.source
    )
}

/** A full-screen pop-up window whose buttons ✕ presses on every device (see [ConfirmKey]). */
open class ConfirmKeyDialog(activity: Activity, theme: Int = android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) :
    ComponentDialog(activity, theme) {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // (a phone: ✕ alone doesn't end Android's touch mode, and the selector can't show in it)
        PadInput.normalize(event)
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.leaveTouchMode(window, event)
        return ConfirmKey.dispatch(event) { super.dispatchKeyEvent(it) }
    }
}
