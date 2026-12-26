package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.security.crypto.EncryptedSharedPreferences
import com.metallic.chiaki.common.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A PSN account saved on this device. [accountId] is the numeric PSN account id. */
data class PsnAccount(val accountId: String, val onlineId: String, val avatarUrl: String) {
    /** Remote Play wants the id as base64 of the 8-byte little-endian value (same as PsnTokenManager). */
    val accountIdB64: String
        get() = runCatching {
            val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(accountId.toLong())
            Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        }.getOrDefault("")
}

/**
 * Saved PSN accounts + which physical controller (InputDevice descriptor) belongs to which account.
 *
 * Remote Play model: the MAIN account (the one the console was registered with, whose tokens the app uses) is
 * always player 1. Assigning a controller to any other saved account makes that account player 2
 * ([Preferences.psnAccountIdPlayer2] — must also be signed in on the PS5). Each account's NPSSO is kept in
 * encrypted prefs so it can be refreshed / promoted later (account switching is future work).
 */
object Accounts {
    private const val FILE = "cloudpad_accounts"
    private const val KEY_LIST = "accounts"
    private const val KEY_ASSIGN = "controller_assign"

    var accounts by mutableStateOf<List<PsnAccount>>(emptyList())
        private set
    /** descriptor -> accountId */
    var assignments by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var mainId by mutableStateOf("")
        private set

    /**
     * Counts profile changes (switch, sign-out). Anything fetched from PSN notes it before asking and drops its answer
     * if it changed meanwhile: an answer still on its way used to land after a switch, so the new profile showed the
     * previous one's trophies, friends or game.
     */
    @Volatile var epoch = 0
        private set
    @Volatile private var switching = false

    /** Everything kept in memory for the profile that was active: the next one starts empty and loads its own. Main thread. */
    fun resetProfileData(ctx: Context) {
        epoch++
        val app = ctx.applicationContext
        com.metallic.chiaki.cloudpadui.ui.HomeWidgetData.reset()
        com.metallic.chiaki.cloudpadui.ui.OnlineStatus.reset()
        NowPlaying.reset()
        PlayBaseline.reset()
        PremiumAccess.clear(app)
        // leaves the party (with the profile that is in it), drops its sign-in and invitations; the push connection
        // reopens signed in as the new profile
        PartyVoice.resetProfile()
        PsnPush.restart(app)
    }

    /** Opens the accounts' store on a background thread at app start (the Keystore takes ~0.3 s on a TV). */
    fun warm(ctx: Context) {
        if (store != null) return
        val app = ctx.applicationContext
        Thread({ runCatching { prefs(app) } }, "AccountsWarm").start()
    }

    @Volatile private var store: SharedPreferences? = null
    private fun prefs(ctx: Context): SharedPreferences = store ?: synchronized(this) {
        store ?: runCatching {
            val key = com.metallic.chiaki.common.SecureTokenManager.masterKey(ctx)
            EncryptedSharedPreferences.create(
                ctx, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse { ctx.getSharedPreferences("${FILE}_plain", Context.MODE_PRIVATE) }.also { store = it }
    }

    /** base64 LE account id (as stored in Preferences.psnAccountId) -> numeric id */
    fun idFromB64(b64: String): String = runCatching {
        ByteBuffer.wrap(Base64.decode(b64, Base64.NO_WRAP)).order(ByteOrder.LITTLE_ENDIAN).long.toString()
    }.getOrDefault("")

    fun load(ctx: Context, p: Preferences) {
        val sp = prefs(ctx)
        accounts = runCatching {
            val arr = JSONArray(sp.getString(KEY_LIST, "[]"))
            List(arr.length()) { i -> arr.getJSONObject(i).let { PsnAccount(it.getString("id"), it.optString("onlineId"), it.optString("avatar")) } }
        }.getOrDefault(emptyList())
        mainId = idFromB64(p.psnAccountId)
        assignments = readAssignments(sp, mainId)
        syncPlayer2(p)
    }

    /** Controller -> account map of one profile (each profile has its own). The profile that was active before maps
     *  were per profile carries the old shared map over. */
    private fun assignKey(main: String) = if (main.isBlank()) KEY_ASSIGN else "${KEY_ASSIGN}_$main"
    private fun readAssignments(sp: SharedPreferences, main: String): Map<String, String> = runCatching {
        val raw = sp.getString(assignKey(main), null) ?: sp.getString(KEY_ASSIGN, "{}") ?: "{}"
        val o = JSONObject(raw)
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())

    /**
     * Remote Play / cloud player 2 = the account of the most recently assigned controller that isn't this profile's
     * own, recomputed from the map every time. It used to be written only when a controller was given another
     * account, so moving that controller back (or switching profile) left a stale player 2 behind - even the new
     * main account itself.
     */
    /** Player 2's account as [syncPlayer2] picks it (the latest controller assigned to another account), or null. */
    fun player2(): PsnAccount? = assignments.values.toList().asReversed()
        .firstOrNull { it != mainId }?.let { id -> accounts.firstOrNull { it.accountId == id } }

    private fun syncPlayer2(p: Preferences) {
        val p2 = assignments.values.toList().asReversed()
            .firstOrNull { it != mainId }?.let { id -> accounts.firstOrNull { it.accountId == id } }
        p.psnAccountIdPlayer2 = p2?.accountIdB64.orEmpty()
    }

    private fun save(ctx: Context) {
        val arr = JSONArray()
        accounts.forEach { arr.put(JSONObject().put("id", it.accountId).put("onlineId", it.onlineId).put("avatar", it.avatarUrl)) }
        val asg = JSONObject(); assignments.forEach { (k, v) -> asg.put(k, v) }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).putString(assignKey(mainId), asg.toString()).apply()
    }

    private fun upsert(ctx: Context, a: PsnAccount) {
        accounts = accounts.filterNot { it.accountId == a.accountId } + a
        // main account first, the rest in the order they were added
        accounts = accounts.sortedBy { if (it.accountId == mainId) 0 else 1 }
        save(ctx)
    }

    /** Signed out: that account leaves the list with its saved sign-in (it used to stay, offered as one to switch to). The
     *  consoles on this device stay its own for when it signs in again. Main thread, before its id is forgotten. */
    fun signedOut(ctx: Context) {
        val profiles = ctx.getSharedPreferences(com.metallic.chiaki.common.PROFILES_PREFS, Context.MODE_PRIVATE)
        if (mainId.isNotBlank() && !profiles.contains("db_$mainId"))
            profiles.edit().putString("db_$mainId", com.metallic.chiaki.common.activeDatabaseName(ctx)).apply()
        if (mainId.isNotBlank()) {
            prefs(ctx).edit().remove("npsso_$mainId").apply()
            accounts = accounts.filterNot { it.accountId == mainId }
            save(ctx)
        }
        mainId = ""
        resetProfileData(ctx)
    }

    /** The console database of the account that just signed in: its own, not the one of whoever was signed in before. */
    private fun openOwnDatabase(ctx: Context) {
        val id = mainId.ifBlank { return }
        val profiles = ctx.getSharedPreferences(com.metallic.chiaki.common.PROFILES_PREFS, Context.MODE_PRIVATE)
        val active = com.metallic.chiaki.common.activeDatabaseName(ctx)
        val othersOwn = profiles.all.any { (k, v) -> k.startsWith("db_") && k != "db_$id" && v == active }
        val db = profiles.getString("db_$id", null) ?: if (othersOwn) "chiaki_$id" else active
        profiles.edit().putString("db_$id", db).putString("active_db", db).apply()
        if (db == active) return
        com.metallic.chiaki.common.closeDatabase()
        // and nothing fetched for the account before it
        listOf(ctx.cacheDir, ctx.filesDir).forEach { java.io.File(it, "cloud_catalog_cache").deleteRecursively() }
        java.io.File(ctx.cacheDir, "cloudpad-psn-last-played-v1.json").delete()
        java.io.File(ctx.filesDir, "cloudpad-ui/cloudpad-console-games-v1.json").delete()
        java.io.File(ctx.cacheDir, "cloudpad-console-games-v1.json").delete()
    }

    /** Keeps the main (signed-in) account in the list with its current name / picture. */
    fun ensureMain(ctx: Context, p: Preferences, onlineId: String, avatarUrl: String) {
        // mid-switch the stored id is already the new profile's while Home still holds the old name: it would have been
        // saved under the new id (both accounts then showed one name)
        if (switching) return
        mainId = idFromB64(p.psnAccountId)
        if (mainId.isBlank() || onlineId.isBlank()) return
        val cur = accounts.firstOrNull { it.accountId == mainId }
        if (cur == null || cur.onlineId != onlineId || (avatarUrl.isNotBlank() && cur.avatarUrl != avatarUrl))
            upsert(ctx, PsnAccount(mainId, onlineId, avatarUrl.ifBlank { cur?.avatarUrl.orEmpty() }))
    }

    fun isMain(a: PsnAccount) = a.accountId == mainId

    /** An account is signed in now. Others may still be saved on this device after signing out. */
    val signedIn: Boolean get() = mainId.isNotBlank()

    fun accountFor(descriptor: String): PsnAccount? =
        assignments[descriptor]?.let { id -> accounts.firstOrNull { it.accountId == id } }

    /** Saved account NPSSO; keep for a future cloud identity flow once its official request is proven. */
    fun npssoFor(ctx: Context, account: PsnAccount): String? =
        prefs(ctx).getString("npsso_${account.accountId}", null)?.takeIf { it.isNotBlank() }

    /** Controller -> account. A non-main account becomes Remote Play player 2. [takeOver]: a profile is on one
     *  controller at a time - the pads it was on before are unassigned. Returns those pads' descriptors. */
    fun assign(ctx: Context, p: Preferences, descriptor: String, account: PsnAccount, takeOver: Boolean = false): Set<String> {
        if (descriptor.isBlank()) return emptySet()
        val displaced = if (takeOver) assignments.filter { (d, id) -> id == account.accountId && d != descriptor }.keys else emptySet()
        // re-insert at the end: the latest assignment is the newest player 2 candidate
        assignments = (assignments - descriptor - displaced) + (descriptor to account.accountId)
        syncPlayer2(p)
        save(ctx)
        return displaced
    }

    fun remove(ctx: Context, account: PsnAccount) {
        if (isMain(account)) return
        accounts = accounts.filterNot { it.accountId == account.accountId }
        assignments = assignments.filterValues { it != account.accountId }
        prefs(ctx).edit().remove("npsso_${account.accountId}").apply()
        syncPlayer2(Preferences(ctx))   // it may have been player 2
        save(ctx)
    }

    /**
     * Profile switch: [account] becomes the main login (its NPSSO -> secure store, PSN tokens exchanged), with its own
     * console database, cloud catalog and PS Plus status. The current profile's NPSSO is kept so switching back works.
     * Returns null on success, else a message for the user. The caller restarts Home afterwards.
     */
    suspend fun switchTo(ctx: Context, p: Preferences, account: PsnAccount): String? = withContext(Dispatchers.IO) {
        if (isMain(account)) return@withContext null
        if (switching) return@withContext "Already switching profile"
        val npsso = npssoFor(ctx, account)
            ?: return@withContext "Sign in as ${account.onlineId} again (Add account) to switch to it"
        switching = true
        try { doSwitch(ctx, p, account, npsso) } finally { switching = false }
    }

    private suspend fun doSwitch(ctx: Context, p: Preferences, account: PsnAccount, npsso: String): String? {
        val profiles = ctx.getSharedPreferences(com.metallic.chiaki.common.PROFILES_PREFS, Context.MODE_PRIVATE)
        val before = runCatching { p.getNpssoToken() }.getOrNull().orEmpty()
        // keep the current profile: its login, and the console database that is open now
        if (mainId.isNotBlank()) {
            if (before.isNotBlank()) {
                prefs(ctx).edit().putString("npsso_$mainId", before).apply()
                // its saved name / picture may have been overwritten by an earlier switch: refresh them from PSN
                fetchProfile(p, before)?.takeIf { it.accountId == mainId }?.let { fresh -> withContext(Dispatchers.Main) { upsert(ctx, fresh) } }
            }
            if (!profiles.contains("db_$mainId"))
                profiles.edit().putString("db_$mainId", com.metallic.chiaki.common.activeDatabaseName(ctx)).apply()
        }
        val oldAuth = p.psnAuthToken; val oldRefresh = p.psnRefreshToken; val oldExpiry = p.psnAuthTokenExpiry; val oldId = p.psnAccountId
        fun back(): String {
            // the sign-in didn't go through: back to the profile that is still on screen. Its login had already been
            // replaced here, so everything fetched from then on was the other account's under this one's name
            com.metallic.chiaki.common.SecureTokenManager(ctx).let { if (before.isNotBlank()) it.saveNpssoToken(before) else it.clearNpssoToken() }
            p.psnAuthToken = oldAuth; p.psnRefreshToken = oldRefresh; p.psnAuthTokenExpiry = oldExpiry; p.psnAccountId = oldId
            return "Couldn't sign in as ${account.onlineId}. Sign in again with Add account."
        }
        com.metallic.chiaki.common.SecureTokenManager(ctx).saveNpssoToken(npsso)
        if (!com.metallic.chiaki.common.PsnTokenManager(p).exchangeNpssoForTokens(npsso)) return back()
        // signed in, but as the account that was picked? (the account id request failing leaves the previous one stored)
        if (idFromB64(p.psnAccountId) != account.accountId) {
            android.util.Log.w("Accounts", "switch: PSN answered with another account (or none)")
            return back()
        }
        // from here on the profile is the new one: answers still on their way for the old one are dropped
        withContext(Dispatchers.Main) { resetProfileData(ctx) }
        // the app's mobile token belonged to the previous profile
        p.psnTrophyAuthToken = ""; p.psnTrophyRefreshToken = ""; p.psnTrophyAuthTokenExpiry = 0L
        // so did the store region read from its sign-in (the wishlist's currency)
        p.clearAccountLocale()
        p.psnLegalCountry = ""   // the next token brings this profile's own
        // Home shows (and writes back into this list) the current-profile name / picture from prefs: they still held
        // the previous profile's, so both entries ended up with the same name and picture
        val fresh = fetchProfile(p, npsso)?.takeIf { it.accountId == account.accountId }
        p.psnOnlineId = fresh?.onlineId ?: account.onlineId
        p.psnAvatarUrl = fresh?.avatarUrl?.ifBlank { null } ?: account.avatarUrl   // blank -> Home fetches it for the new profile
        val dbName = profiles.getString("db_${account.accountId}", null) ?: "chiaki_${account.accountId}"
        profiles.edit().putString("db_${account.accountId}", dbName).putString("active_db", dbName).apply()
        com.metallic.chiaki.common.closeDatabase()
        // the cloud catalog / owned games cache belongs to the previous profile
        listOf(ctx.cacheDir, ctx.filesDir).forEach { java.io.File(it, "cloud_catalog_cache").deleteRecursively() }
        // so are the PSN last-played times (Cloud row order) and the installed-games list (Quick launch), with the copy an
        // older version kept in the cache folder: it was put back, so the previous profile's games came back with it
        java.io.File(ctx.cacheDir, "cloudpad-psn-last-played-v1.json").delete()
        java.io.File(ctx.filesDir, "cloudpad-ui/cloudpad-console-games-v1.json").delete()
        java.io.File(ctx.cacheDir, "cloudpad-console-games-v1.json").delete()
        withContext(Dispatchers.Main) {
            mainId = account.accountId
            fresh?.let { f -> accounts = accounts.map { if (it.accountId == f.accountId) f else it } }
            accounts = accounts.sortedBy { if (it.accountId == mainId) 0 else 1 }
            // this profile's own controller map, and its player 2
            assignments = readAssignments(prefs(ctx), mainId)
            syncPlayer2(p)
            save(ctx)
            // again now that its name, id and stores are in place: nothing read in between survives
            resetProfileData(ctx)
        }
        return null
    }

    /** The account behind [npsso] with its current PSN name and picture (network; call off the main thread). */
    private suspend fun fetchProfile(p: Preferences, npsso: String): PsnAccount? = runCatching {
        val token = com.metallic.chiaki.trophy.PsnTrophyTokenManager(p).accessTokenFor(npsso) ?: return null
        val id = com.metallic.chiaki.trophy.TrophyService.resolveMyAccountId(token) ?: return null
        val (onlineId, avatar) = com.metallic.chiaki.friends.FriendsService.fetchProfile(token, id) ?: ("" to "")
        PsnAccount(id, onlineId.ifBlank { "PSN user" }, avatar.replace("http://", "https://"))
    }.getOrNull()

    /**
     * Adds (or refreshes) an account from an NPSSO captured by the sign-in popup. If nobody is signed in yet,
     * this NPSSO also becomes the main login (same steps as PsnLoginActivity's finalise). Returns null on failure.
     */
    suspend fun addFromNpsso(ctx: Context, p: Preferences, npsso: String): PsnAccount? = withContext(Dispatchers.IO) {
        runCatching {
            if (!p.hasNpssoToken()) {
                com.metallic.chiaki.common.SecureTokenManager(ctx).saveNpssoToken(npsso)
                com.metallic.chiaki.common.PsnTokenManager(p).exchangeNpssoForTokens(npsso)
                mainId = idFromB64(p.psnAccountId)
                openOwnDatabase(ctx)
            }
            val acc = fetchProfile(p, npsso) ?: return@runCatching null
            prefs(ctx).edit().putString("npsso_${acc.accountId}", npsso).apply()
            // the current profile signed in again (its sign-in had expired): the app's own login is the new one too. Only
            // the saved copy was replaced, so it stayed signed out until a switch away and back
            if (acc.accountId == mainId && p.getNpssoToken() != npsso) {
                com.metallic.chiaki.common.SecureTokenManager(ctx).saveNpssoToken(npsso)
                com.metallic.chiaki.common.PsnTokenManager(p).exchangeNpssoForTokens(npsso)
            }
            withContext(Dispatchers.Main) { upsert(ctx, acc); if (acc.accountId == mainId) PsnPush.restart(ctx.applicationContext) }
            acc
        }.getOrNull()
    }
}
