package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build

/**
 * Device class for render budgets. The Mi TV (Amlogic, 4 small cores, 32-bit, a small Mali GPU) measured a 53 ms
 * median home-screen frame with the full effects; the Tab S9 has several times the budget. TV builds of the
 * backdrop effects draw less and update less often (see ParticleField / LightShine), not differently.
 */
object Device {
    @Volatile private var tv: Boolean? = null

    const val TYPE_AUTO = 0
    const val TYPE_TV = 1
    const val TYPE_PHONE_OR_TABLET = 2

    private fun detectedTv(context: Context) =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

    /** About > Device type wins over detection; read once, so a change applies the next time the app starts. */
    fun isTv(context: Context): Boolean = tv ?: when (com.metallic.chiaki.common.Preferences(context).deviceType) {
        TYPE_TV -> true
        TYPE_PHONE_OR_TABLET -> false
        else -> detectedTv(context)
    }.also { tv = it }

    /** About > Platform: what this device really is, whatever Device type is set to. */
    fun platformLabel(context: Context): String {
        // the system's width: the app overrides its own density, so its own configuration can't tell a phone from a tablet
        val kind = when {
            detectedTv(context) -> "Android TV"
            Resources.getSystem().configuration.smallestScreenWidthDp >= 600 -> "Tablet"
            else -> "Phone"
        }
        val model = if (Build.MODEL.startsWith(Build.MANUFACTURER, true)) Build.MODEL else "${Build.MANUFACTURER} ${Build.MODEL}"
        return "$kind · $model · Android ${Build.VERSION.RELEASE}"
    }
}
