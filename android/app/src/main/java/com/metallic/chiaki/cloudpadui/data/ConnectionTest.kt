package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.metallic.chiaki.cloudplay.api.CloudStreamingBackend
import com.metallic.chiaki.cloudplay.api.PsCloudOwnership
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.common.Preferences

/**
 * Cloud connection test (the last getting-started tip, and Settings › Cloud): how the device is connected (Wi-Fi with
 * its signal and link speed, or Ethernet) and how fast the nearest PlayStation cloud servers answer. The servers are
 * pinged the way a launch pings them, without allocating one (CloudStreamingBackend.measureConnection): no game
 * starts, no streaming time is used.
 */
object ConnectionTest {
    private const val PREFS = "cloudpad_ui"
    private const val KEY_LAST = "connection_test_last"

    /** The cloud games a test can use (Home keeps this current): Gaikai only lists datacenters for a game the account
     *  can stream. */
    @Volatile var candidates: List<CloudGame> = emptyList()

    enum class Link { WIFI, ETHERNET, MOBILE, OTHER, NONE }

    /** [signal]: Wi-Fi rings to light, 0 (very weak) .. 3 (strong); [linkMbps]: 0 when unknown (Ethernet usually). */
    data class Network(val link: Link, val signal: Int, val linkMbps: Int)

    data class Server(val code: String, val rttMs: Int) {
        val name: String get() = cityName(code)
    }

    enum class Verdict { GREAT, OKAY, SLOW, CLOUD_REACHABLE, NO_CLOUD, SIGNED_OUT, NO_PREMIUM, NO_PS4_GAME }

    /** [downMbps]: the measured download speed ([downloadMbps]), null when it couldn't be measured. */
    data class Result(val network: Network, val best: Server?, val verdict: Verdict, val downMbps: Int? = null) {
        val title: String get() = when (verdict) {
            Verdict.GREAT -> "Your connection is great"
            Verdict.OKAY -> "Your connection is okay"
            Verdict.SLOW -> "Your connection is slow"
            Verdict.CLOUD_REACHABLE -> "Cloud reachable · latency unavailable"
            Verdict.NO_CLOUD -> "Couldn't reach the cloud servers"
            Verdict.SIGNED_OUT -> "Sign in to test the cloud"
            Verdict.NO_PREMIUM -> "Cloud streaming needs PlayStation Plus Premium"
            Verdict.NO_PS4_GAME -> "Play a PS4 cloud game once, then test again"
        }
        /** "Frankfurt · 20 ms · Wi-Fi · 180 Mbps" */
        val detail: String get() = listOfNotNull(
            best?.let { "${it.name} · ${it.rttMs} ms" },
            linkText(network),
            downMbps?.let { "$it Mbps" }
        ).joinToString(" · ")
        /** the Settings row: "Great · Frankfurt 20 ms" */
        val summary: String get() = when (verdict) {
            Verdict.GREAT, Verdict.OKAY, Verdict.SLOW ->
                verdict.name.lowercase().replaceFirstChar { it.uppercase() } + (best?.let { " · ${it.name} ${it.rttMs} ms" } ?: "")
            Verdict.CLOUD_REACHABLE -> "Cloud reachable · latency unavailable"
            Verdict.NO_CLOUD -> "Couldn't reach the cloud servers"
            Verdict.SIGNED_OUT -> "Sign in to PlayStation Network first"
            Verdict.NO_PREMIUM -> "Needs PlayStation Plus Premium"
            Verdict.NO_PS4_GAME -> "Play a PS4 cloud game once first"
        }
    }

    // the link type only: Android's Wi-Fi link speed is the radio rate negotiated at that moment, not what the
    // connection delivers (288 then 576 Mbps half a minute apart on the same network); the speed shown is measured
    private fun linkText(n: Network): String? = when (n.link) {
        Link.WIFI -> "Wi-Fi"
        Link.ETHERNET -> "Ethernet"
        Link.MOBILE -> "Mobile data"
        Link.OTHER -> null
        Link.NONE -> "Not connected"
    }

    /** Cloudflare's public speed-test download (no account, no data sent): read for [DOWNLOAD_SECONDS]. */
    private const val SPEED_URL = "https://speed.cloudflare.com/__down?bytes=100000000"
    private const val DOWNLOAD_SECONDS = 3.0

    /** The real download speed: about three seconds of a large download, timed from its first byte (so the
     *  connection setup doesn't count). Null when it fails, is too short to judge, or the test was cancelled. Not run on
     *  mobile data. */
    private fun downloadMbps(net: Network, isCancelled: () -> Boolean): Int? {
        if (net.link == Link.NONE || net.link == Link.MOBILE) return null
        return runCatching {
            val conn = (java.net.URL(SPEED_URL).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 4000; readTimeout = 4000; useCaches = false
            }
            try {
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    var first = 0L
                    while (!isCancelled()) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val now = System.nanoTime()
                        if (first == 0L) first = now else total += n   // the first chunk only starts the clock
                        if (now - first >= (DOWNLOAD_SECONDS * 1e9).toLong()) break
                    }
                    val secs = (System.nanoTime() - first) / 1e9
                    if (isCancelled() || first == 0L || secs < 0.5 || total < 512_000) null
                    else (total * 8 / secs / 1e6).toInt()
                }
            } finally { conn.disconnect() }
        }.getOrNull()
    }

    /** How the device is connected right now (no network traffic). */
    fun network(context: Context): Network {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return Network(Link.NONE, 0, 0)
        val link = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Link.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Link.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Link.MOBILE
            else -> Link.OTHER
        }
        if (link != Link.WIFI) return Network(link, 0, 0)
        val info: android.net.wifi.WifiInfo? = if (Build.VERSION.SDK_INT >= 31) caps.transportInfo as? android.net.wifi.WifiInfo
            else runCatching {
                @Suppress("DEPRECATION")
                (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)?.connectionInfo
            }.getOrNull()
        val rssi = info?.rssi ?: -127
        // the status bar's four steps: rings lit 3 / 2 / 1 / 0
        val signal = when {
            rssi >= -60 -> 3
            rssi >= -70 -> 2
            rssi >= -80 -> 1
            else -> 0
        }
        return Network(link, signal, (info?.linkSpeed ?: 0).coerceAtLeast(0))
    }

    private const val MAX_GAMES = 5

    /** The games the test can borrow for Gaikai's datacenter list: PS4 ones (PS5 cloud streaming is down since Dec 2026),
     *  the last played first, as [candidates] has them: those already have the streaming right a test needs. */
    private fun testGames(): List<CloudGame> = candidates
        .filter { !it.plusLocked && PsCloudOwnership.streamPlatform(it) == "ps4" }.take(MAX_GAMES)

    /** Runs the test (seconds: Sony's session steps, then the pings). Saves the summary for the Settings row. */
    // off the UI thread: reading the NPSSO token decrypts through the Android keystore (hundreds of ms, CloudLauncher)
    suspend fun run(context: Context, isCancelled: () -> Boolean = { false }): Result =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { measure(context, isCancelled) }

    private suspend fun measure(context: Context, isCancelled: () -> Boolean): Result {
        val net = network(context)
        val prefs = Preferences(context)
        val games = testGames()
        if (!prefs.hasNpssoToken() || games.isEmpty())
            return Result(net, null, if (!prefs.hasNpssoToken()) Verdict.SIGNED_OUT else Verdict.NO_CLOUD,
                downloadMbps(net, isCancelled)).also { save(context, it) }
        // known to have no PS Plus Premium (the same check as Play's popup): Sony opens no cloud session for the
        // datacenter list, so say why instead of a failed test; the connection and its speed are still shown
        if (PremiumAccess.blocked)
            return Result(net, null, Verdict.NO_PREMIUM, downloadMbps(net, isCancelled)).also { save(context, it) }
        val backend = CloudStreamingBackend(context, prefs)
        val npsso = prefs.getNpssoToken()
        var pings: org.json.JSONArray? = null
        var noRight = false
        for (game in games) {
            if (isCancelled()) break
            val answer = backend.measureConnection(
                serviceType = PsCloudOwnership.streamServiceType(game),
                gameIdentifier = PsCloudOwnership.streamIdentifier(game),
                npssoToken = npsso,
                ownedEntitlementId = game.entitlementId,
                ownedPlatform = PsCloudOwnership.streamPlatform(game),
                isCancelled = isCancelled
            )
            pings = answer.getOrNull()
            // only a game without its streaming right yet is worth trying another for
            noRight = answer.exceptionOrNull() is com.metallic.chiaki.cloudplay.api.NoStreamingRightException
            if (!noRight) break
        }
        val best = pings?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val rtt = o.optInt("rtt", 0)
                if (rtt in 1..998) Server(o.optString("dataCenter"), rtt) else null
            }.minByOrNull { it.rttMs }
        }
        // after the pings, not alongside them: a download running meanwhile would inflate the latencies
        val down = downloadMbps(net, isCancelled)
        val verdict = when {
            best == null && (pings?.length() ?: 0) > 0 -> Verdict.CLOUD_REACHABLE
            best == null && noRight -> Verdict.NO_PS4_GAME
            best == null -> Verdict.NO_CLOUD
            best.rttMs > 80 || (down != null && down < 8) -> Verdict.SLOW
            best.rttMs <= 40 && (down == null || down >= 30) &&
                (net.link == Link.ETHERNET || (net.link == Link.WIFI && net.signal >= 2)) -> Verdict.GREAT
            else -> Verdict.OKAY
        }
        android.util.Log.w("ConnectionTest", "${net.link} signal=${net.signal} link=${net.linkMbps} Mbps, down=$down Mbps, " +
            "best=${best?.code} ${best?.rttMs} ms of ${pings?.length() ?: 0} answers -> $verdict")
        return Result(net, best, verdict, down).also { save(context, it) }
    }

    private fun save(context: Context, r: Result) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST, r.summary).apply()
    }

    /** The last result's summary for the Settings row, or null before the first test. */
    fun lastSummary(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)

    /** Gaikai's datacenter codes ("fraa", "amsb"...) as city names; unknown codes stay as they are. */
    fun cityName(code: String): String = when (code.take(3).lowercase()) {
        "fra" -> "Frankfurt"; "ams" -> "Amsterdam"; "lon", "lhr" -> "London"; "par", "cdg" -> "Paris"
        "mil", "mxp" -> "Milan"; "mad" -> "Madrid"; "sto", "arn" -> "Stockholm"; "waw", "war" -> "Warsaw"
        "vie" -> "Vienna"; "dub" -> "Dublin"; "zrh" -> "Zurich"; "bru" -> "Brussels"
        "lax" -> "Los Angeles"; "sjc", "sfo" -> "San Jose"; "sea" -> "Seattle"; "iad", "ash" -> "Ashburn"
        "nyc", "ewr", "jfk" -> "New York"; "ord", "chi" -> "Chicago"; "dfw", "dal" -> "Dallas"; "mia" -> "Miami"
        "atl" -> "Atlanta"; "den" -> "Denver"; "phx" -> "Phoenix"; "tor", "yyz" -> "Toronto"
        "tyo", "nrt", "tok" -> "Tokyo"; "osa", "kix" -> "Osaka"; "hkg" -> "Hong Kong"; "sin" -> "Singapore"
        "syd" -> "Sydney"; "sel", "icn" -> "Seoul"
        else -> code.uppercase()
    }
}
