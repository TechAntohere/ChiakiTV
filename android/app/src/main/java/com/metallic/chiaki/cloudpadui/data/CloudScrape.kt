package com.metallic.chiaki.cloudpadui.data

import com.metallic.chiaki.common.LogRedact
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * A streamable PS Cloud game scraped from the public PlayStation gameslist catalog (no login).
 * [masterArt] is the square "master art" key image on image.api.playstation.com (vulcan); the vulcan
 * endpoint resizes/crops on the fly via ?w=&h=&thumb=1, so we can derive square tiles and wide heroes
 * from the same base URL. Per-game extra layers (hero, logo, screenshots) come later from the Store media API.
 */
data class CloudGame(
    val name: String,
    val conceptId: Long,
    val productId: String,
    val masterArt: String,
    val genres: List<String>,
    val devices: List<String>,
) {
    /** square master art at a given pixel size */
    fun square(px: Int): String = masterArt + (if ('?' in masterArt) "&" else "?") + "w=$px&h=$px&thumb=1"
    /** wide crop of the key art for a hero/background */
    fun wide(w: Int, h: Int): String = masterArt + (if ('?' in masterArt) "&" else "?") + "w=$w&h=$h&thumb=1"
}

/**
 * The full art layer set for one game, scraped from its PS Store concept page (public, no login).
 * Layers are raw vulcan URLs; callers add ?w=&h=&thumb=1 for photos. [logo] is a transparent PNG, so it
 * must stay un-thumbed to keep its alpha.
 */
data class GameArt(
    val conceptId: Long,
    val master: String? = null,          // square key art
    val cover: String? = null,           // GAMEHUB_COVER_ART (wide)
    val background: String? = null,      // BACKGROUND / BACKGROUND_LAYER_ART (hero backdrop)
    val hero: String? = null,            // HERO_CHARACTER (character cutout)
    val logo: String? = null,            // transparent logo
) {
    private fun sized(url: String, query: String): String = url + (if ('?' in url) "&" else "?") + query
    fun masterUrl(w: Int, h: Int): String? = master?.let { sized(it, "w=$w&h=$h&thumb=1") }
    fun coverUrl(w: Int, h: Int): String? = cover?.let { sized(it, "w=$w&h=$h&thumb=1") }
    fun bg(w: Int, h: Int): String? = background?.let { sized(it, "w=$w&h=$h&thumb=1") }
    fun logoUrl(w: Int): String? = logo?.let { sized(it, "w=$w") } // keep alpha; never append a second '?'
    fun heroUrl(h: Int): String? = hero?.let { sized(it, "h=$h") }
    val hasHero: Boolean get() = background != null || hero != null || cover != null
}

/** Scrapes the public PS5 cloud catalog and caches it on disk for a day. */
object CloudScrape {
    private const val UA = com.metallic.chiaki.cloudplay.UserAgents.STORE_SCRAPE
    private const val CATALOG_URL = "https://www.playstation.com/bin/imagic/gameslist?locale=en-us&categoryList=all-ps5-list"
    private const val CACHE_MS = 86_400_000L

    @Volatile private var memo: List<CloudGame>? = null

    /** The catalogue if it's been read already. */
    fun peek(): List<CloudGame>? = memo

    suspend fun fetch(context: Context, force: Boolean = false): List<CloudGame> = withContext(Dispatchers.IO) {
        memo?.let { if (!force) return@withContext it }
        val body = readBody(context, force)
        val parsed = parse(body)
        if (parsed.isNotEmpty()) memo = parsed
        parsed
    }

    private val artMemo = java.util.concurrent.ConcurrentHashMap<Long, GameArt>()

    // ---- store product -> concept (PS Now games) ----
    // Kamaji's PS Now catalog has product ids but no concept ids, so those games got no store art and no logo.
    // libchiaki-core maps a product to its concept with the authenticated mobile GraphQL (concept_by_product);
    // same operation, hash and headers here. Hits are kept on disk, misses for this run only.
    private const val APP_GQL_URL = "https://m.np.playstation.com/api/graphql/v1/op"
    private const val PRODUCT_CONCEPT_OP = "metGetConceptByProductIdQuery"
    private const val PRODUCT_CONCEPT_HASH = "e9ff5930be8bf1dc5c1e6c1c7edc615503fef5b75bf3cd7b3f24b34f88ee7141"
    private const val PSN_APP = "PlayStationApp"
    private const val PSN_APP_VERSION = "26.9.2"
    private val productConcepts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val productMisses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var productConceptsLoaded = false

    private fun productConceptFile(context: Context) =
        File(context.filesDir, "cloudpad-ui/art-manifests/product-concepts.json").apply { parentFile?.mkdirs() }

    private fun loadProductConcepts(context: Context) {
        if (productConceptsLoaded) return
        productConceptsLoaded = true
        runCatching {
            val f = productConceptFile(context)
            if (!f.exists()) return
            val o = org.json.JSONObject(f.readText())
            o.keys().forEach { k -> o.optLong(k).takeIf { it > 0 }?.let { productConcepts[k] = it } }
        }
    }

    /** A concept already looked up for [productId] (memory or disk), without any network. */
    fun cachedConceptForProduct(context: Context, productId: String): Long? {
        if (productId.isBlank()) return null
        loadProductConcepts(context)
        return productConcepts[productId]
    }

    /** The store concept of [productId] (a PS Now game), so its art and logo can be fetched like any cloud game. */
    /** a product's concept from the public catalog (no sign-in), asked in [country]'s store */
    private fun publicConcept(productId: String, country: String): Long? = runCatching {
        val r = com.metallic.chiaki.cloudplay.api.HttpClient.get(
            "https://m.np.playstation.com/api/catalog/v2/products/$productId?includeConcept=true&country=$country&language=en&age=99",
            mapOf("Accept" to "application/json"))
        if (r.statusCode !in 200..299) null
        else org.json.JSONObject(r.body).optJSONObject("concept")?.optLong("id")?.takeIf { it > 0 }
    }.getOrNull()?.also { android.util.Log.i("CloudScrape", "product $productId: concept $it from the public catalog ($country)") }

    suspend fun conceptIdForProduct(context: Context, productId: String): Long? = withContext(Dispatchers.IO) {
        cachedConceptForProduct(context, productId)?.let { return@withContext it }
        if (productId.isBlank() || productId in productMisses) return@withContext null
        val token = runCatching {
            com.metallic.chiaki.trophy.PsnTrophyTokenManager(com.metallic.chiaki.common.Preferences(context)).getValidToken()
        }.getOrNull()
        if (token == null) {
            android.util.Log.w("CloudScrape", "product concept: no PSN app token")
            return@withContext null
        }
        // the product's own store: PS Now products are mostly EP (Europe), which the US store answers with nothing
        val locale = when (productId.take(2).uppercase()) {
            "EP" -> "en-GB"; "JP" -> "ja-JP"; "HP" -> "en-HK"; "KP" -> "ko-KR"; else -> "en-US"
        }
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val url = "$APP_GQL_URL?operationName=$PRODUCT_CONCEPT_OP" +
            "&variables=" + enc("{\"productId\":\"$productId\"}") +
            "&extensions=" + enc("{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"$PRODUCT_CONCEPT_HASH\"}}")
        val response = runCatching {
            com.metallic.chiaki.cloudplay.api.HttpClient.get(url, mapOf(
                "Authorization" to "Bearer $token",
                "X-Psn-App-Ver" to "$PSN_APP/$PSN_APP_VERSION",
                "apollographql-client-name" to PSN_APP,
                "apollographql-client-version" to PSN_APP_VERSION,
                "disable_query_whitelist" to "false",
                "x-psn-store-locale-override" to locale,
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ))
        }.getOrNull()
        if (response == null) {
            android.util.Log.w("CloudScrape", "product concept $productId: request failed")
            return@withContext null
        }
        // a network or auth failure is not a miss: try again next time
        if (response.statusCode !in 200..299) {
            android.util.Log.w("CloudScrape", "product concept $productId: HTTP ${response.statusCode} ${LogRedact.text(response.body.take(160))}")
            return@withContext null
        }
        val concept = runCatching {
            org.json.JSONObject(response.body).optJSONObject("data")?.optJSONObject("productRetrieve")
                ?.optJSONObject("concept")?.optString("id")?.toLongOrNull()
        }.getOrNull()?.takeIf { it > 0 }
            // the app's store is the ACCOUNT's: a PS Now product of another store (GB's Miles Morales, CUSA20177, for an
            // RO account) is "no required storefront" there. The public catalog answers in the product's own store
            ?: publicConcept(productId, locale.substringAfter('-'))
        if (concept == null || concept <= 0) {
            productMisses.add(productId)
            android.util.Log.w("CloudScrape", "no store concept for product $productId ($locale): ${LogRedact.text(response.body.take(160))}")
            return@withContext null
        }
        productConcepts[productId] = concept
        runCatching {
            val o = org.json.JSONObject(); productConcepts.forEach { (k, v) -> o.put(k, v) }
            productConceptFile(context).writeText(o.toString())
        }
        concept
    }

    /** Already-resolved launch art, without disk or network work.  The Home and stream activities
     *  use this during their hand-off so the second Compose scene paints the exact same frame on
     *  its first composition instead of briefly falling back to the title/gradient. */
    fun peekArt(conceptId: Long): GameArt? = artMemo[conceptId]
    // Sony's media objects do not keep role/type/url adjacent. Stay bounded to
    // one JSON object, but allow intervening fields so LOGO and layer roles parse.
    private val mediaRegex = Regex(
        "\"role\":\"([A-Z_]+)\"[^{}]{0,768}?\"url\":\"(https://image\\.api\\.playstation\\.com/vulcan/[^\"]+)\""
    )

    // PS Store GraphQL persisted query (found via store.playstation.com DevTools → Network). Sony can rotate this
    // hash when the store site updates; if so the HTML fallback keeps working — grab the new hash from the
    // "conceptRetrieveForMedia" request in DevTools and replace GQL_HASH.
    private const val GQL_URL = "https://web.np.playstation.com/api/graphql/v1/op"
    private const val GQL_OP = "conceptRetrieveForMedia"
    private const val GQL_HASH = "615a2c4618229aa2f11c10fe497eaf4fdc151e4dcc0b6b82e154aeacb0123c2d"

    /** Full art-layer set for one game: GraphQL first (~12 KB, concept vs product media separated), the 1 MB
     *  store HTML page as fallback. Cached in memory and on disk. */
    suspend fun fetchArt(context: Context, conceptId: Long): GameArt = withContext(Dispatchers.IO) {
        artMemo[conceptId]?.let { return@withContext it }
        val art = runCatching { fetchArtGql(context, conceptId) }.getOrNull()
            ?: fetchArtHtml(context, conceptId)
        if (art.master != null || art.cover != null || art.logo != null) artMemo[conceptId] = art
        art
    }

    /** Concept-level media wins, product-level fills gaps. The separated parallax pair (BACKGROUND_LAYER_ART +
     *  HERO_CHARACTER) lives at concept level; plain BACKGROUND has the character baked in, so it is NEVER
     *  used under HERO_CHARACTER (that doubled the character). No layer art -> no hero; UIs fall back to the cover. */
    private fun artFrom(conceptId: Long, concept: Map<String, String>, product: Map<String, String>): GameArt {
        fun pick(role: String) = concept[role] ?: product[role]
        val layer = pick("BACKGROUND_LAYER_ART")
        return GameArt(
            conceptId = conceptId,
            master = pick("MASTER"),
            cover = pick("GAMEHUB_COVER_ART"),
            background = layer,
            hero = if (layer != null) pick("HERO_CHARACTER") else null,
            logo = pick("LOGO"),
        )
    }

    private fun fetchArtGql(context: Context, conceptId: Long): GameArt? {
        val cache = File(context.filesDir, "cloudpad-ui/art-manifests/concept-gql-$conceptId.json").apply { parentFile?.mkdirs() }
        fun download(): String? {
            fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
            val url = "$GQL_URL?operationName=$GQL_OP" +
                "&variables=" + enc("{\"conceptId\":\"$conceptId\"}") +
                "&extensions=" + enc("{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"$GQL_HASH\"}}")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 10000; readTimeout = 15000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept-Language", "en-US")
                setRequestProperty("X-Psn-Store-Locale-Override", "en-US")
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode != 200) return null
            return conn.inputStream.bufferedReader().use { it.readText() }
        }
        // a day-old manifest is still used at once (store art rarely changes) and refreshed in the background for next
        // time: re-downloading it first held the launch scene on a black screen on the first launch of each day
        val cached = cache.exists()
        if (cached && System.currentTimeMillis() - cache.lastModified() >= CACHE_MS) kotlin.concurrent.thread(isDaemon = true) {
            runCatching {
                download()?.takeIf { org.json.JSONObject(it).optJSONObject("data")?.optJSONObject("conceptRetrieve") != null }
                    ?.let { cache.writeText(it) }
            }
        }
        val body = if (cached) cache.readText() else download() ?: return null
        // a rotated hash / bad id comes back as {"errors":[...]} with no data -> fall back to HTML
        val cr = org.json.JSONObject(body).optJSONObject("data")?.optJSONObject("conceptRetrieve") ?: return null
        fun roles(arr: JSONArray?): Map<String, String> {
            val m = LinkedHashMap<String, String>()
            if (arr != null) for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("type") != "IMAGE") continue
                val role = o.optString("role"); val u = o.optString("url")
                if (role.isNotEmpty() && u.startsWith("http")) m.putIfAbsent(role, u)
            }
            return m
        }
        val art = artFrom(
            conceptId,
            concept = roles(cr.optJSONArray("media")),
            product = roles(cr.optJSONObject("defaultProduct")?.optJSONArray("media"))
        )
        if (art.master == null && art.cover == null) return null
        if (!cached) runCatching { cache.writeText(body) }
        return art
    }

    private val descMemo = java.util.concurrent.ConcurrentHashMap<Long, String>()
    /** Already-fetched description, without any I/O (lets the UI show cached text on the first frame). */
    fun peekDescription(conceptId: Long): String? = descMemo[conceptId]

    /** The game's store description: the short line the PS5 itself shows ("At the northern edge of Japan, a new warrior
     *  rises."). Some games have it only on the edition the page sells (Ghost of Tsushima's "A storm is coming"); with none
     *  at all (Cyberpunk 2077, GTA V) it's the long text. The long ones go stale: Ghost of Yotei's
     *  still says it "comes to PlayStation 5 consoles in 2025". They are only in the store page (the public GraphQL
     *  queries don't carry them — checked the store bundles), but the Concept's block sits ~60 KB into the ~1 MB page, so
     *  the page is streamed and the read stops as soon as it is found. Only the text is cached (a week). */
    suspend fun fetchDescription(context: Context, conceptId: Long): String = withContext(Dispatchers.IO) {
        descMemo[conceptId]?.let { return@withContext it }
        val dir = File(context.filesDir, "cloudpad-ui/art-manifests").apply { mkdirs() }
        val cache = File(dir, "desc-line-$conceptId.txt")
        if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < CACHE_MS * 7)
            cache.readText().takeUnless(::notEnglish)?.let { descMemo[conceptId] = it; return@withContext it }
        // what older versions kept: the long text, then the short one without the editions' lines
        File(dir, "desc-$conceptId.txt").delete(); File(dir, "desc-short-$conceptId.txt").delete()
        // the game's own descriptions, then its edition's
        val blocks = runCatching { streamConceptDescriptions(conceptId) }.getOrNull().orEmpty()
        if (blocks.isEmpty()) return@withContext ""
        fun lines(block: JSONArray, type: String): List<String> {
            val raw = (0 until block.length()).mapNotNull { block.optJSONObject(it) }
                .firstOrNull { it.optString("type") == type }?.optString("value").orEmpty()
            return raw.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("<[^>]+>"), "").replace("\r", "")
                // The Last of Us Part II's short text is a single zero-width space
                .replace(Regex("[\\u200B-\\u200D\\u2060\\uFEFF]"), "")
                .split("\n").map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() && !notEnglish(it) }
        }
        val text = blocks.map { lines(it, "SHORT").joinToString(" ") }.firstOrNull { it.isNotEmpty() } ?: run {
            val long = blocks.map { lines(it, "LONG") }.firstOrNull { it.isNotEmpty() }.orEmpty()
            // lines that don't describe the game: old offers, which versions a purchase covers, headlines in capitals
            long.filterNot { l -> descNotice.containsMatchIn(l) || l.none { it.isLowerCase() } }.ifEmpty { long }.joinToString(" ")
        }
        if (text.isNotEmpty()) {
            descMemo[conceptId] = text
            runCatching { cache.writeText(text) }
        }
        text
    }

    /** A text in another script. The English page of FARCRY 3 Classic Edition has a Chinese short text for the game
     *  (Sony's own slip); its edition's, the next one looked at, is English. A single foreign letter or two is a name. */
    private fun notEnglish(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        return text.count { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN } * 2 > letters
    }

    private val descNotice = Regex("^(special introductory price|this product entitles you)", RegexOption.IGNORE_CASE)

    /** Reads the store page in 32 KB steps until the Concept's own descriptions are complete (cap 1.5 MB).
     *  Returns them first, then the first edition's met on the way (the one the page sells; it comes before the
     *  Concept's), for what the Concept's lack: editions carry their own, with promo lines ("Get the X pack free…"). */
    private fun streamConceptDescriptions(conceptId: Long): List<JSONArray> {
        val conn = (URL("https://store.playstation.com/en-us/concept/$conceptId").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 10000; readTimeout = 20000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        val mark = "\"descriptions\":["
        val sb = StringBuilder(128 * 1024)
        val buf = CharArray(32 * 1024)
        var scanFrom = 0
        var other: JSONArray? = null
        try {
            conn.inputStream.bufferedReader().use { r ->
                while (sb.length < 1_500_000) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    var i = sb.indexOf(mark, scanFrom)
                    while (i >= 0) {
                        val open = i + mark.length - 1
                        val end = arrayEnd(sb, open)
                        if (end < 0) break                            // block not fully received yet: read more
                        val block = runCatching { JSONArray(sb.substring(open, end + 1)) }.getOrNull()?.takeIf { it.length() > 0 }
                        val back = sb.substring((i - 3000).coerceAtLeast(0), i)
                        val isConcept = back.lastIndexOf("\"__typename\":\"Concept\"") > back.lastIndexOf("\"__typename\":\"Product\"")
                        if (block != null) { if (isConcept) return listOfNotNull(block, other) else if (other == null) other = block }
                        scanFrom = end
                        i = sb.indexOf(mark, scanFrom)
                    }
                }
            }
        } finally { conn.disconnect() }
        return listOfNotNull(other)
    }

    /** Where the JSON array opening at [open] closes (brackets inside its texts don't count), or -1: not all there yet. */
    private fun arrayEnd(s: CharSequence, open: Int): Int {
        var depth = 0; var inText = false; var i = open
        while (i < s.length) {
            val c = s[i]
            if (inText) { if (c == '\\') i++ else if (c == '"') inText = false }
            else when (c) { '"' -> inText = true; '[' -> depth++; ']' -> if (--depth == 0) return i }
            i++
        }
        return -1
    }

    /** HTML fallback: the store page embeds the same media JSON. */
    private fun fetchArtHtml(context: Context, conceptId: Long): GameArt {
        val cacheFile = File(context.filesDir, "cloudpad-ui/art-manifests/concept-$conceptId.html").apply {
            parentFile?.mkdirs()
            val legacy = File(context.cacheDir, "concept-$conceptId.html")
            if (!exists() && legacy.exists()) runCatching { legacy.copyTo(this, overwrite = false) }
        }
        val html = runCatching {
            if (cacheFile.exists() && System.currentTimeMillis() - cacheFile.lastModified() < CACHE_MS) cacheFile.readText()
            else {
                val conn = (URL("https://store.playstation.com/en-us/concept/$conceptId").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 10000; readTimeout = 20000; instanceFollowRedirects = true
                    setRequestProperty("User-Agent", UA)
                }
                conn.inputStream.bufferedReader().use { it.readText() }.also { runCatching { cacheFile.writeText(it) } }
            }
        }.getOrDefault("")
        // first url wins per role
        val byRole = HashMap<String, String>()
        mediaRegex.findAll(html).forEach { m -> byRole.putIfAbsent(m.groupValues[1], m.groupValues[2]) }
        return artFrom(conceptId, byRole, emptyMap())
    }

    private fun readBody(context: Context, force: Boolean): String {
        val cache = File(context.filesDir, "cloudpad-ui/cloud-scrape-catalog.json").apply {
            parentFile?.mkdirs()
            val legacy = File(context.cacheDir, "cloud-catalog.json")
            if (!exists() && legacy.exists()) runCatching { legacy.copyTo(this, overwrite = false) }
        }
        if (!force && cache.exists() && System.currentTimeMillis() - cache.lastModified() < CACHE_MS)
            return runCatching { cache.readText() }.getOrDefault("")
        val conn = (URL(CATALOG_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000; readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", UA)
        }
        return conn.inputStream.bufferedReader().use { r ->
            val b = r.readText(); runCatching { cache.writeText(b) }; b
        }
    }

    private fun parse(body: String): List<CloudGame> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("[")) return emptyList()
        val out = LinkedHashMap<Long, CloudGame>()
        val groups = JSONArray(trimmed)
        for (gi in 0 until groups.length()) {
            val games = groups.optJSONObject(gi)?.optJSONArray("games") ?: continue
            for (i in 0 until games.length()) {
                val o = games.optJSONObject(i) ?: continue
                if (!o.optBoolean("streamingSupported", false)) continue
                val img = o.optString("imageUrl").trim()
                if (!img.startsWith("http")) continue
                val cid = o.optLong("conceptId")
                if (cid == 0L || out.containsKey(cid)) continue
                val genres = o.optJSONArray("genre")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
                val devices = o.optJSONArray("device")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
                out[cid] = CloudGame(
                    name = o.optString("name").ifBlank { o.optString("nameEn") },
                    conceptId = cid,
                    productId = o.optString("productId"),
                    masterArt = img,
                    genres = genres,
                    devices = devices,
                )
            }
        }
        return out.values.sortedBy { it.name.lowercase() }
    }
}
