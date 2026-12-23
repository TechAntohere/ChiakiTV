package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metallic.chiaki.cloudplay.api.PsPlusPremium
import com.metallic.chiaki.common.Preferences

/**
 * The signed-in account's cloud-streaming access (PS Plus Premium), for the Cloud tab: the last answer is kept on the
 * device so the Stream button is right from the first frame, and refreshed in the background at most every 30 min
 * (app start / resume), on demand ("Check again") and after an account change. Unknown (never checked, or the check
 * failed) never blocks a launch: Sony's own "subscription required" error stays the backstop.
 */
object PremiumAccess {
    private const val TAG = "PsPlusPremium"
    private const val PREFS = "cloudpad_premium"
    private const val KEY_ACCESS = "access"
    private const val KEY_TIER = "tier"
    private const val KEY_PLANS = "plans"
    private const val KEY_AT = "checked_at"
    private const val MAX_AGE_MS = 30 * 60 * 1000L

    /** null = unknown. */
    var access by mutableStateOf<PsPlusPremium.Access?>(null)
        private set
    var tier by mutableStateOf<String?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    /** The account's cloud-streaming plan ids (for the cloud catalog / claim lookups); empty = unknown. */
    @Volatile var planIds: List<String> = emptyList()
        private set

    @Volatile private var loaded = false
    private val main = Handler(Looper.getMainLooper())

    /** Can't stream from the cloud (known; unknown doesn't block). */
    val blocked: Boolean get() = access == PsPlusPremium.Access.NONE || access == PsPlusPremium.Access.UPGRADE

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        access = p.getString(KEY_ACCESS, null)?.let { runCatching { PsPlusPremium.Access.valueOf(it) }.getOrNull() }
        tier = p.getString(KEY_TIER, null)
        planIds = p.getString(KEY_PLANS, null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
    }

    /** In the background; skipped while the saved answer is younger than 30 min unless [force]. */
    fun refresh(context: Context, force: Boolean = false) {
        load(context)
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force && System.currentTimeMillis() - p.getLong(KEY_AT, 0L) < MAX_AGE_MS) {
            android.util.Log.w(TAG, "saved answer $access is fresh, not re-checking")
            return
        }
        if (checking) return
        val prefs = Preferences(app)
        if (!prefs.hasNpssoToken()) { android.util.Log.w(TAG, "not signed in to PSN, not checking"); return }
        checking = true
        val epoch = Accounts.epoch
        android.util.Log.w(TAG, "checking (saved answer: $access)")
        Thread({
            val status = runCatching { PsPlusPremium.check(prefs) }
                .onFailure { android.util.Log.w(TAG, "check failed", it) }.getOrNull()
            android.util.Log.w(TAG, "result: ${status?.access ?: "unknown (kept $access)"} tier=${status?.tier}")
            main.post {
                // another profile meanwhile: this answer (and the check that is running now) isn't about it
                if (epoch != Accounts.epoch) return@post
                checking = false
                if (status != null) {
                    access = status.access
                    tier = status.tier
                    planIds = status.planIds
                    p.edit().putString(KEY_ACCESS, status.access.name).putString(KEY_TIER, status.tier)
                        .putString(KEY_PLANS, status.planIds.joinToString(","))
                        .putLong(KEY_AT, System.currentTimeMillis()).apply()
                }
            }
        }, "PremiumCheck").apply { isDaemon = true }.start()
    }

    /** Signed out / another account: forget the answer (the next refresh asks again). */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        access = null
        tier = null
        planIds = emptyList()
        // a check still running is the previous account's: the next refresh must not wait for it
        checking = false
    }
}
