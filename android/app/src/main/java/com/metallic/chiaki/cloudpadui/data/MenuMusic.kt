package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * A game's PS5 menu music (its snd0), played at the Settings > Home volume (default 70%) while its tile is selected on Home's row or the Cloud
 * tab. Which games: assets/music-index.json (title -> its version file on Sony's server; built by
 * tools/music-index). From the version file, Sony's own chain: the newest game version's metadata container
 * (_sc.pkg) -> its entry table (one range read) -> param.json, checked to be that game -> the snd0.at9 bytes alone
 * (~1 MB of a 100 MB+ file). PS4 games need no index: their version file's address follows from the title id, and
 * their newest patch package carries the snd0 when the game shipped one in it (see [ps4Source]). Cached per game
 * version, rechecked once a day; decoded (ATRAC9) by [Atrac9].
 */
object MenuMusic {
    private const val TAG = "MenuMusic"
    @Volatile private var volume = 0.7f
    /** Settings > Home volume, 0..1; applies to the track playing now too (unless it is mid-fade) */
    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        val t = track
        if (t != null && !fading) runCatching { t.setVolume(volume) }
    }
    @Volatile private var fading = false
    private const val RECHECK_MS = 24L * 3600 * 1000
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---------------------------------------------------------------- the index

    /** [versionXml]: the game's version file (follows new patches). Without one, [scPkg]: one version's metadata
     *  container (_sc.pkg) straight away, named [scVersion]; for games whose version file nobody has found, only the
     *  container's link (stays on that version's music; menu music hardly ever changes between patches). */
    private class Entry(val titleId: String, val name: String, val contentId: String, val versionXml: String,
                        val ps4: Boolean = false, val scPkg: String = "", val scVersion: String = "",
                        /** PS4 original package ([scPkg]): the SHA-256 its header must have (its host is plain HTTP) */
                        val header: String = "") {
        /** Its name in the cache. An original package's song is kept apart from what the game's patches said ("none"). */
        val fileId get() = if (header.isEmpty()) titleId else titleId + "o"
    }
    @Volatile private var index: Map<String, Entry>? = null
    private val ps4Entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    private fun index(ctx: Context): Map<String, Entry> = index ?: runCatching {
        val o = JSONObject(ctx.assets.open("music-index.json").bufferedReader().use { it.readText() }).getJSONObject("titles")
        o.keys().asSequence().associateWith { k ->
            val e = o.getJSONObject(k)
            Entry(k, e.optString("name"), e.optString("contentId"), e.optString("versionXml"),
                scPkg = e.optString("scPkg"), scVersion = e.optString("scVersion"))
        }.filterValues { it.versionXml.isNotEmpty() || it.scPkg.isNotEmpty() }
    }.getOrElse { Log.w(TAG, "no index: ${it.javaClass.simpleName}"); emptyMap() }.also { index = it }

    /** The index's PS4 half. [names]: games known to carry a song, by [looseKey] -> title id, for a PS5 game without one
     *  whose PS4 version isn't among the copies at hand. [originals]: games whose song is only in their original
     *  package, not in the newest patch (title id -> that package and its header's SHA-256). */
    private class Ps4Index(val names: Map<String, String>, val originals: Map<String, Entry>)
    @Volatile private var ps4Index: Ps4Index? = null
    private fun ps4Index(ctx: Context): Ps4Index = ps4Index ?: runCatching {
        val o = JSONObject(ctx.assets.open("music-index.json").bufferedReader().use { it.readText() })
        val patched = o.getJSONObject("ps4"); val first = o.getJSONObject("ps4Originals")
        val originals = first.keys().asSequence().associateWith { k ->
            val e = first.getJSONObject(k)
            Entry(k, e.getString("name"), "", "", ps4 = true, scPkg = e.getString("pkg"), scVersion = "original", header = e.getString("header"))
        }
        Ps4Index(originals.values.associate { looseKey(it.name) to it.titleId } +
            patched.keys().asSequence().associateBy { looseKey(patched.getString(it)) }, originals)
    }.getOrElse { Log.w(TAG, "no PS4 index: ${it.javaClass.simpleName}"); Ps4Index(emptyMap(), emptyMap()) }.also { ps4Index = it }

    private fun key(name: String) = name.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** Edition / platform words a store name ends with ("Grand Theft Auto V (PlayStation®5)", "Ghost of Tsushima
     *  DIRECTOR'S CUT"), dropped from the end only, so names that differ for real ("... 2", "Miles Morales") stay
     *  apart. "Remastered" too: the PS4 original (Marvel's Spider-Man, whose patch has no music) gets its PS5
     *  remaster's song. */
    private val EDITION_ENDS = listOf("directorscut", "digitaldeluxeedition", "deluxeedition", "standardedition",
        "completeedition", "ultimateedition", "goldedition", "gameoftheyearedition", "goty", "remastered",
        "playstation5", "playstation4", "ps5", "ps4")

    /** [key] without bracketed parts and those endings. */
    private fun looseKey(name: String): String {
        var k = key(name.replace(Regex("[(\\[][^)\\]]*[)\\]]"), " "))
        var cut = true
        while (cut) {
            cut = false
            for (w in EDITION_ENDS) if (k.endsWith(w) && k.length >= w.length + 4) { k = k.dropLast(w.length); cut = true }
        }
        return k
    }

    /** This game's entry: by title id, else another region of the same game (same name; then the same name without
     *  its edition / platform words), else, for a PS4 game, its own update file (no index needed). */
    private fun entryFor(ctx: Context, titleId: String?, name: String?): Entry? {
        val idx = index(ctx)
        titleId?.let { idx[it] }?.let { return it }
        val k = name?.let(::key)?.takeIf { it.length >= 4 }
        k?.let { kk -> idx.values.firstOrNull { key(it.name) == kk } }?.let { return it }
        val lk = name?.let(::looseKey)?.takeIf { it.length >= 4 }
        lk?.let { kk -> idx.values.firstOrNull { looseKey(it.name) == kk } }?.let { return it }
        return titleId?.takeIf { it.startsWith("CUSA") }?.let { ps4Entry(ctx, it, name) }
    }

    private fun ps4Entry(ctx: Context, tid: String, name: String?): Entry = ps4Index(ctx).originals[tid] ?:
        ps4Entries.getOrPut(tid) { Entry(tid, name ?: tid, "", ps4VersionXml(tid), ps4 = true) }

    /** Where to look for this game's song, in order: its own entry, then its PS4 version ([ps4Id]), then the PS4 game of
     *  the same name known to have one. A PS5 version often has none, or nobody has found its link. */
    private fun entriesFor(ctx: Context, titleId: String?, name: String?, ps4Id: String?): List<Entry> = listOfNotNull(
        entryFor(ctx, titleId, name),
        ps4Id?.takeIf { it.startsWith("CUSA") }?.let { ps4Entry(ctx, it, name) },
        name?.let(::looseKey)?.takeIf { it.length >= 4 }?.let { ps4Index(ctx).names[it] }?.let { ps4Entry(ctx, it, name) }
    ).distinctBy { it.titleId }

    /** Sony's PS4 update-file address for a title: an HMAC-SHA256 of "np_<title id>" under a key that open PS4 update
     *  checkers have published for years. Served over HTTPS that chains to Sony's root (see [sonyTrust]). */
    private const val PS4_KEY = "AD62E37F905E06BC19593142281C112CEC0E7EC3E97EFDCAEFCDBAAFA6378D84"

    private fun ps4VersionXml(tid: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(unhex(PS4_KEY), "HmacSHA256"))
        val h = mac.doFinal("np_$tid".toByteArray()).joinToString("") { "%02x".format(it) }
        return "https://gs-sec.ww.np.dl.playstation.net/plo/np/$tid/$h/$tid-ver.xml"
    }

    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun sha256(b: ByteArray, len: Int = b.size): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").apply { update(b, 0, len) }.digest()

    // ---------------------------------------------------------------- Sony's TLS (their own root, pinned)

    /** SCEI DNAS Root 05 (SHA-256 51d5a783...c827c): the only root these hosts chain to; Android doesn't carry it. */
    private const val ROOT_DER = "MIID0jCCArqgAwIBAgIBADANBgkqhkiG9w0BAQUFADBUMQswCQYDVQQGEwJKUDEpMCcGA1UEChMgU29ueSBDb21wdXRlciBFbnRlcnRhaW5tZW50IEluYy4xGjAYBgNVBAMTEVNDRUkgRE5BUyBSb290IDA1MB4XDTA0MDcxMjA5MDExOVoXDTM3MTIwNjA5MDExOVowVDELMAkGA1UEBhMCSlAxKTAnBgNVBAoTIFNvbnkgQ29tcHV0ZXIgRW50ZXJ0YWlubWVudCBJbmMuMRowGAYDVQQDExFTQ0VJIEROQVMgUm9vdCAwNTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBANmPeza8PwCqlI7esOGIkoSESnINg72ZD3Ut63jy7SdothPIvGBqVZWYkIpqJYJd1I4Nh//IpXQCQL0PnJLrh9BBeowqMuf5NNq3Us80Ihiu9CvNEAEO18g3OFV1TYdSwQ5zUsk33OUeI7h4aBPDVcZXYeHtdbPLqe4K8igian5prrAD5S6h28t8aAm+qMWRo+bW25B/841XwDGBP7/IxZv8YoiorCo80CVYe6lGoU08eeqQiaHI5zAF281DWZSoVfLjJUEWmEnxqr8aOhszRGePi+Ei7UQjHDuZX9rLhDI1zAND+BA259tn/iwOqVXe20OccJllHJcG4Ecmd98f5qMCAwEAAaOBrjCBqzAdBgNVHQ4EFgQUxlahM1tPzoN3YgVEhm0gV7Wv2twwfAYDVR0jBHUwc4AUxlahM1tPzoN3YgVEhm0gV7Wv2tyhWKRWMFQxCzAJBgNVBAYTAkpQMSkwJwYDVQQKEyBTb255IENvbXB1dGVyIEVudGVydGFpbm1lbnQgSW5jLjEaMBgGA1UEAxMRU0NFSSBETkFTIFJvb3QgMDWCAQAwDAYDVR0TBAUwAwEB/zANBgkqhkiG9w0BAQUFAAOCAQEACZPihjwXA27wJ03tEKcHAeFLi8aBw2ysH4GwuH1dWb3UpuznWOB0iQT1wQocnEFYCJx5XFEnj4aLWpSHLEq/sSO+my+aPoTEsy20ajF+YLYZm0bZxH50CJYhrkET4C2aC0XvhGp9k1JQ1o0W6+cFT5LTlXapsq8Btt31t+XDPX7RqGV4WGekt3hMT7xRc7JWXdAQijIrbYi8mtbM07KEGnPU6IT8C47+0mSurpwLOoWL1tPgo6ePpLNic4quUMgh9RXVjeTyXOMmyYdeUm2gt7qErvQONli+6Epmhm0A2khpIMHSpQjTE8gVrZp42a6+zg1iYy2vFBOmiQ17GRUl0A=="

    private val root: X509Certificate by lazy {
        CertificateFactory.getInstance("X.509").generateCertificate(Base64.decode(ROOT_DER, Base64.NO_WRAP).inputStream()) as X509Certificate
    }

    /** Every certificate in the chain checked against the next, and the last against the pinned root (dates too);
     *  the hostname is still checked by HttpsURLConnection. Stricter than the system store, not looser. */
    private val sonyTrust = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("no client auth")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (chain.isEmpty()) throw CertificateException("empty chain")
            val now = Date()
            for (i in chain.indices) {
                val c = chain[i]
                c.checkValidity(now)
                if (i > 0 && c.basicConstraints < 0) throw CertificateException("an issuer that isn't a CA")
                c.verify(if (i + 1 < chain.size) chain[i + 1].publicKey else root.publicKey)
            }
            val last = chain.last()
            if (!last.encoded.contentEquals(root.encoded) && last.issuerX500Principal != root.subjectX500Principal)
                throw CertificateException("not Sony's root")
        }
        override fun getAcceptedIssuers() = arrayOf(root)
    }
    private val sonySockets: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(sonyTrust), null) }.socketFactory
    }

    /** The PS4 update host's certificate names it only in its subject CN (*.ww.np.dl.playstation.net), with no
     *  subjectAltName, which Android's own check ignores ("Hostname not verified"). The chain is pinned to Sony's root
     *  (sonyTrust), so the CN is matched here: an exact name, or a "*." wildcard covering exactly one label. */
    private val sonyHosts = javax.net.ssl.HostnameVerifier { host, session ->
        HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session) || runCatching {
            val leaf = session.peerCertificates[0] as X509Certificate
            val cn = Regex("(?:^|,)CN=([^,]+)").find(leaf.subjectX500Principal.getName(javax.security.auth.x500.X500Principal.RFC2253))
                ?.groupValues?.get(1)?.lowercase() ?: return@runCatching false
            val h = host.lowercase()
            if (!cn.startsWith("*.")) h == cn
            else h.endsWith(cn.substring(1)) && h.removeSuffix(cn.substring(1)).let { it.isNotEmpty() && '.' !in it }
        }.getOrDefault(false)
    }

    private fun fetch(url: String, from: Long = -1, to: Long = -1): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        if (c is HttpsURLConnection && c.url.host.endsWith(".playstation.net")) { c.sslSocketFactory = sonySockets; c.hostnameVerifier = sonyHosts }
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        if (from >= 0) c.setRequestProperty("Range", "bytes=$from-$to")
        try {
            val code = c.responseCode
            if (code == 404) throw java.io.FileNotFoundException("HTTP 404")
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    // ---------------------------------------------------------------- the chain and the cache

    private val fetchLock = Mutex()

    /** A game's newest version, read from its version file: [ver] names it, [snd0] fetches its music (null: none). */
    private class Source(val ver: String, val snd0: () -> ByteArray?)

    private class Ent(val index: Int, val off: Long, val size: Int, val enc: Boolean)

    /** A CNT container's entry table (big-endian; 32-byte entries), as far as [head] reaches. */
    private fun entries(head: ByteBuffer): Map<Int, Ent> {
        if (head.limit() < 0x20 || head.getInt(0) != 0x7F434E54) throw java.io.IOException("not a CNT container")
        val count = head.getInt(0x10); val table = head.getInt(0x18)
        val ents = HashMap<Int, Ent>()
        for (i in 0 until count) {
            val o = table + i * 32
            if (o < 0 || o + 24 > head.limit()) break
            ents[head.getInt(o)] = Ent(i, head.getInt(o + 16).toLong() and 0xFFFFFFFFL, head.getInt(o + 20), head.getInt(o + 8) and Int.MIN_VALUE != 0)
        }
        return ents
    }

    /** PS5: the game (app_tag, not the add-ons' ac_tag) -> its newest version's metadata container (_sc.pkg) ->
     *  param.json (0x2000), checked to be the game the index says -> snd0 (0x1240), unless absent or encrypted. */
    private fun ps5Source(xml: String, e: Entry): Source {
        val app = Regex("<app_tag[^>]*>(.*?)</app_tag>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
            ?: throw java.io.IOException("no app_tag")
        val pkg = Regex("<package([^>]*)/?>").find(app)?.groupValues?.get(1) ?: throw java.io.IOException("no package")
        val ver = Regex("content_ver=\"([^\"]+)\"").find(pkg)?.groupValues?.get(1) ?: "?"
        return Source(ver) {
            val manifestUrl = Regex("manifest_url=\"([^\"]+)\"").find(pkg)?.groupValues?.get(1) ?: throw java.io.IOException("no manifest")
            val pieces = JSONObject(String(fetch(manifestUrl))).optJSONArray("pieces")
            val sc = (0 until (pieces?.length() ?: 0)).map { pieces!!.getJSONObject(it).optString("url") }.lastOrNull { it.endsWith("_sc.pkg") }
                ?: throw java.io.IOException("no _sc.pkg")
            scSnd0(sc, e)
        }
    }

    /** A _sc.pkg's music: param.json (0x2000) checked to be the game the index says, then snd0 (0x1240), unless
     *  absent or encrypted. Served over HTTPS that chains to Sony's root. */
    private fun scSnd0(sc: String, e: Entry): ByteArray? {
        val ents = entries(ByteBuffer.wrap(fetch(sc, 0, 0xFFFF)).order(ByteOrder.BIG_ENDIAN))
        ents[0x2000]?.let { p ->
            val pj = JSONObject(String(fetch(sc, p.off, p.off + p.size - 1)).trim('\u0000'))
            val tid = pj.optString("titleId").substringBefore('_')
            if (tid.isNotEmpty() && !e.titleId.startsWith(tid)) throw java.io.IOException("container is $tid, not ${e.titleId}")
        }
        val snd = ents[0x1240]
        return if (snd == null || snd.enc) null
        else fetch(sc, snd.off, snd.off + snd.size - 1).also { if (it.size != snd.size) throw java.io.IOException("short read") }
    }

    /**
     * PS4: the newest patch's package. Its host serves plain HTTP only, so nothing read from it is trusted unchecked:
     * the header's SHA-256 must be the digest in the version file (HTTPS, Sony's root), the header names this game,
     * the digest list's SHA-256 must be the one in the header (0x140), and snd0's must be in that list at its entry's
     * place. Only some patches carry an snd0 (checked 2026-12-04: Goose Game, Hollow Knight, Kingdom Hearts III do;
     * GTA V, God of War, Bloodborne don't); the rest stay silent.
     */
    private fun ps4Source(xml: String, e: Entry): Source {
        val pkg = Regex("<package([^>]*)>").find(xml)?.groupValues?.get(1) ?: throw java.io.IOException("no package")
        fun attr(n: String) = Regex("$n=\"([^\"]+)\"").find(pkg)?.groupValues?.get(1)
        val ver = attr("version") ?: "?"
        val digest = attr("digest")?.takeIf { it.length == 64 }?.let(::unhex) ?: throw java.io.IOException("no digest")
        val manifestUrl = attr("manifest_url") ?: throw java.io.IOException("no manifest")
        return Source(ver) {
            val piece = JSONObject(String(fetch(manifestUrl))).optJSONArray("pieces")?.optJSONObject(0)?.optString("url")
                ?.takeIf { it.isNotEmpty() } ?: throw java.io.IOException("no pieces")
            ps4Snd0(piece, digest, e)
        }
    }

    /** A PS4 package's music, every step checked from its header's SHA-256 ([digest]) down (see [ps4Source]). */
    private fun ps4Snd0(piece: String, digest: ByteArray, e: Entry): ByteArray? {
        val raw = fetch(piece, 0, 0xFFFF)
        if (raw.size < 0x1000 || !sha256(raw, 0xFE0).contentEquals(digest)) throw java.io.IOException("header isn't the one Sony lists")
        val cid = String(raw, 0x40, 0x24, Charsets.US_ASCII).trimEnd('\u0000')
        if (!cid.contains(e.titleId)) throw java.io.IOException("package is $cid, not ${e.titleId}")
        val ents = entries(ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN))
        val snd = ents[0x1240]
        if (snd == null || snd.enc) return null
        val dl = ents[0x0001] ?: throw java.io.IOException("no digest list")
        val list = if (dl.off + dl.size <= raw.size) raw.copyOfRange(dl.off.toInt(), (dl.off + dl.size).toInt())
                   else fetch(piece, dl.off, dl.off + dl.size - 1)
        if (!sha256(list).contentEquals(raw.copyOfRange(0x140, 0x160))) throw java.io.IOException("digest list doesn't match")
        val bytes = fetch(piece, snd.off, snd.off + snd.size - 1)
        val at = snd.index * 32
        if (bytes.size != snd.size || at + 32 > list.size || !sha256(bytes).contentEquals(list.copyOfRange(at, at + 32)))
            throw java.io.IOException("music doesn't match its digest")
        return bytes
    }

    /** The game's snd0.at9 on disk (cached per version), or null: no music, or nothing cached and Sony unreachable. */
    private suspend fun musicFile(ctx: Context, e: Entry): File? = fetchLock.withLock { withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "menu_music").apply { mkdirs() }
        val meta = File(dir, "${e.fileId}.json")
        val known = runCatching { JSONObject(meta.readText()) }.getOrNull()
        val cached = known?.optString("file")?.takeIf { it.isNotEmpty() }?.let { File(dir, it) }?.takeIf { it.exists() }
        // checked with Sony in the last day: as it was (a game whose version has no music stays silent)
        if (known != null && System.currentTimeMillis() - known.optLong("checkedAt") < RECHECK_MS)
            return@withContext if (known.optBoolean("none")) null else cached
        // the artwork first: nothing of Sony's fetched while images are loading (at most 5 s; moving on to another tile
        // cancels this wait, so tiles passed over download nothing). One song at a time: fetchLock.
        kotlinx.coroutines.withTimeoutOrNull(5_000) { while (ArtLoads.busy) delay(150) }
        try {
            val src = if (e.versionXml.isEmpty()) Source(e.scVersion.ifEmpty { "fixed" }) {
                if (e.header.isEmpty()) scSnd0(e.scPkg, e) else ps4Snd0(e.scPkg, unhex(e.header), e) } else {
                val xml = try { String(fetch(e.versionXml)) } catch (x: java.io.FileNotFoundException) {
                    // no version file: a PS4 game that never had a patch, so nothing to read music from
                    meta.writeText(JSONObject().put("none", true).put("checkedAt", System.currentTimeMillis()).toString())
                    return@withContext null
                }
                if (e.ps4) ps4Source(xml, e) else ps5Source(xml, e)
            }
            val ver = src.ver
            if (cached != null && known?.optString("version") == ver) {
                meta.writeText(known.put("checkedAt", System.currentTimeMillis()).toString()); return@withContext cached
            }
            val bytes = src.snd0()
            if (bytes == null) {
                meta.writeText(JSONObject().put("none", true).put("version", ver).put("checkedAt", System.currentTimeMillis()).toString())
                return@withContext null
            }
            val name = "${e.fileId}_$ver.at9"
            File(dir, name).writeBytes(bytes)
            if (cached != null && cached.name != name) cached.delete()
            meta.writeText(JSONObject().put("file", name).put("version", ver).put("checkedAt", System.currentTimeMillis()).toString())
            Log.i(TAG, "${e.titleId} ${e.name}: music for $ver, ${bytes.size} bytes")
            File(dir, name)
        } catch (x: Exception) {
            Log.w(TAG, "${e.titleId}: ${x.javaClass.simpleName} ${x.message}")
            // nothing cached: not asked again for 10 minutes (each selection retried the whole chain on a bad network)
            if (cached == null) runCatching {
                meta.writeText(JSONObject().put("none", true).put("checkedAt", System.currentTimeMillis() - RECHECK_MS + 10 * 60_000L).toString())
            }
            cached                                   // offline / Sony down: the last one we had
        }
    } }

    // ---------------------------------------------------------------- how many songs stay on the device

    /** At most as many songs as Home's row has game tiles (set by Home); the least recently played go first. */
    @Volatile private var cacheLimit = 10
    private var pruneJob: Job? = null
    /** the row's size has held for a while: only then is anything deleted (also after a song plays) */
    @Volatile private var settled = false

    /** Pruned only once the row has settled (20 s without a change): on a cold start (every update is one) the row
     *  first holds only the games that load fastest, and pruning to that short list deleted most of the songs before
     *  the console games arrived */
    @Synchronized fun setCacheLimit(ctx: Context, tiles: Int) {
        val n = tiles.coerceAtLeast(1)
        if (n == cacheLimit && settled) return
        cacheLimit = n
        settled = false
        pruneJob?.cancel()
        pruneJob = scope.launch(Dispatchers.IO) {
            delay(20_000)
            settled = true
            prune(ctx.applicationContext)
        }
    }

    private fun prune(ctx: Context) {
        if (!settled) return
        val dir = File(ctx.filesDir, "menu_music")
        val songs = dir.listFiles { f -> f.name.endsWith(".at9") }?.sortedByDescending { it.lastModified() } ?: return
        songs.drop(cacheLimit).forEach { f ->
            val id = f.name.substringBefore('_')
            f.delete(); File(dir, "$id.json").delete()
            Log.i(TAG, "dropped $id's song (keeping $cacheLimit)")
        }
    }

    // ---------------------------------------------------------------- playing

    private var pending: Job? = null
    private var playing: Job? = null
    @Volatile private var playingId: String? = null
    @Volatile private var track: AudioTrack? = null
    /** Counts every request and stop. A song still loading or starting under an older number is dropped: one stopped
     *  while its AudioTrack was being made had nothing to stop yet, and played on. */
    private var ticket = 0
    private val lock = Any()

    /**
     * The selected game on Home's row / the Cloud tab: its music after a moment (fades in to the set volume, loops);
     * another game crossfades; null fades out. Nothing happens for a game without music.
     */
    /** On for now; a Settings switch to come. */
    /** Settings > Home "Game music" (HomeLayout.load / setMenuMusic) */
    @Volatile var enabled = true

    /** who asked last ("home" row / "cloud" tab): leaving one only stops what that one started */
    private var owner = ""

    /** The tab on screen ("home", "cloud", or "" for one without music): only its tiles may start a song. Back from a
     *  cloud stream Home switches tabs, and the Cloud tab, still sliding out, took focus for a moment: its tile started
     *  its song and the tab was gone before it could say it had left, so the song played on across the app. */
    @Volatile private var place: String? = null
    fun setPlace(to: String) {
        if (place == to) return
        place = to
        if (owner != to && (owner == "home" || owner == "cloud")) stop()
    }

    /** [from] left its games: its music fades out, unless another place has asked for its own since. Focus events come
     *  in no set order, so switching tabs had Home's row "leave" after the Cloud tile asked, cancelling the new music. */
    fun leave(ctx: Context, from: String) { if (owner == from) focus(ctx, null, null, from) }

    /** [ps4Id]: the title id of the game's PS4 version, if there is one; its song plays when [titleId] has none. */
    fun focus(ctx: Context, titleId: String?, name: String?, from: String = "", ps4Id: String? = null) {
        if ((titleId != null || name != null) && (from == "home" || from == "cloud") && place != null && place != from) return
        owner = from
        if (!enabled) { stop(); return }
        val app = ctx.applicationContext
        val found = if (titleId == null && name == null) emptyList() else entriesFor(app, titleId, name, ps4Id)
        if (found.any { it.titleId == playingId }) return
        // another game: the song playing fades out now, not once the next one has downloaded and decoded
        val mine = synchronized(lock) { stop(); ticket }
        if (found.isEmpty()) return
        pending = scope.launch {
            delay(400)                                    // only once the selection rests on it
            val (e, f) = found.firstNotNullOfOrNull { c -> musicFile(app, c)?.let { c to it } } ?: return@launch
            // played now: the newest in the cache's order; anything past the limit goes
            withContext(Dispatchers.IO) { f.setLastModified(System.currentTimeMillis()); prune(app) }
            val pcm = withContext(Dispatchers.Default) { Atrac9.decodeFile(f) } ?: return@launch
            synchronized(lock) {
                if (ticket != mine) return@launch
                playingId = e.titleId
                playing = scope.launch(Dispatchers.IO) { play(pcm, mine) }
            }
        }
    }

    /** Fades out and stops (leaving the row, the app going to the background, a stream starting). */
    fun stop() = synchronized(lock) { ticket++; pending?.cancel(); fadeOutCurrent() }

    /** Under [lock]. */
    private fun fadeOutCurrent() {
        playingId = null
        val t = track ?: return
        val job = playing
        track = null; playing = null
        scope.launch {
            for (i in 10 downTo 0) { runCatching { t.setVolume(volume * i / 10f) }; delay(30) }
            job?.cancel()
            runCatching { t.stop(); t.release() }
        }
    }

    private suspend fun play(pcm: Atrac9.Pcm, mine: Int) {
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val chMask = if (pcm.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(pcm.rate, chMask, enc)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(pcm.rate).setChannelMask(chMask).setEncoding(enc).build())
            .setBufferSizeInBytes(maxOf(min, pcm.rate * pcm.channels * 2 / 4))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        // stopped while it was being made: never starts
        val wanted = synchronized(lock) { (ticket == mine).also { if (it) { track = t; fading = true } } }
        if (!wanted) { t.release(); return }
        // (it can be stopped, and released, from here on)
        runCatching { t.setVolume(0f); t.play() }
        val fade = scope.launch {
            try { for (i in 0..20) { if (track === t) runCatching { t.setVolume(volume * i / 20f) }; delay(35) } }
            finally { if (track === t) fading = false }
        }
        val ch = pcm.channels
        val chunk = pcm.rate * ch / 20                        // 50 ms
        // looping: each pass fades out over its last 1.5 s, a short rest, and the next one fades in over 1 s (it cut
        // straight from the song's end to its start). Gains on the samples, so the volume setting is left alone
        val frames = pcm.samples.size / ch
        val outF = minOf(pcm.rate * 3 / 2, frames / 4)
        val inF = minOf(pcm.rate, frames / 4)
        val rest = ShortArray(pcm.rate * 2 / 5 * ch)
        val buf = ShortArray(chunk)
        fun ease(u: Float) = u * u * (3f - 2f * u)
        var pass = 0
        try {
            while (track === t) {
                var off = 0
                while (off < pcm.samples.size && track === t) {
                    val n = minOf(chunk, pcm.samples.size - off)
                    val f0 = off / ch; val f1 = (off + n) / ch
                    val edge = (pass > 0 && f0 < inF) || f1 > frames - outF
                    val w = if (!edge) t.write(pcm.samples, off, n) else {
                        for (k in 0 until n) {
                            val f = (off + k) / ch
                            var g = 1f
                            if (pass > 0 && f < inF) g = ease(f.toFloat() / inF)
                            if (f >= frames - outF) g = minOf(g, ease((frames - f).toFloat() / outF))
                            buf[k] = (pcm.samples[off + k] * g).toInt().toShort()
                        }
                        t.write(buf, 0, n)
                    }
                    if (w < 0) return
                    off += n
                }
                if (track === t && t.write(rest, 0, rest.size) < 0) return
                pass++
            }
        } finally { fade.cancel() }
    }
}
