package com.metallic.chiaki.cloudpadui.ui

import com.metallic.chiaki.common.LogRedact
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import androidx.compose.ui.res.painterResource
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.metallic.chiaki.cloudpadui.data.artUri
import com.metallic.chiaki.cloudpadui.data.stableImageRequest
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/** What is being started. mode: "con" (console connect, light bars) | "remote" | "cloud" (game waiting scene). */
data class LaunchTarget(
    val title: String,
    val mode: String,
    val kind: String,            // console-connect bars: "ps5" | "ps4"
    val artKey: String?,         // astro/cyber/fnaf -> bg/char/logo layers; null -> gradient
    val hue: Long,
    val meta: String,
    val steps: List<String>,
    val standby: Boolean = false,
    val conceptId: Long? = null, // scraped cloud game -> load real bg/char/logo layers for the waiting scene
    val productId: String? = null, // PS Now game (no concept id): its concept is looked up from the store product
    val imageUrl: String? = null, // console-installed game artwork when no layered store art is available
    val imageKey: String? = null  // set when [imageUrl] is the GAMEHUB cover Home is showing (stable Coil key) -> used as the hand-off
)

/** a plain launch's fade from Home's frame to the launch screen (the PS5's) */
private const val CROSSFADE_MS = 300
private const val HANDOFF_MS = 1000L
/** Remote Play quick launch: the scene's light bars, logo and status wait this long after the launch transition starts */
private const val QUICK_HUD_DELAY_MS = 1200L

/** Resolves a launch target's store art and decodes every layer the waiting scene uses. Called by the overlay before
 *  its timeline starts, and ahead of time by Home when a game is focused, so pressing Play finds it all in memory. */
internal suspend fun preloadLaunchAssets(ctx: android.content.Context, target: LaunchTarget): com.metallic.chiaki.cloudpadui.data.GameArt? {
    val t0 = android.os.SystemClock.uptimeMillis()
    // the fallback cover starts downloading alongside the concept lookup below, not after it, in case the game turns
    // out to have no store art
    val fallbackLoad = target.imageUrl?.takeIf { target.imageKey == null }?.let { url ->
        ctx.imageLoader.enqueue(
            ImageRequest.Builder(ctx).data(url)
                .size(1920, 1080)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED).build()
        )
    }
    // PS Now games come without a concept id: the store product's concept (cached after the first lookup)
    val conceptId = target.conceptId ?: target.productId?.takeIf { it.isNotBlank() }?.let { pid ->
        runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.conceptIdForProduct(ctx, pid) }.getOrNull()
    }
    val tConcept = android.os.SystemClock.uptimeMillis()
    val resolvedArt = conceptId?.let { cid ->
        runCatching { com.metallic.chiaki.cloudpadui.data.CloudScrape.fetchArt(ctx, cid) }.getOrNull()
    }
    val tArt = android.os.SystemClock.uptimeMillis()
    val localUrls = target.artKey?.let { key ->
        listOf("cover", "bg", "char", "logo").map { artUri(key, it) }
    }.orEmpty()
    // only what the scene draws: the cover (the master art only when there is no cover), the separate background and
    // character, the logo. The master was fetched every time on top of the cover; full-HD each, on the TV the
    // download and decode of art the scene never showed was most of the wait
    val remoteUrls = listOfNotNull(
        resolvedArt?.coverUrl(1920, 1080) ?: resolvedArt?.masterUrl(1920, 1080),
        resolvedArt?.bg(1920, 1080), resolvedArt?.heroUrl(1200), resolvedArt?.logoUrl(560)
    )
    // the fallback cover is drawn only when the store has no cover or background for the game (GameWaitingScene):
    // otherwise it isn't waited for
    val needFallback = resolvedArt?.let { it.cover ?: it.background } == null
    val consoleStill = if (target.mode == "con") listOf(artUri("astro", "cover")) else emptyList()
    // the character's placement is measured alongside the image preload, not after it: started only once every layer
    // had decoded (up to 8 s), a preload cancelled on the way (focus moved on Home, scene restarted) never started it,
    // and the character fell back to the bottom-edge rule (Sackboy)
    val heroJob = resolvedArt?.heroUrl(1200)?.let { hero ->
        HeroAnchor.measureAsync(ctx, hero, resolvedArt.coverUrl(1920, 1080))
    }
    kotlinx.coroutines.withTimeoutOrNull(8_000) {
        kotlinx.coroutines.coroutineScope {
            (localUrls + remoteUrls + consoleStill).distinct().map { url ->
                async {
                    ctx.imageLoader.execute(
                        ImageRequest.Builder(ctx).data(url)
                            .size(1920, 1080)
                            .memoryCachePolicy(CachePolicy.ENABLED)
                            .diskCachePolicy(CachePolicy.ENABLED).build()
                    )
                }
            }.awaitAll()
            if (needFallback) fallbackLoad?.job?.await()
        }
    }
    // the measuring outlives this wait: on a slow first load it finishes in the background and is cached, so the
    // next launch of the game places the character right
    val tImages = android.os.SystemClock.uptimeMillis()
    heroJob?.let { job -> kotlinx.coroutines.withTimeoutOrNull(4_000) { job.join() } }
    val tEnd = android.os.SystemClock.uptimeMillis()
    android.util.Log.i("LaunchAssets", "'${target.title}': concept ${tConcept - t0} ms, art ${tArt - tConcept} ms, " +
        "images ${tImages - tArt} ms (${remoteUrls.size + localUrls.size}), character ${tEnd - tImages} ms, total ${tEnd - t0} ms")
    return resolvedArt
}

/**
 * Store character cut-outs (HERO_CHARACTER) are often cropped at the bottom: the figure runs into the image's bottom
 * edge (legs / torso cut off), meant to sit on the bottom of the frame. Drawn centred, that cut edge floated mid-screen.
 * A small software decode of the layer tells whether its opaque pixels reach the bottom edge.
 */
internal object HeroAnchor {
    /** Share of the image's height that is empty (transparent) below the figure: 0 = the figure reaches the bottom
     *  edge (cut off there), 0.2 = a fifth of the image is padding under its feet (skate.). Null = not measured. */
    private val gap = mutableStateMapOf<String, Float>()

    /** Where the official cover art has the character, as fractions of the cover: left / top / height, plus the
     *  cut-out's own width / height. The cover (GAMEHUB_COVER_ART) is the reference composite: same scene, character
     *  baked in at the intended spot. The scene uses only where that puts its feet (grounded or in the air). */
    data class Placement(val left: Float, val top: Float, val height: Float, val aspect: Float)
    private val placement = mutableStateMapOf<String, Placement>()
    private val unmatched = mutableStateMapOf<String, Boolean>()

    private const val PREFS = "cloudpad_ui"
    private const val COVER_W = 96          // the cover is matched at this width (16:9 -> 96 x 54)
    private const val MAX_SAMPLES = 350     // opaque cut-out pixels compared per position
    private const val MATCH_MIN_NCC = 0.70f // a real placement correlates 0.74 - 0.94; wrong pairings reach ~0.8 only shrunk small (peak rule)

    fun bottomGap(url: String?): Float? = url?.let { gap[it] }
    fun placement(url: String?): Placement? = url?.let { placement[it] }

    private fun decode(ctx: android.content.Context, result: coil.request.ImageResult): android.graphics.Bitmap? =
        ((result as? coil.request.SuccessResult)?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap

    /** App-lifetime scope: a measurement isn't tied to the launch screen that asked for it. */
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private val running = HashMap<String, kotlinx.coroutines.Job>()

    /** Starts (or joins the already running) measurement of [url]; the caller may stop waiting, the work goes on. */
    fun measureAsync(ctx: android.content.Context, url: String, coverUrl: String?): kotlinx.coroutines.Job {
        running[url]?.takeIf { it.isActive }?.let { return it }
        val app = ctx.applicationContext
        return scope.launch {
            try { measure(app, url, coverUrl) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("HeroAnchor", "measuring failed: $e") }
            finally { running.remove(url); settled[url] = true }
        }.also { running[url] = it }
    }

    /** Measuring of [url] has finished (placed, unmatched, or given up): the character layer waits for this. */
    private val settled = mutableStateMapOf<String, Boolean>()
    fun isSettled(url: String?): Boolean = url != null && settled[url] == true

    private suspend fun measure(ctx: android.content.Context, url: String, coverUrl: String?) {
        if (gap.containsKey(url) && (coverUrl == null || placement.containsKey(url) || unmatched.containsKey(url))) return
        val bmp = decode(ctx, ctx.imageLoader.execute(
            ImageRequest.Builder(ctx).data(url).size(256)
                .allowHardware(false)   // pixels must be readable
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.ENABLED).build()
        )) ?: run { android.util.Log.w("HeroAnchor", "character art didn't decode: ${LogRedact.text(url)}"); return }
        if (!bmp.hasAlpha() || bmp.width < 8 || bmp.height < 8) {
            android.util.Log.w("HeroAnchor", "character art has no transparency (${bmp.width}x${bmp.height}, ${bmp.config}): bottom-edge rule")
            gap[url] = 0f; return
        }
        if (!gap.containsKey(url)) {
            // lowest row that is really the figure: at least 1.5 % of the width (near) opaque - a faint shadow or a
            // few stray pixels don't count
            val line = IntArray(bmp.width)
            val minHits = maxOf(2, bmp.width * 15 / 1000)
            var lowest = -1
            for (y in bmp.height - 1 downTo 0) {
                bmp.getPixels(line, 0, bmp.width, 0, y, bmp.width, 1)
                if (line.count { (it ushr 24) >= 160 } >= minHits) { lowest = y; break }
            }
            val g = if (lowest < 0) 0f else ((bmp.height - 1 - lowest).toFloat() / bmp.height).coerceIn(0f, 0.35f)
            gap[url] = g
            android.util.Log.i("HeroAnchor", "empty below the figure: ${"%.1f".format(g * 100)} % of the image")
        }
        if (coverUrl == null || placement.containsKey(url) || unmatched.containsKey(url)) return

        // the result is kept per game: the matching runs once
        val prefs = ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val key = "hero_place6:" + url.hashCode()   // v6: placement on the cover again (only its feet height is used)
        prefs.getString(key, null)?.let { saved ->
            if (saved == "none") { unmatched[url] = true; return }
            val v = saved.split(',').mapNotNull { it.toFloatOrNull() }
            if (v.size == 4) { placement[url] = Placement(v[0], v[1], v[2], v[3]); return }
        }
        val cover = decode(ctx, ctx.imageLoader.execute(
            ImageRequest.Builder(ctx).data(coverUrl).size(COVER_W, COVER_W * 9 / 16)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.ENABLED).build()
        )) ?: run { android.util.Log.w("HeroAnchor", "cover didn't decode: $coverUrl"); return }
        val startedMs = android.os.SystemClock.uptimeMillis()
        // only where the cover has the character's feet is used (grounded or in the air), not its size or spot
        val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { matchOnCover(cover, bmp) }
        android.util.Log.i("HeroAnchor", "cover match took ${android.os.SystemClock.uptimeMillis() - startedMs} ms")
        if (found != null) {
            placement[url] = found
            prefs.edit().putString(key, "${found.left},${found.top},${found.height},${found.aspect}").apply()
        } else {
            unmatched[url] = true
            prefs.edit().putString(key, "none").apply()
        }
    }

    private fun luma(c: Int): Int = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8

    /**
     * Masked multi-scale template match of the cut-out against the small cover: at each height from 40 to 130 % of
     * the cover, up to [MAX_SAMPLES] opaque cut-out pixels are compared with the cover at every position (the
     * character may hang off the cover's edges), scored by normalised cross-correlation - the brightness *pattern*
     * lining up, whatever the overall brightness / contrast (the TV's decode is a little brighter and softer than the
     * art the old fixed error limit was tuned on: real matches scored 20.9 / 22.4 against a limit of 18, so every
     * game fell back to the bottom rule).
     * A real placement peaks at the character's true size (60 % of the cover's height or more): accepted when that
     * peak correlates at least [MATCH_MIN_NCC] and beats the smallest size. A wrong pairing is at its best when shrunk
     * to the smallest size, where a small template fits almost anything. Null = no trustworthy match (bottom rule).
     */
    private fun matchOnCover(cover: android.graphics.Bitmap, hero: android.graphics.Bitmap): Placement? {
        val cw = cover.width
        val ch = cover.height
        if (cw < 32 || ch < 18) return null
        val cp = IntArray(cw * ch).also { cover.getPixels(it, 0, cw, 0, 0, cw, ch) }
        val cl = IntArray(cw * ch) { luma(cp[it]) }
        val aspect = hero.width.toFloat() / hero.height
        var bestNcc = -2f
        var smallestNcc = -2f
        var bestX = 0
        var bestY = 0
        var bestH = 0
        for (pct in 40..130 step 10) {
            val ht = (ch * pct / 100).coerceAtLeast(8)
            val wt = kotlin.math.max(4, (ht * aspect).toInt())
            val scaled = android.graphics.Bitmap.createScaledBitmap(hero, wt, ht, true)
            val tp = IntArray(wt * ht).also { scaled.getPixels(it, 0, wt, 0, 0, wt, ht) }
            if (scaled !== hero) scaled.recycle()
            var opaque = 0
            for (p in tp) if ((p ushr 24) >= 200) opaque++
            if (opaque < 30) continue
            val step = kotlin.math.max(1, opaque / MAX_SAMPLES)
            val sx = IntArray(opaque / step + 1)
            val sy = IntArray(sx.size)
            val sl = IntArray(sx.size)
            var k = 0
            var seen = 0
            for (i in tp.indices) {
                if ((tp[i] ushr 24) < 200) continue
                if (seen++ % step != 0 || k >= sx.size) continue
                sx[k] = i % wt; sy[k] = i / wt; sl[k] = luma(tp[i]); k++
            }
            val minInside = (k * 0.6f).toInt().coerceAtLeast(1)
            var scaleBest = -2f
            var scaleX = 0
            var scaleY = 0
            for (y in -ht / 3..ch - ht / 3) {
                for (x in -wt / 3..cw - wt * 2 / 3) {
                    var n = 0
                    var sc = 0L; var scc = 0L; var sct = 0L; var st = 0L; var stt = 0L
                    for (q in 0 until k) {
                        val px = x + sx[q]
                        val py = y + sy[q]
                        if (px < 0 || px >= cw || py < 0 || py >= ch) continue
                        val c = cl[py * cw + px]
                        val t = sl[q]
                        n++; sc += c; scc += c * c; sct += c * t; st += t; stt += t * t
                    }
                    if (n < minInside) continue
                    val mc = sc.toFloat() / n
                    val mt = st.toFloat() / n
                    val vc = scc.toFloat() / n - mc * mc
                    val vt = stt.toFloat() / n - mt * mt
                    if (vc < 1f || vt < 1f) continue
                    val ncc = (sct.toFloat() / n - mc * mt) / kotlin.math.sqrt(vc * vt)
                    if (ncc > scaleBest) { scaleBest = ncc; scaleX = x; scaleY = y }
                }
            }
            if (pct == 40) smallestNcc = scaleBest
            if (pct >= 60 && scaleBest > bestNcc) { bestNcc = scaleBest; bestX = scaleX; bestY = scaleY; bestH = ht }
        }
        // a strong fit, or a clear peak over the smallest size: the TV scored real matches 0.737 / 0.745 with the
        // smallest size at 0.44 / 0.50, while a wrong pairing never rises above its smallest size by that much
        val ok = (bestNcc >= 0.85f && bestNcc > smallestNcc + 0.02f) ||
            (bestNcc >= MATCH_MIN_NCC && bestNcc >= smallestNcc + 0.12f)
        android.util.Log.i("HeroAnchor", "cover match: correlation ${"%.3f".format(bestNcc)} at ${bestH * 100 / ch} % " +
            "(smallest size ${"%.3f".format(smallestNcc)}) -> " +
            if (ok) "placed like the cover (top ${bestY * 100 / ch} %, height ${bestH * 100 / ch} %)" else "no match, bottom-edge rule")
        return if (ok) Placement(bestX.toFloat() / cw, bestY.toFloat() / ch, bestH.toFloat() / ch, aspect) else null
    }
}

/** charPos = [left%, top%, height%] of the right-anchored square char panel (from the mockup's hubFor). */
private fun charPos(artKey: String?): FloatArray? = when (artKey) {
    "astro" -> floatArrayOf(35f, 10f, 80f)
    "cyber" -> floatArrayOf(41.6f, 2.2f, 100f)
    "fnaf" -> floatArrayOf(30f, 11f, 88f)
    else -> null
}

@Composable
fun LaunchOverlay(
    target: LaunchTarget,
    onClose: () -> Unit,
    onReady: () -> Unit = {},
    /** null keeps the self-timed preview behaviour; false/true follows a real stream session. */
    connectionReady: Boolean? = null,
    /** Standby console: false while it is still waking (light bar stays blue on "Waking…"); null = self-timed. */
    consoleAwake: Boolean? = null,
    /** Live status (cloud allocation / queue position / failure) shown in place of the step label. */
    statusText: String? = null,
    /** Continue a scene another screen already played (Home -> stream hand-off): no entrance, already at the last step. */
    resumeAtEnd: Boolean = false,
    /** Real Remote Play session: 0 = finding / waking the console, 1 = negotiating. Drives the bar and step label. */
    consolePhase: Int = 0,
    /** false once a cloud launch's server is allocated and the stream is starting: Cancel fades out, Back is ignored */
    cancellable: Boolean = true,
    /** Back outside the scene (the screen's back gesture): the same as pressing Cancel here */
    cancelRequested: Boolean = false,
    /** A cloud launch from the library, where there is no Home frame to hand off from: the background is there from the
     *  first frame, so the window fading in over the library shows it instead of black, and the rest of the scene (zoom,
     *  character, logo, bar) then plays as it does from Home */
    startVisible: Boolean = false,
    /** A fresh cloud launch (null: anything else): the buddy and the cloud play out the server's wait beside plain status
     *  words ([CloudConnectLane]); true once it has failed, [statusText] then being the failure's message */
    cloudFailed: Boolean? = null,
    /** Home's last frame and the game tile it was launched from: the scene appears with the PS5's launch transition
     *  (spreading out of the tile, [ps5LaunchRipple]) instead of the window's plain fade */
    launchFrom: LaunchOrigin.From? = null,
    /** Cancel / Back close the screen at once and its window fades out with the scene still on it, onto Home (the
     *  stream screen on a phone / tablet). Fading the scene first showed the empty black stream screen under it, then
     *  the window's close animation moved that black window (its top edge showed). Off: the scene fades itself (Home's
     *  preview, which sits over Home; a TV, which closes with no window animation) */
    windowFadesOut: Boolean = false
) {
    // the PS5 launch transition: 0 -> 1 over 2.1 s (the PS5's 1.4 felt too quick), linear (its radius curve does the easing)
    // ...or, where it doesn't play (a plain Remote Play connect, Android 12 and older), the PS5's CrossFade: the scene
    // fades in over Home's frame, [CROSSFADE_MS], 1 - (1 - t)^2
    // ...or Debug "Preview: launch ripple via OpenGL": the same ripple on a GL surface over the scene ([GlLaunchRipple],
    // how Android 11 / 12 can run it), from Home's frame to a still of the scene's first frame
    val glOn = launchFrom != null && launchFrom.ripple && com.metallic.chiaki.cloudpadui.data.DebugFlags.glLaunchRipple
    val rippleOn = launchFrom != null && launchFrom.ripple && Ps5LaunchRipple.supported && !glOn
    val fadeFrom = if (launchFrom != null && !rippleOn && !glOn) launchFrom else null
    val rippleT = remember { Animatable(if (launchFrom != null && !glOn) 0f else 1f) }
    /** when the transition actually started (uptime ms; 0 = not yet) */
    var rippleStartAt by remember { mutableLongStateOf(0L) }
    val fadeHome = remember(fadeFrom) { fadeFrom?.home?.asImageBitmap() }
    // the GL ripple: Home's frame covers the scene until the GL surface plays; the scene is recorded once (a Picture,
    // so its hardware bitmaps come along) when its pictures are decoded, and its entrance (HUD) waits for the end
    val glHome = remember(launchFrom) { if (glOn) launchFrom?.home?.asImageBitmap() else null }
    val glPicture = remember { if (glOn) android.graphics.Picture() else null }
    val glCap = remember { object { var want = false; var recorded = false } }
    var glScene by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var glDone by remember { mutableStateOf(!glOn) }
    val awake by rememberUpdatedState(consoleAwake)
    val phaseNow by rememberUpdatedState(consolePhase)
    val connectedNow by rememberUpdatedState(connectionReady)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    // Resolve and decode every image before the timeline starts. This prevents
    // first-use network/decode work from stealing frames from the blade/wipe animation.
    // Home already resolved and decoded this art before it started the cloud allocation. StreamActivity
    // is a second Activity/Compose tree, so seed its first frame from the process cache; starting at null
    // visibly rebuilt the entire waiting scene at the exact moment the stream became available.
    val cachedArt = remember(target.conceptId) {
        target.conceptId?.let(com.metallic.chiaki.cloudpadui.data.CloudScrape::peekArt)
    }
    var cloudArt by remember(target.conceptId) {
        mutableStateOf<com.metallic.chiaki.cloudpadui.data.GameArt?>(cachedArt)
    }
    var assetsReady by remember(target) { mutableStateOf(resumeAtEnd || startVisible) }
    LaunchedEffect(target) {
        preloadLaunchAssets(ctx, target)?.let { cloudArt = it }
        assetsReady = true
    }
    // the transition starts on a quiet main thread: the scene's pictures decoded (at most 350 ms) and its first frames
    // drawn. It started with the screen, while those were still being decoded and built, so its first frames came late
    // and it jumped ahead at the start (from Home's row the game's art often isn't decoded yet). Home's frame covers
    // the scene until then, so the wait doesn't show
    LaunchedEffect(launchFrom) {
        if (launchFrom == null || glOn) return@LaunchedEffect
        kotlinx.coroutines.withTimeoutOrNull(350) { snapshotFlow { assetsReady }.first { it } }
        repeat(2) { androidx.compose.runtime.withFrameNanos { } }
        rippleStartAt = android.os.SystemClock.uptimeMillis()
        rippleT.animateTo(1f, tween(if (rippleOn) Ps5LaunchRipple.DURATION_MS else CROSSFADE_MS, easing = LinearEasing))
    }
    LaunchedEffect(glOn) {
        if (!glOn || glPicture == null) return@LaunchedEffect
        // never stuck behind Home's frame: whatever happens, the scene shows after 5 s
        launch { kotlinx.coroutines.delay(5_000); glDone = true }
        kotlinx.coroutines.withTimeoutOrNull(1_200) { snapshotFlow { assetsReady }.first { it } }
        repeat(3) { androidx.compose.runtime.withFrameNanos { } }   // the decoded pictures drawn
        glCap.want = true
        repeat(2) { androidx.compose.runtime.withFrameNanos { } }
        val still = if (!glCap.recorded) null else runCatching {
            val hw = android.graphics.Bitmap.createBitmap(glPicture)
            val sw = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false); hw.recycle()
            android.graphics.Bitmap.createScaledBitmap(sw, maxOf(1, sw.width / 2), maxOf(1, sw.height / 2), true).also { if (it !== sw) sw.recycle() }
        }.onFailure { android.util.Log.w("LaunchRipple", "scene still: ${it.message}") }.getOrNull()
        if (still == null) glDone = true else glScene = still
    }

    // Hand-off: the GAMEHUB cover Home was showing (already decoded) holds for >= HANDOFF_MS while the waiting
    // scene's layers finish decoding, then crossfades into the scene. Without a cover, Home itself holds instead.
    val handoff = !resumeAtEnd && target.mode != "con" && target.artKey == null && target.imageKey != null && target.imageUrl != null
    val startMs = remember { android.os.SystemClock.uptimeMillis() }

    // staggered entrance starts only after images are decoded (and the cover has had its moment)
    // resumed: start mounted, so every entrance animation begins at its end state (no fade / slide-in)
    var mounted by remember { mutableStateOf(resumeAtEnd) }
    LaunchedEffect(assetsReady) {
        if (!assetsReady) return@LaunchedEffect
        if (handoff) kotlinx.coroutines.delay((HANDOFF_MS - (android.os.SystemClock.uptimeMillis() - startMs)).coerceAtLeast(0))
        // a Remote Play quick launch under the launch transition: the art gets its moment before the light bars, logo
        // and status come in (they started while it was still spreading)
        if (rippleOn && target.mode == "con") {
            snapshotFlow { rippleStartAt }.first { it > 0L }
            kotlinx.coroutines.delay((QUICK_HUD_DELAY_MS - (android.os.SystemClock.uptimeMillis() - rippleStartAt)).coerceAtLeast(0))
        }
        // the GL ripple plays from a still of the scene: its entrance comes after
        if (glOn) snapshotFlow { glDone }.first { it }
        mounted = true
    }

    // progress bar + stepped status
    // the stream's copy of a cloud launch starts where Home's bar was drawn (seeded at 0.92 it surged up to it, then sat)
    var barFrac by remember { mutableFloatStateOf(if (resumeAtEnd) LaunchBarHandoff.recentFill() ?: 0.92f else 0f) }
    var stepIdx by remember { mutableIntStateOf(if (resumeAtEnd) target.steps.lastIndex else 0) }
    var ready by remember { mutableStateOf(false) }
    // light-bar colour state (mockup): rest(orange) -> wake(blue) -> on(white); ready consoles are on
    var ledState by remember { mutableIntStateOf(if (target.standby) 0 else 2) }
    // stream reveal (the "connection succeeded" finish)
    val reveal = remember { Animatable(0f) }
    var revealing by remember { mutableStateOf(false) }
    var barRect by remember { mutableStateOf<Rect?>(null) }
    var handedOff by remember { mutableStateOf(false) }
    var timelineComplete by remember { mutableStateOf(resumeAtEnd) }
    // fade the whole overlay out on Back, revealing the home screen beneath (transition back from streaming)
    var exiting by remember { mutableStateOf(false) }
    LaunchedEffect(cancelRequested) { if (cancelRequested && cancellable) exiting = true }
    val exitA by animateFloatAsState(if (exiting && !windowFadesOut) 0f else 1f, tween(280),
        finishedListener = { if (exiting && !windowFadesOut) onClose() }, label = "exit")
    LaunchedEffect(exiting) { if (exiting && windowFadesOut) onClose() }
    // Game launches: Home stays on screen until the waiting scene's art is decoded (normally instant — Home
    // preloads the focused game's layers), then the scene fades in over it. No stand-in image in between.
    var entered by remember { mutableStateOf(target.mode == "con" || handoff || resumeAtEnd || startVisible) }
    LaunchedEffect(assetsReady) {
        if (entered) return@LaunchedEffect
        if (!assetsReady) { kotlinx.coroutines.delay(1200); entered = true } else entered = true
    }
    val enterA by animateFloatAsState(if (entered) 1f else 0f, tween(280), label = "enter")

    // Cloud allocation: the bar follows the real phase (Sony's "Step N of 10", then the queue position) instead of
    // the timeline's fixed 34 / 67 / 92 % - it used to sit at 92 % while the server was still being allocated.
    // Within a phase it creeps toward the phase's ceiling, never past it; once the server is ready the timeline's
    // values (92 % -> 100 % at the reveal) apply again.
    // only Home's allocation phase: the stream's own overlay continues a finished scene (resumeAtEnd, no status
    // text) and capping it there sent the bar back to the start before it jumped to the end
    val waitingOnCloud = target.mode == "cloud" && connectionReady == false && !resumeAtEnd
    val queueStart = remember { intArrayOf(0) }
    // the ceiling only rises: a status the table doesn't know ("Starting stream…" was one) fell back to 5 % and the
    // creep clamp pulled the bar back toward the start right as the stream began
    val capSeen = remember { floatArrayOf(0f) }
    val cloudCap = remember(statusText, waitingOnCloud) {
        if (waitingOnCloud) maxOf(capSeen[0], cloudProgressCap(statusText, queueStart)).also { capSeen[0] = it } else 1f
    }
    val capNow by rememberUpdatedState(cloudCap)
    // never backwards: the fixed timeline steps below must not undo the creep either
    fun bar(value: Float) { barFrac = maxOf(barFrac, minOf(value, capNow)) }
    LaunchedEffect(waitingOnCloud, cloudCap) {
        if (!waitingOnCloud) return@LaunchedEffect
        while (true) {
            // creep: close 4 % of the gap to the ceiling every 200 ms (slows down as it nears it)
            barFrac = maxOf(barFrac, (barFrac + (capNow - barFrac) * 0.04f).coerceAtMost(capNow))
            kotlinx.coroutines.delay(200)
        }
    }
    // the stream's copy of a cloud launch, while its video connects: keep creeping toward 97 % instead of sitting
    // still until the reveal fills it
    LaunchedEffect(resumeAtEnd, connectionReady) {
        if (!resumeAtEnd || connectionReady != false) return@LaunchedEffect
        while (true) {
            barFrac = maxOf(barFrac, barFrac + (0.97f - barFrac) * 0.03f)
            kotlinx.coroutines.delay(200)
        }
    }

    // Real Remote Play session: the bar and step follow the connection itself (waking -> negotiating -> connected)
    // instead of a fixed ~3.7 s timeline that made a fast console wait and parked a slow one at a fake 92 %.
    // Within a phase the bar eases toward that phase's ceiling; Connected fills it and the bars open right away.
    val liveConsole = target.mode == "con" && connectionReady != null && !resumeAtEnd
    LaunchedEffect(mounted, liveConsole) {
        if (!mounted || !liveConsole) return@LaunchedEffect
        // the scene's entrance (light bars fading in) plays out before the reveal may start
        launch { kotlinx.coroutines.delay(700); timelineComplete = true }
        while (true) {
            val connected = connectedNow == true
            val waking = target.standby && awake == false
            if (target.standby) ledState = if (waking) 1 else 2
            stepIdx = when { connected -> 2; phaseNow >= 1 -> 1; else -> 0 }
            val ceiling = when { connected -> 1f; phaseNow >= 1 -> 0.85f; waking -> 0.30f; else -> 0.40f }
            barFrac = if (connected) 1f else (barFrac + (ceiling - barFrac) * 0.06f).coerceAtMost(ceiling)
            if (connected) break
            kotlinx.coroutines.delay(150)
        }
    }

    LaunchedEffect(mounted) {
        if (!mounted || resumeAtEnd || liveConsole) return@LaunchedEffect
        kotlinx.coroutines.delay(900); bar(0.34f); if (target.standby) ledState = 1
        // a standby console wakes (blue) then turns on (white) while still connecting, before the bars merge.
        // A real wake holds blue on "Waking…" until the console actually answers, however long that takes.
        val realWake = target.standby && awake == false
        if (realWake) snapshotFlow { awake }.first { it != false }
        kotlinx.coroutines.delay(if (realWake) 500 else 1350); stepIdx = 1; bar(0.67f); if (target.standby) ledState = 2
        kotlinx.coroutines.delay(1450); stepIdx = 2; bar(0.92f)
        timelineComplete = true
    }

    // The real console flow waits here until StreamActivity reports StreamStateConnected. This
    // makes the animation a truthful waiting screen: its second blade split reveals actual video.
    LaunchedEffect(timelineComplete, connectionReady) {
        if (!timelineComplete || connectionReady == false || handedOff) return@LaunchedEffect
        fun walking() = android.os.SystemClock.uptimeMillis() < QueueWalk.holdUntil
        // the cloud server is ready: the step the timeline capped at is reached now (a walk to the door still ahead:
        // the bar fills along with it instead, below)
        if (target.mode == "cloud" && !walking()) barFrac = maxOf(barFrac, 0.92f)
        // a real console is already connected here: no extra hold before the bars open
        kotlinx.coroutines.delay(if (liveConsole) 120 else 380)
        ready = true
        // after a queue / the connect lane: you walk through the door first (QueueLane, CloudConnectLane) and the bar
        // fills as you go, full as the door shuts (it filled at once and sat full while the buddy was still far off).
        // The walk's end can move (a placeholder until the walk starts): never backwards, it just goes on from here.
        // The lane starts the walk a moment after it sees the server ready: without waiting for that the bar filled at
        // once and the blade opened while he was still on his way
        if (target.mode == "cloud") {
            val askedAt = android.os.SystemClock.uptimeMillis()
            while (!walking() && android.os.SystemClock.uptimeMillis() - askedAt < 700) kotlinx.coroutines.delay(16)
        }
        if (walking()) {
            val t0 = android.os.SystemClock.uptimeMillis(); val from = barFrac
            while (walking()) {
                val now = android.os.SystemClock.uptimeMillis()
                val p = ((now - t0).toFloat() / (QueueWalk.holdUntil - t0).coerceAtLeast(1L)).coerceIn(0f, 1f)
                barFrac = maxOf(barFrac, from + (1f - from) * p)
                kotlinx.coroutines.delay(16)
            }
        }
        barFrac = 1f
        kotlinx.coroutines.delay(if (liveConsole) 280 else 600)
        // the door shuts behind him before the stream opens (the walk's end can have moved on while the bar finished)
        while (walking()) kotlinx.coroutines.delay(16)
        // a Remote Play console that answers fast: the bars finish building from their symbols first
        while (android.os.SystemClock.uptimeMillis() < ConnectBuild.holdUntil) kotlinx.coroutines.delay(16)
        ledState = 2
        revealing = true
        reveal.animateTo(1f, tween(1700, easing = LinearEasing))
        if (!handedOff) {
            handedOff = true
            onReady()
        }
    }

    val ledColor by androidx.compose.animation.animateColorAsState(
        when (ledState) { 0 -> Color(0xFFFF8A2A); 1 -> Color(0xFF3D86FF); else -> Color(0xFFEEF4FF) },
        tween(if (revealing) 0 else 900), label = "led"
    )

    // the still that stands in for the live stream
    val streamKey = if (target.mode == "con") "astro" else target.artKey
    // cloudArt was resolved and decoded before the timeline began.
    // The reveal is a finished reference frame: prefer complete cover/master art.
    // The separate background plate is only a final fallback here.
    val streamUrl = if (streamKey != null) artUri(streamKey, "cover")
        else cloudArt?.coverUrl(1920, 1080)
            ?: cloudArt?.masterUrl(1920, 1080)
            ?: cloudArt?.bg(1920, 1080)
            ?: target.imageUrl

    // Real console session (StreamActivity): the blades open onto the live video underneath this overlay,
    // so the console scene paints its own backdrop and leaves the opening gap transparent.
    val liveCon = connectionReady != null && target.mode == "con"
    // Real game session (cloud): same idea, the wipe uncovers the live video instead of a still
    val liveGame = connectionReady != null && target.mode != "con"

    Box(
        Modifier
            .fillMaxSize()
            .ps5LaunchRipple(if (rippleOn) launchFrom else null) { rippleT.value }
            // the fade: Home's frame under the scene while the scene fades in over it
            .then(if (fadeHome != null) Modifier.drawBehind {
                if (rippleT.value < 1f) drawImage(fadeHome, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
            } else Modifier)
            .graphicsLayer {
                val u = 1f - rippleT.value
                alpha = exitA * enterA * (if (fadeHome != null) 1f - u * u else 1f)
            }
            .then(if (liveCon || (liveGame && revealing)) Modifier else Modifier.background(Color.Black))
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyUp && (e.key == Key.Back || e.key == Key.Escape)) {
                    if (!exiting && cancellable) exiting = true; true
                } else false
            }
    ) {
        // preload the stream still from the first frame so the reveal has it decoded and ready (no late
        // pop-in a second after the bars open). Invisible; it only warms Coil's memory cache. A live session reveals
        // the real video instead, so there it isn't decoded at all.
        if (streamUrl != null && !liveCon && !liveGame) LaunchImage(
            model = streamUrl, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0f }
        )

        // read inside ConsoleConnectScene, so only that scene recomposes per frame of the console reveal (not the overlay)
        val conReveal = { if (revealing && target.mode == "con") reveal.value else 0f }
        // live game reveal: everything below the rising wipe line is cut away, uncovering the stream underneath
        Box(Modifier.fillMaxSize().then(if (glPicture != null && glScene == null) Modifier.drawWithContent {
            // the GL ripple's still: this frame recorded into a Picture as well as drawn
            if (!glCap.want || glCap.recorded) { drawContent(); return@drawWithContent }
            val prev = drawContext.canvas
            drawContext.canvas = androidx.compose.ui.graphics.Canvas(glPicture.beginRecording(size.width.toInt(), size.height.toInt()))
            try { drawContent() } finally { glPicture.endRecording(); drawContext.canvas = prev }
            glCap.recorded = true
            drawIntoCanvas { it.nativeCanvas.drawPicture(glPicture) }
        } else Modifier).drawWithContent {
            val p = reveal.value
            if (liveGame && revealing && p >= 0.42f)
                clipRect(0f, 0f, size.width, cloudWipeY(p, size.height, barRect?.center?.y ?: size.height * 0.9f)) { this@drawWithContent.drawContent() }
            else drawContent()
        }) {
            // under the launch transition the backdrop is simply there: the transition is its entrance
            if (target.mode == "con") ConsoleConnectScene(target, mounted, ledColor, conReveal, live = liveCon,
                art = if (target.conceptId != null) cloudArt?.let { it.coverUrl(1920, 1080) ?: it.bg(1920, 1080) } else null,
                artAtOnce = launchFrom != null)
            else GameWaitingScene(target, mounted, cloudArt, artAtOnce = startVisible || launchFrom != null, bgStill = launchFrom != null)

            // shared bottom-left UI: logo + status + progress bar + meta (fades out as the stream opens)
            LaunchUi(target, mounted, barFrac, stepIdx, ready,
                uiFade = { (1f - (if (revealing) reveal.value else 0f) * 2.2f).coerceIn(0f, 1f) },
                onBarPositioned = { barRect = it }, logoUrl = cloudArt?.logoUrl(560), statusText = statusText,
                continueBar = resumeAtEnd, cloudFailed = cloudFailed)
        }

        // hand-off cover (GAMEHUB art, same frame Home showed): Home's veils lift while it holds, then it
        // scales up and fades into the waiting scene once that is mounted
        if (handoff) {
            val coverA by animateFloatAsState(if (mounted) 0f else 1f, tween(520, 60), label = "coverA")
            val coverScale by animateFloatAsState(if (mounted) 1.10f else 1.06f, tween(900, 60, easing = FastOutSlowInEasing), label = "coverS")
            var lift by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { lift = true }
            val veilA by animateFloatAsState(if (lift) 0f else 1f, tween(700, 120), label = "veil")
            // ModulateAlpha: each layer fades on its own instead of the group being rendered offscreen first (one
            // full-screen pass less per frame on the TV while the cover fades)
            if (coverA > 0.01f) Box(Modifier.fillMaxSize().graphicsLayer { alpha = coverA; compositingStrategy = CompositingStrategy.ModulateAlpha }) {
                LaunchImage(
                    model = stableImageRequest(ctx, target.imageUrl!!, target.imageKey!!, 1920, 1080),
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = coverScale; scaleY = coverScale }
                )
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = veilA; compositingStrategy = CompositingStrategy.ModulateAlpha }.background(Brush.horizontalGradient(0f to Color(0xD90A0E18), 0.44f to Color(0x2E0A0E18), 0.7f to Color(0x000A0E18))))
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = veilA; compositingStrategy = CompositingStrategy.ModulateAlpha }.background(Brush.verticalGradient(0f to Color(0x000A0E18), 0.52f to Color(0x000A0E18), 1f to Color(0xC20A0E18))))
            }
        }

        // the GL ripple over everything: Home's frame until it plays, then the GL surface from that frame to the scene
        if (glOn && !glDone) {
            glHome?.let { h ->
                Box(Modifier.fillMaxSize().drawBehind { drawImage(h, dstSize = IntSize(size.width.toInt(), size.height.toInt())) })
            }
            val still = glScene
            if (still != null && launchFrom != null) androidx.compose.ui.viewinterop.AndroidView(
                factory = { c -> GlLaunchRipple.View(c, launchFrom.home, still, launchFrom.center, Ps5LaunchRipple.DURATION_MS,
                    onFirstFrame = {}, onDone = { glDone = true }) },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Cancel, bottom-right, centred on the loading bar's line (it sat on the screen's bottom edge, below the bar)
        // a cloud launch whose server is allocated can no longer be cancelled: the hint fades out as the stream starts
        val cancelA by animateFloatAsState(if (mounted && cancellable) 1f else 0f,
            if (cancellable) tween(300, 1100) else tween(300), label = "cancel")
        Row(
            Modifier.align(Alignment.TopEnd)
                // 48 dp tall with its 8 dp touch margin; the bar's place is read while placing, before it's known the
                // button is still faded out
                .offset { androidx.compose.ui.unit.IntOffset(0, ((barRect?.center?.y ?: 0f) - 24.dp.toPx()).roundToInt()) }
                .padding(end = 36.dp)
                // tappable on a touchscreen too (tablet: no Circle button)
                .tap { if (!exiting && cancellable) exiting = true }
                .graphicsLayer {
                    // fades out over the first 260 ms of the stream reveal (mockup: lxCancel 1 -> 0, 260 ms)
                    val gone = if (revealing) (reveal.value * 1700f / 260f).coerceIn(0f, 1f) else 0f
                    alpha = if (barRect == null) 0f else cancelA * (1f - gone)
                }
                .padding(8.dp).height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // the button glyph, dark, on an off-white disc at 75% (solid white stood out too much, 14% hardly showed)
            Box(
                Modifier.size(28.dp).clip(RoundedCornerShape(50)).background(Color(0xBFECECEF)),
                contentAlignment = Alignment.Center
            ) { Icon(painterResource(Ic.psCircle), null, Modifier.size(15.dp), tint = Color(0xFF111214)) }
            Text("Cancel", fontSize = 14.sp, color = Color(0xE6FFFFFF))
        }

        // stream reveal for GAME launches (cloud/remote): a glowing white line extends, drops to the
        // bottom, then rides up wiping the stream in behind it (mockup openStreamCloud). Console reveal
        // is handled inside ConsoleConnectScene.
        if (revealing && target.mode != "con") {
            // Everything per frame happens at draw time: reveal.value is read only inside draw / graphicsLayer lambdas,
            // with the screen size measured once. It used to be read here in composition (in a BoxWithConstraints),
            // so every frame of the 1.7 s reveal re-ran layout for the whole overlay and the blade stuttered on the TV.
            var screen by remember { mutableStateOf(IntSize.Zero) }
            val defaultBarLeftPx = with(LocalDensity.current) { 44.dp.toPx() }
            fun blade(p: Float): BladePose {
                val wPx = screen.width.toFloat().coerceAtLeast(1f)
                val hPx = screen.height.toFloat()
                val br = barRect
                // the line starts exactly on the measured progress bar, else a sensible default
                return cloudBladePose(p, wPx, hPx,
                    bx = br?.left ?: defaultBarLeftPx, by = br?.center?.y ?: (hPx * 0.9f), bw = br?.width ?: (wPx * 0.42f))
            }
            Box(Modifier.fillMaxSize().onSizeChanged { screen = it }) {
                // stream revealed below the line during the ride-up (edge locked to the line). A live session
                // shows the real video there instead (the scene above is clipped away)
                if (!liveGame) {
                    Box(Modifier.fillMaxSize().drawWithContent {
                        val p = reveal.value
                        if (p >= 0.42f) clipRect(0f, blade(p).ty, size.width, size.height) { this@drawWithContent.drawContent() }
                    }) {
                        if (streamUrl != null) LaunchImage(streamUrl, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        else Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(target.hue), Color(0xFF07080B)))))
                    }
                }
                // the wipe line: fixed full-width element, driven purely by graphicsLayer transforms (no
                // per-frame layout or composition) so it stays smooth/composited like the mockup's .lx-wipe
                val glowH = 56.dp
                Box(
                    Modifier.fillMaxWidth().height(glowH).graphicsLayer {
                        val p = reveal.value
                        val pose = blade(p)
                        translationX = pose.tx; translationY = pose.ty - glowH.toPx() / 2f
                        scaleX = pose.sx; transformOrigin = TransformOrigin(0f, 0.5f)
                        alpha = (if (p > 0.94f) (1f - (p - 0.94f) / 0.06f) else 1f).coerceIn(0f, 1f)
                    }
                ) {
                    Box(Modifier.fillMaxSize().graphicsLayer { alpha = 0.85f; compositingStrategy = CompositingStrategy.ModulateAlpha }.background(wipeGlow))   // soft glow (no blur)
                    Box(Modifier.align(Alignment.Center).fillMaxWidth().height(3.dp).background(Color.White))   // 3px core
                }
            }
        }
    }
}

private class BladePose(val tx: Float, val ty: Float, val sx: Float)

/** The cloud wipe line at reveal progress [p], transform-only phases (mockup openStreamCloud): extend from the
 *  progress bar ([bx], [by], width [bw]) -> drop to the bottom -> hold -> ride up to the top. */
private fun cloudBladePose(p: Float, wPx: Float, hPx: Float, bx: Float, by: Float, bw: Float): BladePose {
    val sx0 = (bw / wPx).coerceIn(0.05f, 1f)
    return when {
        p < 0.27f -> { val e = CloudExt.transform(p / 0.27f); BladePose(lf(bx, 0f, e), by, lf(sx0, 1f, e)) }
        p < 0.42f -> BladePose(0f, lf(by, hPx - 3f, CloudDrop.transform((p - 0.27f) / 0.15f)), 1f)
        p < 0.47f -> BladePose(0f, hPx - 3f, 1f)
        else -> BladePose(0f, lf(hPx - 3f, 0f, CloudRide.transform((p - 0.47f) / 0.53f)), 1f)
    }
}

/** Y of the cloud wipe line at reveal progress [p] (same phases as the reveal's line: drop, hold, ride up). */
private fun cloudWipeY(p: Float, hPx: Float, barY: Float): Float = when {
    p < 0.27f -> barY
    p < 0.42f -> lf(barY, hPx - 3f, CloudDrop.transform((p - 0.27f) / 0.15f))
    p < 0.47f -> hPx - 3f
    else -> lf(hPx - 3f, 0f, CloudRide.transform((p - 0.47f) / 0.53f))
}

/* ---------------- game waiting scene: bg + right-anchored char + veil ---------------- */

@Composable
private fun GameWaitingScene(
    target: LaunchTarget,
    mounted: Boolean,
    art: com.metallic.chiaki.cloudpadui.data.GameArt? = null,
    /** The background needs no fade of its own: the window fades in with it. */
    artAtOnce: Boolean = false,
    /** The PS5 launch transition reveals the scene: the background holds still under it (its own zoom-in on top of the
     *  transition's pull-in made the whole backdrop move) */
    bgStill: Boolean = false
) {
    // Use absolute uptime rather than a composition-local transition. Home and StreamActivity are
    // separate Compose trees; a local transition restarted from -1 at hand-off and made the art jump.
    val px = continuousPingPong(5_200L)
    val py = continuousPingPong(6_800L)

    // no delay: the overlay itself fades in over Home, so the art must already be there (no black dip)
    val artA by animateFloatAsState(if (mounted || artAtOnce) 1f else 0f, tween(300), label = "art")
    val bgScale by animateFloatAsState(if (mounted || bgStill) 1.02f else 1.14f, tween(1500, 380), label = "bgs")
    val charA by animateFloatAsState(if (mounted) 1f else 0f, tween(700, 640), label = "cha")
    val charY by animateFloatAsState(if (mounted) 0f else 40f, tween(700, 640, easing = FastOutSlowInEasing), label = "chy")

    BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer { alpha = artA }) {
        val W = maxWidth
        val H = maxHeight
        val cp = charPos(target.artKey)
        // scraped layers take priority when present. Layered (BACKGROUND without character) -> overlay the
        // separate HERO_CHARACTER; otherwise GAMEHUB_COVER_ART is the full flat art (no character overlay).
        val layered = art?.background != null
        val scrapedBg = (if (layered) art?.bg(1920, 1080) else art?.coverUrl(1920, 1080)) ?: target.imageUrl
        val scrapedChar = if (layered) art?.heroUrl(1200) else null

        // layer 1: background, parallax pb
        if (scrapedBg != null) {
            LaunchImage(
                model = scrapedBg, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = bgScale; scaleY = bgScale; translationX = px.floatValue * -10f; translationY = py.floatValue * -6f }
            )
        } else if (target.artKey != null) {
            LaunchImage(
                model = artUri(target.artKey, "bg"),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
                    .graphicsLayer {
                        scaleX = bgScale; scaleY = bgScale
                        translationX = px.floatValue * -10f; translationY = py.floatValue * -6f
                    }
            )
        } else {
            Box(Modifier.fillMaxSize().background(
                Brush.linearGradient(listOf(Color(target.hue), Color(0xFF0B0C0E)))
            ))
        }

        // layer 2: character — right-anchored, parallax pc, slide-up entrance
        if (scrapedChar != null) {
            // cut off at the bottom in the source art -> stand on the screen's bottom edge, sunk a little below it so
            // the parallax lift never shows the cut; otherwise the figure is whole and stays centred on the right
            // The figure stands on the screen's bottom edge: the image is pushed down by its own empty space below the
            // figure (skate.'s art has a band of transparent padding under the skater, which floated it) plus a small
            // sink so the parallax lift never shows an edge. A figure cut off at the bottom (gap 0) only sinks.
            // Best: where the official cover has the character (matched once per game), mapped through the same
            // fill-crop the background gets - Astro Bot's art sits high, which the bottom-edge rule got wrong.
            // The character waits for its measurement (about 50-70 ms, at most 4 s) and appears once, where it belongs:
            // drawn straight away it showed centred (nothing measured yet) and jumped when the stream screen redrew it.
            // Its position is then read once, so a later result can't move it either.
            var waitedOut by remember(scrapedChar) { mutableStateOf(false) }
            LaunchedEffect(scrapedChar) { kotlinx.coroutines.delay(4_000); waitedOut = true }
            val ready = HeroAnchor.isSettled(scrapedChar) || waitedOut
            val readyA by animateFloatAsState(if (ready) 1f else 0f, tween(400), label = "charReady")
            val placed = remember(scrapedChar, ready) { if (ready) HeroAnchor.placement(scrapedChar) else null }
            val gapBelow = remember(scrapedChar, ready) { if (ready) HeroAnchor.bottomGap(scrapedChar) else null }
            // Always the same size on the right side; only how high it stands changes. Copying the cover's exact spot
            // and size left the characters small and drifting to the middle.
            //  - cut off at the bottom (the art runs into its bottom edge, Cyberpunk): stands on the screen's edge,
            //    sunk a little so the parallax never shows the cut
            //  - whole, and the cover has its feet near the ground (skate.) or no match: close to the bottom, 4 % of
            //    the screen above it - its empty padding trimmed, the trails under it still showing
            //  - whole, and the cover has it in the air (Astro Bot): lifted to about where the cover has its feet
            val g = gapBelow ?: 0f
            val feet = placed?.let { it.top + it.height * (1f - g) }   // its feet on the cover: 0 = top, 1 = bottom
            val cutOff = gapBelow != null && g < 0.015f
            val lift = when {
                cutOff -> 0f
                feet == null || feet >= 0.8f -> 0.04f
                else -> (1f - feet).coerceIn(0.10f, 0.24f)
            }
            LaunchedEffect(scrapedChar, ready) {
                if (!ready) return@LaunchedEffect
                android.util.Log.i("HeroAnchor", "drawing the character: " + when {
                    gapBelow == null -> "not measured, bottom"
                    cutOff -> "cut off at the bottom: on the edge"
                    feet == null -> "no cover match: close to the bottom"
                    feet >= 0.8f -> "feet at ${(feet * 100).toInt()} % of the cover: close to the bottom"
                    else -> "feet at ${(feet * 100).toInt()} % of the cover: in the air, lifted ${(lift * 100).toInt()} %"
                })
            }
            val heroModifier = Modifier.fillMaxHeight(0.92f).align(Alignment.BottomEnd)
                .offset(y = H * 0.92f * g - H * lift + if (cutOff) 20.dp else 0.dp)
            LaunchImage(
                model = scrapedChar, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = heroModifier
                    .graphicsLayer { alpha = charA * readyA; compositingStrategy = CompositingStrategy.ModulateAlpha; translationX = px.floatValue * -24f; translationY = py.floatValue * -12f + charY }
            )
        } else if (cp != null && target.artKey != null) {
            val boxH = H * (cp[2] / 100f)
            val leftDp = W * (cp[0] / 100f)
            val topDp = H * (cp[1] / 100f)
            LaunchImage(
                model = artUri(target.artKey, "char"),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .offset(x = leftDp, y = topDp)
                    .size(width = boxH, height = boxH)   // aspect 1:1 square
                    .graphicsLayer {
                        alpha = charA
                        translationX = px.floatValue * -26f
                        translationY = py.floatValue * -14f + charY
                    }
            )
        }

        // layer 3: veil — dark from left + dark from bottom, as ONE full-screen fill: the two gradients are composed in
        // the shader (bottom over left, as they were stacked), so the TV's fill-bound GPU blends the screen once, not twice
        Box(Modifier.fillMaxSize().background(waitingVeil))
    }
}

/** The waiting scene's two veils in one shader: (bottom-veil over left-veil), then over the art - same pixels as two
 *  stacked full-screen gradients, one blend pass instead of two. */
private val waitingVeil = object : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val left = LinearGradientShader(
            from = Offset.Zero, to = Offset(size.width, 0f),
            colors = listOf(Color(0x99040A18), Color(0x24040A18), Color(0x00040A18)),
            colorStops = listOf(0f, 0.42f, 0.66f)
        )
        val bottom = LinearGradientShader(
            from = Offset.Zero, to = Offset(0f, size.height),
            colors = listOf(Color(0x00040A18), Color(0x00040A18), Color(0xC7040A18)),
            colorStops = listOf(0f, 0.48f, 1f)
        )
        // ComposeShader(dst, src, mode): src (bottom) drawn over dst (left)
        return android.graphics.ComposeShader(left, bottom, android.graphics.PorterDuff.Mode.SRC_OVER)
    }
}

/* ---------------- console connect: dark room + light bars (ported from openStream) ---------------- */

/** piecewise lerp for keyframes (value `from` at p<=a, `to` at p>=b, linear between) */
private fun seg(p: Float, a: Float, b: Float, from: Float, to: Float): Float =
    when { p <= a -> from; p >= b -> to; else -> from + (to - from) * ((p - a) / (b - a)) }

private fun lf(a: Float, b: Float, t: Float) = a + (b - a) * t
// mockup openStream easings: IN drives the merge, OUT drives the open-to-edges
private val EaseIn = CubicBezierEasing(0.55f, 0f, 0.35f, 1f)
private val EaseOut = CubicBezierEasing(0.2f, 0f, 0f, 1f)

@Composable
private fun ConsoleConnectScene(target: LaunchTarget, mounted: Boolean, led: Color, progress: () -> Float, live: Boolean = false,
                                 /** quick launch: the game's wide store art (cover / background), never its square icon */
                                 art: String? = null,
                                 /** the PS5 launch transition reveals the scene: the art is there at once, no fade of its own */
                                 artAtOnce: Boolean = false) {
    // Everything that moves per frame - the bars' breathing, the merge and the open-out - is read only at draw / layout
    // time. Read here in composition, it rebuilt the whole scene (its BoxWithConstraints and both bars) every frame on
    // the TV, the whole time a console was connecting and through the reveal.
    val prog by rememberUpdatedState(progress)
    val ledA = animateFloatAsState(if (mounted) 1f else 0f, tween(600, 520), label = "ledA")
    val t = rememberInfiniteTransition(label = "breath")
    // smooth symmetric glow in/out (mockup @keyframes ledbreath: 1 -> .4 -> 1 over 1.4s ease-in-out)
    val breath = t.animateFloat(0.4f, 1f, infiniteRepeatable(tween(1400, easing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)), RepeatMode.Reverse), label = "b")
    val ps4 = target.kind == "ps4"
    // composition only changes once: when the bars start opening (the preview still and PS4's second strip appear)
    val opening by remember { derivedStateOf { prog() >= CONSOLE_HOLD_END } }
    // bars breathe while connecting (both ready and waking consoles), steady once the reveal starts
    // the bars built from the close dissolve's symbols as the scene appears (see BarBuild); the breathing eases in
    // once they're built
    val tv = com.metallic.chiaki.cloudpadui.data.Device.isTv(androidx.compose.ui.platform.LocalContext.current)
    val build = remember(ps4) { BarBuild(ps4, tv) }
    val buildClock = remember { androidx.compose.runtime.mutableLongStateOf(0L) }
    var built by remember { mutableStateOf(false) }
    LaunchedEffect(mounted) {
        if (!mounted || built) return@LaunchedEffect
        // the symbols' pictures made off the UI thread (they were drawn in the first frame of the flight), then two frames
        // for the logo and status that come in at the same moment
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { connectBatch }
        repeat(2) { androidx.compose.runtime.withFrameNanos { } }
        // nanoseconds all the way: in whole milliseconds the symbols' steps came out uneven (16, 17, 17 ms...)
        var start = 0L; var last = 0L; var began = 0L
        var frames = 0; var late = 0; var longest = 0L
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            if (start == 0L) { start = now; last = now; began = now; ConnectBuild.holdUntil = android.os.SystemClock.uptimeMillis() + BUILD_MS.toLong() + 150L }
            else {
                val gap = now - last
                frames++; longest = maxOf(longest, gap); if (gap > 25_000_000L) late++
                // a late frame: the symbols go on from where they were instead of jumping ahead to catch up
                if (gap > 34_000_000L) { val over = gap - 17_000_000L; start += over; last += over; ConnectBuild.holdUntil += over / 1_000_000L }
            }
            // a reveal starting mid-build tops the light up at once
            if (build.step((now - start) / 1e6f, (now - last) / 1e6f, forceFull = prog() > 0f)) {
                built = true; ConnectBuild.holdUntil = 0L
                val ms = (now - began) / 1e6f
                android.util.Log.i("ConnectSwarm", "$frames frames in ${ms.toInt()} ms (${(frames * 1000f / ms.coerceAtLeast(1f)).toInt()} fps), longest gap ${longest / 1_000_000L} ms, $late late")
                break
            }
            last = now
            buildClock.longValue = now
        }
    }
    val fillOf = { i: Int -> buildClock.longValue; if (built) null else build.shown[i] }
    val breathIn = animateFloatAsState(if (built) 1f else 0f, tween(600), label = "breathIn")
    // the glow carries on from the breath at the moment the console connects, easing to full over 0.32 s (it
    // snapped to full, so the bars looked restarted)
    val breathAtReveal = remember { floatArrayOf(-1f) }
    val barAlpha = {
        val p = prog()
        val connecting = lf(1f, breath.value, breathIn.value)
        val glow = if (p == 0f) connecting.also { breathAtReveal[0] = it } else {
            val b0 = breathAtReveal[0].takeIf { it >= 0f } ?: connecting.also { breathAtReveal[0] = it }
            val u = (p * 1700f / 320f).coerceIn(0f, 1f)
            lf(b0, 1f, u * u * (3f - 2f * u))
        }
        glow * (if (p < 0.9f) 1f else (1f - (p - 0.9f) / 0.1f))
    }

    val backdrop = Color(0xFF0A0B0D)
    // quick launch: the game's art, dimmed, where the dark room was
    val quickArt = art
    // It popped in: Coil's own crossfade is skipped for a memory-cache hit, and the art is preloaded (Home warms it
    // and the overlay seeds its first frame from the cache), so it was there at full strength on the scene's first
    // frame. It always fades in itself now, from the dark room: this scene has no hand-off from Home to keep (that's
    // the cloud scene), so there's no dip to black to avoid
    val artAlpha = remember { androidx.compose.animation.core.Animatable(if (artAtOnce) 1f else 0f) }
    var artUp by remember { mutableStateOf(false) }
    val artScope = rememberCoroutineScope()
    val onArt: (coil.compose.AsyncImagePainter.State.Success) -> Unit = {
        if (!artAtOnce) artScope.launch { artAlpha.snapTo(0f); artAlpha.animateTo(1f, tween(550, easing = FastOutSlowInEasing)) }
    }
    BoxWithConstraints(Modifier.fillMaxSize().drawBehind {
        val p = prog()
        val w = size.width; val h = size.height
        if (quickArt != null) return@drawBehind   // the art layer below paints the room (and keeps the gap open)
        if (!live || p < CONSOLE_HOLD_END) { drawRect(backdrop); return@drawBehind }
        // live: paint only outside the opening gap, so the real stream shows between the bars
        val eOut = consoleOpen(p)
        if (ps4) {
            val y0 = (0.5f - eOut * 0.5f) * h; val y1 = (0.5f + eOut * 0.5f) * h
            drawRect(backdrop, size = Size(w, y0))
            drawRect(backdrop, topLeft = Offset(0f, y1), size = Size(w, h - y1))
        } else {
            val x0 = (0.5f - eOut * 0.5f) * w; val x1 = (0.5f + eOut * 0.5f) * w
            drawRect(backdrop, size = Size(x0, h))
            drawRect(backdrop, topLeft = Offset(x1, 0f), size = Size(w - x1, h))
        }
    }) {
        val W = maxWidth; val H = maxHeight
        if (quickArt != null) Box(Modifier.fillMaxSize().drawWithContent {
            val p = prog()
            if (!live || p < CONSOLE_HOLD_END) { drawContent(); return@drawWithContent }
            // live: only outside the opening gap, so the real stream shows between the bars
            val eOut = consoleOpen(p); val w = size.width; val h = size.height
            if (ps4) {
                clipRect(0f, 0f, w, (0.5f - eOut * 0.5f) * h) { this@drawWithContent.drawContent() }
                clipRect(0f, (0.5f + eOut * 0.5f) * h, w, h) { this@drawWithContent.drawContent() }
            } else {
                clipRect(0f, 0f, (0.5f - eOut * 0.5f) * w, h) { this@drawWithContent.drawContent() }
                clipRect((0.5f + eOut * 0.5f) * w, 0f, w, h) { this@drawWithContent.drawContent() }
            }
        }.drawBehind { if (!artUp || artAlpha.value < 1f) drawRect(dimRoom) }) {
            // 80% dark over it: ~20% of the art shows. Quick launch and connecting to a console in a game share this scene.
            // Worked into the art's and the room's own colours, with the room left out once the art covers it: the same
            // picture in one screen-sized draw instead of three
            LaunchImage(model = quickArt, contentDescription = null, contentScale = ContentScale.Crop, colorFilter = dimArt,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = artAlpha.value; compositingStrategy = CompositingStrategy.ModulateAlpha },
                onSuccess = { artUp = true; onArt(it) })
        }
        // preview only: a still (astro cover) stands in for the stream as the bars open outward
        if (opening && !live) {
            Box(Modifier.fillMaxSize().drawWithContent {
                val eOut = consoleOpen(prog())
                val w = size.width; val h = size.height
                if (ps4) clipRect(0f, (0.5f - eOut * 0.5f) * h, w, (0.5f + eOut * 0.5f) * h) { this@drawWithContent.drawContent() }
                else clipRect((0.5f - eOut * 0.5f) * w, 0f, (0.5f + eOut * 0.5f) * w, h) { this@drawWithContent.drawContent() }
            }) {
                LaunchImage(artUri("astro", "cover"), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }

        // ambient glow pooled behind the bars (fades as the stream opens). PS4: a soft bloom CENTRED on the
        // line (mockup .ps4 .amb is a middle band, not a disc above it). PS5: pooled on the right side.
        Box(
            (if (ps4) Modifier.align(Alignment.Center).fillMaxWidth().fillMaxHeight(0.56f)
             else Modifier.fillMaxHeight().width(W * 0.55f).offset(x = W * 0.45f))
                .graphicsLayer { alpha = ledA.value * (1f - prog()).coerceIn(0f, 1f); compositingStrategy = CompositingStrategy.ModulateAlpha }   // one draw: faded as it is
                .background(Brush.radialGradient(listOf(led.copy(alpha = 0.10f), Color(0x00000000))))
        )

        if (ps4) {
            // top strip rides up on open; bottom strip appears and rides down (mockup PS4 openStream)
            // full width from the start (it grew from 85 %)
            HBar(H, yFrac = { val p = prog(); 0.5f - 0.5f * (if (p >= CONSOLE_HOLD_END) consoleOpen(p) else 0f) },
                color = led, alpha = barAlpha, scaleX = { 1f }, fill = { fillOf(0) })
            if (opening) HBar(H, yFrac = { 0.5f + 0.5f * consoleOpen(prog()) }, color = led, alpha = barAlpha, scaleX = { 1f })
        } else {
            VBar(W, H, pose = { ps5BarPose(prog(), first = true) }, color = led, alpha = barAlpha, fill = { fillOf(0) })
            VBar(W, H, pose = { ps5BarPose(prog(), first = false) }, color = led, alpha = barAlpha, fill = { fillOf(1) })
        }
        // the symbols in flight, as the close dissolve draws them (one batched pass)
        if (!built) androidx.compose.foundation.layout.Spacer(Modifier.fillMaxSize().drawBehind {
            buildClock.longValue
            drawIntoCanvas { c -> build.draw(c.nativeCanvas, size.width, size.height, led) }
        })
    }
}

/** 80% of 0xFF08090C over a picture, as a colour filter, and over the dark room (0xFF0A0B0D), as a colour. */
private val dimArt = androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix(floatArrayOf(
    0.2f, 0f, 0f, 0f, 0.8f * 8f,
    0f, 0.2f, 0f, 0f, 0.8f * 9f,
    0f, 0f, 0.2f, 0f, 0.8f * 12f,
    0f, 0f, 0f, 1f, 0f)))
private val dimRoom = Color(0xCC08090C).compositeOver(Color(0xFF0A0B0D))

// merge (0->.42, eased IN) -> hold (.42->.5) -> open to edges (.5->1, eased OUT). mockup openStream keyframes.
private const val CONSOLE_MERGE = 0.42f
private const val CONSOLE_HOLD_END = 0.5f
private fun consoleMerge(p: Float) = EaseIn.transform((p / CONSOLE_MERGE).coerceIn(0f, 1f))
private fun consoleOpen(p: Float) = EaseOut.transform(((p - CONSOLE_HOLD_END) / (1f - CONSOLE_HOLD_END)).coerceIn(0f, 1f))

/** A PS5 light bar at reveal progress p: horizontal position, top (fraction of the height) and lean angle. */
private class BarPose(val leftFrac: Float, val topFrac: Float, val angle: Float)

private fun ps5BarPose(p: Float, first: Boolean): BarPose =
    if (p < CONSOLE_HOLD_END) {
        val e = consoleMerge(p)
        val ang = lf(4.3f, 0f, e)   // top reaches the screen edge, no overshoot above
        BarPose(if (first) lf(0.64f, 0.50f, e) else lf(0.72f, 0.50f, e), lf(0.09f, 0.0f, e), if (first) -ang else ang)
    } else {
        val e = consoleOpen(p)
        BarPose(if (first) lf(0.50f, 0.0f, e) else lf(0.50f, 1.0f, e), lf(0.0f, 0.09f, e), 0f)
    }

// smooth horizontal bell (transparent -> colour -> transparent): a soft gaussian-like glow, NO blur shader
private fun hBell(c: Color, peak: Float) = Brush.horizontalGradient(
    0f to Color.Transparent, 0.30f to c.copy(alpha = peak * 0.4f), 0.5f to c.copy(alpha = peak),
    0.70f to c.copy(alpha = peak * 0.4f), 1f to Color.Transparent
)
private fun vBell(c: Color, peak: Float) = Brush.verticalGradient(
    0f to Color.Transparent, 0.30f to c.copy(alpha = peak * 0.4f), 0.5f to c.copy(alpha = peak),
    0.70f to c.copy(alpha = peak * 0.4f), 1f to Color.Transparent
)
// vertical mask: solid at the bottom, fading to transparent over the top ~45% (mockup .ln fades at top)
private val topFadeMask = Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.White, 1f to Color.White)
// horizontal mask: solid from the left, fading out over the right 12% (mockup PS4 .ln free end)
private val rightFadeMask = Brush.horizontalGradient(0f to Color.White, 0.88f to Color.White, 1f to Color.Transparent)
// cloud wipe: glow brush + per-phase easings (mockup openStreamCloud EXT/DROP/RIDE)
private val wipeGlow = vBell(Color.White, 0.5f)
private val CloudExt = CubicBezierEasing(0.45f, 0.05f, 0.15f, 1f)
private val CloudDrop = CubicBezierEasing(0.5f, 0f, 0.5f, 1f)
private val CloudRide = CubicBezierEasing(0.42f, 0f, 0.18f, 1f)

@Composable
private fun VBar(W: Dp, H: Dp, pose: () -> BarPose, color: Color, alpha: () -> Float,
                 /** while it's being built: how lit it is along its length (top to bottom); null = all of it */
                 fill: () -> FloatArray? = { null }) {
    // full-height bar; the merged line spans top-to-bottom. Smooth glow = one horizontal bell whose top is
    // faded to transparent (DstIn mask) so there is no hard top edge and no blocky steps.
    // Per frame: the height is a re-measure of this one node, position / lean / alpha a layer update - nothing recomposes.
    val glow = remember(color) { masked(hBell(color, 0.5f), topFadeMask) }
    // the core line leans while the bars merge: a hard-edged 2 dp rect stair-stepped at that slight angle on the TV
    // (no multisampling), so it is 4 dp with its sides feathered - solid across the middle 2 dp, no hard edge to step
    val core = remember(color) { masked(Brush.verticalGradient(0f to Color.Transparent, 0.35f to color, 1f to color), sideFeatherMask) }
    fun Modifier.bar(width: Dp): Modifier = this
        .layout { measurable, _ ->
            val w = width.roundToPx()
            val h = (H.toPx() * (1.02f - pose().topFrac)).roundToInt().coerceAtLeast(1)
            val placeable = measurable.measure(Constraints.fixed(w, h))
            layout(w, h) { placeable.place(0, 0) }
        }
        .graphicsLayer {
            val bp = pose()
            translationX = W.toPx() * bp.leftFrac - width.toPx() / 2f
            translationY = H.toPx() * bp.topFrac
            this.alpha = alpha().coerceIn(0f, 1f)
            rotationZ = bp.angle
            transformOrigin = TransformOrigin(0.5f, 1f)
            compositingStrategy = CompositingStrategy.ModulateAlpha   // one draw
        }
    Box(Modifier.bar(46.dp).drawBehind { drawRect(lit(glow, fill(), vertical = true)) })
    Box(Modifier.bar(4.dp).drawBehind { drawRect(lit(core, fill(), vertical = true)) })
}

/** [brush] with its alpha multiplied by [mask]'s, as one brush. It was drawn into a layer of its own with the masks drawn
 *  over it, then that layer on the screen (two to eight layers a frame for the light bars); the same pixels in one draw. */
private fun masked(brush: Brush, mask: Brush): Brush = object : ShaderBrush() {
    override fun createShader(size: Size): Shader = android.graphics.ComposeShader(
        (brush as ShaderBrush).createShader(size), (mask as ShaderBrush).createShader(size), android.graphics.PorterDuff.Mode.DST_IN)
}

/** [brush] lit along its length as [fill] says (see BarBuild); null = all of it. */
private fun lit(brush: Brush, fill: FloatArray?, vertical: Boolean): Brush = if (fill == null) brush else masked(brush, fillMask(fill, vertical))

private val sideFeatherMask = Brush.horizontalGradient(
    0f to Color.Transparent, 0.25f to Color.White, 0.75f to Color.White, 1f to Color.Transparent)

@Composable
private fun HBar(H: Dp, yFrac: () -> Float, color: Color, alpha: () -> Float, scaleX: () -> Float,
                 fill: () -> FloatArray? = { null }) {
    // full-width strip anchored at the left edge; scaleX .85 -> 1 grows it to the right edge (mockup .ps4 .ln).
    // Position / scale / alpha are layer updates per frame - nothing recomposes.
    val glow = remember(color) { masked(vBell(color, 0.5f), rightFadeMask) }
    val core = remember(color) { Brush.horizontalGradient(0f to color, 0.88f to color, 1f to Color.Transparent) }
    Box(
        Modifier.fillMaxWidth().height(52.dp)
            .graphicsLayer {
                translationY = H.toPx() * yFrac() - 52.dp.toPx() / 2f
                this.alpha = alpha().coerceIn(0f, 1f); this.scaleX = scaleX()
                transformOrigin = TransformOrigin(0f, 0.5f); compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .drawBehind { drawRect(lit(glow, fill(), vertical = false)) }
    )
    Box(
        Modifier.fillMaxWidth().height(3.dp)
            .graphicsLayer {
                translationY = H.toPx() * yFrac() - 1.5.dp.toPx()
                this.alpha = alpha().coerceIn(0f, 1f); this.scaleX = scaleX()
                transformOrigin = TransformOrigin(0f, 0.5f); compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            // the core line is lit only where the symbols have landed too (it showed in full from the first frame
            // while only its glow was being built)
            .drawBehind { drawRect(lit(core, fill(), vertical = false)) }
    )
}

/* ---------------- shared bottom-left UI ---------------- */

/** The progress bar's last drawn position, shared by Home's and the stream's copies of the connection screen. */
private object LaunchBarHandoff {
    @Volatile private var fill = 0f
    @Volatile private var atMs = 0L
    fun note(value: Float) { fill = value; atMs = android.os.SystemClock.uptimeMillis() }
    /** The position drawn in the last few seconds (the hand-off to the stream's screen), else null. */
    fun recentFill(): Float? = fill.takeIf { android.os.SystemClock.uptimeMillis() - atMs < 3_000L }
}

@Composable
private fun LaunchUi(target: LaunchTarget, mounted: Boolean, barFrac: Float, stepIdx: Int, ready: Boolean, uiFade: () -> Float = { 1f }, onBarPositioned: (Rect) -> Unit = {}, logoUrl: String? = null, statusText: String? = null,
                     continueBar: Boolean = false, cloudFailed: Boolean? = null) {
    val logoA by animateFloatAsState(if (mounted) 1f else 0f, tween(450, 860), label = "logoA")
    val logoY by animateFloatAsState(if (mounted) 0f else 12f, tween(450, 860), label = "logoY")
    val infoA by animateFloatAsState(if (mounted) 1f else 0f, tween(350, 1040), label = "infoA")
    // the cloud lane's story starts once the status row has faded in (only the flip recomposes, not every fade frame)
    val infoIn by remember { derivedStateOf { infoA > .9f } }
    // The creep loops move barFrac in small steps every 150-200 ms. A restarted tween stopped and started on every
    // step, and a spring (fast enough not to lag the reveal) still visibly surged 5x a second on the TV. Two cascaded
    // per-frame smoothers (120 ms each) turn the staircase into one steady glide; only the bar's draw reads them.
    // The stream's own copy of this screen (a second Compose tree, [continueBar]) starts the bar where Home's copy
    // last drew it and glides on from there: seeded at its own target it jumped straight to "Stream starting".
    val barTarget by rememberUpdatedState(barFrac)
    val start = remember { if (continueBar) LaunchBarHandoff.recentFill() ?: barFrac else barFrac }
    val glide = remember { mutableFloatStateOf(start) }
    val fill = remember { mutableFloatStateOf(start) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) androidx.compose.runtime.withFrameNanos { t ->
            val dt = if (last == 0L) 0f else ((t - last) / 1e9f).coerceAtMost(0.1f)
            last = t
            val a = 1f - kotlin.math.exp(-dt / 0.12f)
            glide.floatValue += (barTarget - glide.floatValue) * a
            fill.floatValue += (glide.floatValue - fill.floatValue) * a
            LaunchBarHandoff.note(fill.floatValue)
        }
    }

    // uiFade is read here, at draw time: as a value it made the reveal recompose this whole column every frame
    // (on the column, not the screen-sized box around it: a fade draws what it's on into a copy of its size)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
        Column(
            Modifier.graphicsLayer { alpha = uiFade() }.padding(start = 44.dp, end = 44.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // logo: scraped logo > local logo image > console/title text
            Box(Modifier.graphicsLayer { alpha = logoA; translationY = logoY }) {
                val localLogo = if (target.mode != "con" && target.artKey != null) artUri(target.artKey, "logo") else null
                val logo = logoUrl ?: localLogo
                if (logo != null) {
                    LaunchImage(
                        model = logo,
                        contentDescription = target.title,
                        contentScale = if (PhoneUi.active) EvenLogo else ContentScale.Fit,
                        // one box for every launch screen (cloud, queue, Remote Play quick launch): the logo is scaled
                        // to fill 460 x 150 dp, whichever edge it reaches first, and sits bottom-left. It used to be
                        // drawn at its own image size (capped), so each logo came out a different size
                        modifier = if (PhoneUi.active) Modifier.size(width = 370.dp, height = 116.dp) else Modifier.size(width = 460.dp, height = 150.dp),
                        alignment = Alignment.BottomStart
                    )
                } else {
                    // no logo: the name in the logo's own box (460 dp wide, 2 lines at most, smaller when long) so a
                    // long name no longer runs under the character art on the right
                    val small = PhoneUi.active
                    Text(target.title, fontSize = if (target.title.length > 22) (if (small) 31.sp else 38.sp) else if (small) 42.sp else 52.sp,
                        lineHeight = if (target.title.length > 22) (if (small) 35.sp else 42.sp) else if (small) 46.sp else 56.sp,
                        // a console's name semibold (extra bold read heavy for a short name); a game's title stays extra bold
                        fontWeight = if (target.mode == "con") FontWeight.W600 else FontWeight.W800, color = Color.White, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 460.dp))
                }
            }

            Column(
                Modifier.graphicsLayer { alpha = infoA }.widthIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Spinner()
                    // the cloud queue ("Queue position: N" in the server's status): "N Ahead of you", the number rolling as it
                    // drops, the door and the line beside it; kept from the first time it shows until the stream opens
                    val queueNow = statusText?.let { QUEUE_POSITION.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                    val queueSeen = remember { intArrayOf(-1) }
                    if (queueNow != null) queueSeen[0] = queueNow
                    val ahead = queueSeen[0]
                    if (cloudFailed != null) {
                        // a fresh cloud launch: plain words (the queue keeps its own label) and one lane throughout, so the
                        // buddy carries on from the plane to the queue to the door without the lane starting over
                        val style = androidx.tv.material3.LocalTextStyle.current.merge(androidx.compose.ui.text.TextStyle(fontSize = 17.sp, fontWeight = FontWeight.W500, color = Color.White))
                        // failed: the message takes all the row (the lane then sits at the bar's right end)
                        Row(Modifier.weight(1f, fill = cloudFailed).animateContentSize(tween(500, easing = FastOutSlowInEasing)),
                            verticalAlignment = Alignment.CenterVertically) {
                            when {
                                cloudFailed -> Text(statusText?.lineSequence()?.firstOrNull() ?: "Error", style = style, maxLines = 1, softWrap = false,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                ahead >= 0 && ready -> Text("Connecting…", style = style)
                                ahead > 0 -> { RollingText("$ahead", style); Text(" Ahead of you · Please wait", style = style) }
                                ahead == 0 -> Text("You're next · Please wait", style = style)
                                ready -> Text("Starting…", style = style, maxLines = 1, softWrap = false)
                                else -> Text(cloudStatusWords(statusText), style = style, maxLines = 1, softWrap = false)
                            }
                        }
                        if (mounted) CloudConnectLane(statusText, connecting = ready, failed = cloudFailed, shown = infoIn)
                    } else if (ahead >= 0) {
                        Row(Modifier.animateContentSize(tween(500, easing = FastOutSlowInEasing)), verticalAlignment = Alignment.CenterVertically) {
                            val style = androidx.tv.material3.LocalTextStyle.current.merge(androidx.compose.ui.text.TextStyle(fontSize = 17.sp, fontWeight = FontWeight.W500, color = Color.White))
                            when {
                                ready -> Text("Connecting…", style = style)
                                ahead > 0 -> { RollingText("$ahead", style); Text(" Ahead of you · Please wait", style = style) }
                                else -> Text("You're next · Please wait", style = style)
                            }
                        }
                        QueueLane(ahead, connecting = ready)
                    } else {
                        val label = if (ready) "Ready" else statusText ?: (target.steps.getOrElse(stepIdx) { target.steps.last() } + "…")
                        Text(label, fontSize = 17.sp, fontWeight = FontWeight.W500, color = Color.White)
                    }
                }
                // progress bar (reports its position so the cloud wipe line can start exactly here)
                // the fill is drawn, not laid out: a fractional width moves sub-pixel (fillMaxWidth snapped the slow
                // creep to whole pixels) and each frame is only a redraw, not a relayout
                // (shorter on a phone, about the logo's width; the status row over it keeps its own room for its animations)
                Box((if (PhoneUi.active) Modifier.width(380.dp) else Modifier.fillMaxWidth()).height(3.dp).onGloballyPositioned { onBarPositioned(it.boundsInRoot()) }
                    .clip(RoundedCornerShape(50)).background(Color(0x38FFFFFF))
                    .drawBehind {
                        val w = size.width * fill.floatValue.coerceIn(0f, 1f)
                        if (w > 0f) drawRoundRect(Color.White, size = Size(w, size.height), cornerRadius = CornerRadius(size.height / 2f))
                    })
                // "PS5 · Cloud" with the console and cloud icons beside the words
                // ...or "PS5 · Remote Play" / "PS5 · <console name>" (quick launch): the console's info lives here
                val metaParts = Regex("""^(PS5|PS4) · (.+)$""").find(target.meta)
                if (metaParts != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val plat = metaParts.groupValues[1]; val rest = metaParts.groupValues[2]
                    Icon(painterResource(Ic.console(plat.lowercase())), null, Modifier.size(15.dp), tint = Color(0xD9FFFFFF))
                    Text(plat, fontSize = 13.sp, color = Color(0xCCFFFFFF))
                    Text("·", fontSize = 13.sp, color = Color(0x99FFFFFF))
                    // how it streams, as the cloud's line shows its icon: Remote Play ("PS5 · Remote Play", or the
                    // console's name on a quick launch) had none
                    if (rest == "Cloud") Icon(painterResource(Ic.cloud), null, Modifier.size(15.dp), tint = Color(0xD9FFFFFF))
                    else if (target.mode == "con") Icon(painterResource(Ic.remotePlay), null, Modifier.size(15.dp), tint = Color(0xD9FFFFFF))
                    Text(rest, fontSize = 13.sp, color = Color(0xCCFFFFFF), maxLines = 1)
                }
                else Text(target.meta, fontSize = 13.sp, color = Color(0xCCFFFFFF))
            }
        }
    }
}

/** A phone's logos: about the same area each. Filling one box, a tall or blocky logo took up far more of the small screen
 *  than a long thin one. */
private val EvenLogo = object : ContentScale {
    override fun computeScaleFactor(srcSize: Size, dstSize: Size): androidx.compose.ui.layout.ScaleFactor {
        if (srcSize.width <= 0f || srcSize.height <= 0f) return androidx.compose.ui.layout.ScaleFactor(1f, 1f)
        val fit = minOf(dstSize.width / srcSize.width, dstSize.height / srcSize.height)
        val even = kotlin.math.sqrt(dstSize.width * dstSize.height * .68f / (srcSize.width * srcSize.height))
        return minOf(fit, even).let { androidx.compose.ui.layout.ScaleFactor(it, it) }
    }
}

@Composable
private fun Spinner() {
    // Keep the spinner phase continuous when Home hands the scene to StreamActivity.
    val a = continuousRotation(1_100L)
    // a ring, see-through in the middle (it was a gradient disc under a black dot, which showed black over the art)
    val sweep = remember { Brush.sweepGradient(listOf(Color(0x00FFFFFF), Color(0x55FFFFFF), Color(0xFFFFFFFF))) }
    androidx.compose.foundation.Canvas(Modifier.size(22.dp).graphicsLayer { rotationZ = a.floatValue }) {
        val w = 2.5.dp.toPx()
        drawCircle(sweep, radius = size.minDimension / 2f - w / 2f, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
    }
}

/**
 * Animation clocks shared implicitly by every Activity through Android's monotonic uptime. They return a state that
 * only draw-phase code (graphicsLayer / draw lambdas) may read: returned as a plain Float, read during composition,
 * every frame recomposed the whole waiting scene (its BoxWithConstraints and every image) - the TV's low framerate.
 */
@Composable
private fun continuousRotation(periodMs: Long): FloatState {
    fun at(now: Long) = (now % periodMs).toFloat() / periodMs.toFloat() * 360f
    val v = remember { mutableFloatStateOf(at(android.os.SystemClock.uptimeMillis())) }
    LaunchedEffect(periodMs) {
        while (true) withInfiniteAnimationFrameMillis { v.floatValue = at(android.os.SystemClock.uptimeMillis()) }
    }
    return v
}

/** the queue number in the server's status ("Allocating streaming slot - Queue position: N - ...") */
private val QUEUE_POSITION = Regex("""Queue position: (\d+)""")

@Composable
private fun continuousPingPong(halfPeriodMs: Long): FloatState {
    val full = halfPeriodMs * 2L
    // a sine, easing into every turn: the straight back-and-forth (a triangle wave on x and y with different periods)
    // slid at one speed and reversed at once, like a DVD screensaver
    fun at(now: Long): Float {
        val phase = (now % full).toFloat() / full.toFloat()
        return kotlin.math.sin(phase * 2f * kotlin.math.PI.toFloat())
    }
    val v = remember { mutableFloatStateOf(at(android.os.SystemClock.uptimeMillis())) }
    LaunchedEffect(halfPeriodMs) {
        while (true) withInfiniteAnimationFrameMillis { v.floatValue = at(android.os.SystemClock.uptimeMillis()) }
    }
    return v
}

/**
 * The waiting scene's images, requested exactly like [preloadLaunchAssets] decodes them (same data, 1920x1080), so the
 * second copy of the scene in the stream screen hits the memory cache on its very first frame. Requests sized by
 * layout never matched those cache entries: every layer decoded again from disk and popped in late, and the logo
 * started at zero size and jumped to full size, pushing the text below it (the "reload" at the hand-off).
 */
@Composable
private fun LaunchImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    alignment: Alignment = Alignment.Center,
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    onSuccess: ((coil.compose.AsyncImagePainter.State.Success) -> Unit)? = null
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val request = remember(model) {
        // art that wasn't decoded in time fades in instead of popping in. Coil skips the fade for a memory cache hit, so
        // preloaded art is still there on the first frame, and the hand-off from Home doesn't dip to black
        if (model is String) ImageRequest.Builder(ctx).data(model)
            .crossfade(260)
            .size(1920, 1080)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED).build()
        else model
    }
    coil.compose.AsyncImage(model = request, contentDescription = contentDescription, modifier = modifier, contentScale = contentScale,
        alignment = alignment, colorFilter = colorFilter, onSuccess = onSuccess)
}

/** Ceiling for the launch bar during a cloud allocation, from the live status: Sony's "Step N of 10" (5-75 %), the
 *  queue position (75-87 % as it counts down from where it started) and the steps before allocation starts. */
private fun cloudProgressCap(status: String?, queueStart: IntArray): Float {
    val s = status.orEmpty()
    Regex("""Queue position: (\d+)""").find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { q ->
        if (queueStart[0] < q) queueStart[0] = q
        val done = if (queueStart[0] > 0) 1f - q.toFloat() / queueStart[0] else 0f
        return 0.75f + 0.12f * done
    }
    Regex("""Step (\d+) of (\d+)""").find(s)?.let { m ->
        val step = m.groupValues[1].toFloat()
        val of = m.groupValues[2].toFloat().coerceAtLeast(1f)
        return 0.05f + 0.70f * (step / of)
    }
    return when {
        s.contains("Allocating", ignoreCase = true) || s.contains("old session", ignoreCase = true) ||
            s.contains("Migrating", ignoreCase = true) -> 0.75f
        s.contains("library", ignoreCase = true) -> 0.08f
        // the server is ready: the stream screen takes over. 80 %, not 92: the rest fills while you walk to the door
        // (it sat nearly full while the buddy was still far from it)
        s.contains("Starting stream", ignoreCase = true) -> 0.80f
        else -> 0.05f   // requesting a server / signing in
    }
}

/** A quick launch's game, handed from Home to the stream screen's connect scene (its art and logo). */
internal object QuickLaunchStage {
    @Volatile var game: com.metallic.chiaki.cloudpadui.data.Game? = null
    fun take(): com.metallic.chiaki.cloudpadui.data.Game? = game.also { game = null }
}

/** The bar's lit part as a mask, along its length. */
private fun fillMask(f: FloatArray, vertical: Boolean): Brush {
    val stops = Array(f.size) { i -> (i / (f.size - 1f)) to Color.White.copy(alpha = f[i].coerceIn(0f, 1f)) }
    return if (vertical) Brush.verticalGradient(*stops) else Brush.horizontalGradient(*stops)
}

private val connectBatch by lazy { SparkBatch(dissolveAtlas()) }

/**
 * The console's light built from the close dissolve's symbols (the launch preview, ported): tiny PS symbols flow in
 * from both edges and land along the light, PS5 on both bars (the bottom first, few at the top where the bar fades
 * out), PS4 along the line (left first); each bar is lit only where they've landed ([shown], eased so it never
 * jumps), and topped up at the end so it settles exactly into the bars. Design units (1280 x 720).
 */
private class BarBuild(val ps4: Boolean, tv: Boolean) {
    val n = if (ps4) (if (tv) 700 else 1100) else (if (tv) 800 else 1400)
    private val first = BooleanArray(n); private val v = FloatArray(n); private val sx = FloatArray(n); private val sy = FloatArray(n)
    private val delay = FloatArray(n); private val dur = FloatArray(n); private val sym = IntArray(n); private val s = FloatArray(n)
    private val wob = FloatArray(n); private val ph = FloatArray(n); private val fr = FloatArray(n); private val landed = BooleanArray(n)
    private val fill = arrayOf(FloatArray(BUILD_BINS), FloatArray(BUILD_BINS))
    val shown = arrayOf(FloatArray(BUILD_BINS), FloatArray(BUILD_BINS))
    private var t = 0f

    init {
        val r = java.util.Random()
        for (i in 0 until n) {
            first[i] = i % 2 == 0
            v[i] = if (ps4) Math.pow(r.nextDouble(), 1.25).toFloat() else Math.sqrt(r.nextDouble()).toFloat()
            // PS4: all from the left, the side the line builds from; PS5: either edge
            val left = ps4 || r.nextBoolean()
            sx[i] = if (left) -30f - r.nextFloat() * 140f else 1280f + 30f + r.nextFloat() * 140f
            sy[i] = r.nextFloat() * 720f
            delay[i] = (if (ps4) v[i] else 1f - v[i]) * 950f + r.nextFloat() * 480f
            dur[i] = 700f + r.nextFloat() * 360f
            sym[i] = i % 4; s[i] = 0.5f + r.nextFloat() * 0.55f
            wob[i] = (r.nextFloat() - 0.5f) * 150f; ph[i] = r.nextFloat() * 6.28f; fr[i] = 1.2f + r.nextFloat() * 2f
        }
    }

    /** Where symbol i lands, in screen px. Worked out on the real screen, as VBar / HBar lay the bars out: in
     *  1280 x 720 units scaled by width, a 16:10 screen (the Tab S9) had them landing ~10% above the bar's bottom,
     *  which lit with nothing arriving there. */
    private fun target(i: Int, out: FloatArray, w: Float, h: Float) {
        if (ps4) { out[0] = v[i] * w; out[1] = 0.5f * h; return }
        val b = ps5BarPose(0f, first[i])
        val len = h * (1.02f - b.topFrac); val a = Math.toRadians(b.angle.toDouble()); val d = len * (1f - v[i])
        out[0] = b.leftFrac * w + (Math.sin(a) * d).toFloat(); out[1] = h * 1.02f - (Math.cos(a) * d).toFloat()
    }

    // landing points in px, worked out once per screen size (the bars' build pose never changes): per frame they cost
    // a pose object, a double sin and cos for every symbol
    private val tx = FloatArray(n); private val ty = FloatArray(n)
    private var tW = -1f; private var tH = -1f
    private fun targets(w: Float, h: Float) {
        if (w == tW && h == tH) return
        tW = w; tH = h
        val tp = FloatArray(2)
        for (i in 0 until n) { target(i, tp, w, h); tx[i] = tp[0]; ty[i] = tp[1] }
    }
    /** first symbol (in launch order) still in flight or waiting: the ones before it have all landed */
    private val order: IntArray = (0 until n).sortedBy { delay[it] + dur[it] }.toIntArray()
    private var firstLive = 0

    /** One frame (ms). True once fully built. */
    fun step(tMs: Float, dtMs: Float, forceFull: Boolean): Boolean {
        t = tMs
        // in landing order: stops at the first one still flying (no pass over the whole set every frame)
        while (firstLive < n && t >= delay[order[firstLive]] + dur[order[firstLive]]) {
            val i = order[firstLive++]
            landed[i] = true
            val f = fill[if (ps4 || first[i]) 0 else 1]; val c = v[i] * (BUILD_BINS - 1)
            for (b in maxOf(0, (c - 2).toInt())..minOf(BUILD_BINS - 1, (c + 2).toInt() + 1))
                f[b] = minOf(1f, f[b] + 0.12f * kotlin.math.exp(-((b - c) * (b - c)) / 2f))
        }
        val top = if (forceFull) 1f else ((t - (BUILD_MS - 320f)) / 320f).coerceIn(0f, 1f)
        if (top > 0f) { val e = top * top * (3f - 2f * top); for (f in fill) for (b in 0 until BUILD_BINS) f[b] = maxOf(f[b], e) }
        val a = 1f - kotlin.math.exp(-dtMs / (if (forceFull) 40f else 90f))
        var full = true
        for (k in 0..1) for (b in 0 until BUILD_BINS) {
            shown[k][b] += (fill[k][b] - shown[k][b]) * a
            if ((!ps4 || k == 0) && shown[k][b] < 0.995f) full = false
        }
        return full && (forceFull || t > BUILD_MS)
    }

    fun draw(canvas: android.graphics.Canvas, widthPx: Float, heightPx: Float, led: Color) {
        val k = widthPx / 1280f; val ky = heightPx / 720f
        targets(widthPx, heightPx)
        val batch = connectBatch; batch.n = 0
        // semi-tinted: white toward the console's light
        val cr = 1f + (led.red - 1f) * 0.45f; val cg = 1f + (led.green - 1f) * 0.45f; val cb = 1f + (led.blue - 1f) * 0.45f
        val col = argbOf(1f, cr * 255f, cg * 255f, cb * 255f) and 0x00FFFFFF
        for (j in firstLive until n) {
            val i = order[j]
            val u = ((t - delay[i]) / dur[i]).coerceIn(0f, 1f)
            if (u <= 0f || u >= 1f) continue
            val e = buildFly(u); val m = 1f - e
            // start just off the left / right edge (design units past the edge, scaled), at its height on this screen
            val x0 = if (sx[i] < 0f) sx[i] * k else widthPx + (sx[i] - 1280f) * k
            val y0 = sy[i] * ky
            val x = x0 + (tx[i] - x0) * e
            val y = y0 + (ty[i] - y0) * e + kotlin.math.sin(ph[i] + u * fr[i] * 3.14f) * wob[i] * k * m
            val land = if (u > 0.82f) { val q = (u - 0.82f) / 0.18f; 1f - q * q * (3f - 2f * q) } else 1f
            val fade = if (ps4) ((1f - v[i]) / 0.12f).coerceIn(0.25f, 1f) else (v[i] / 0.45f).coerceIn(0.2f, 1f)
            val alpha = minOf(1f, u * 4f) * land * fade
            if (alpha < 0.01f) continue
            val half = s[i] * 5.5f * k * (0.55f + 0.45f * land)
            batch.add(x, y, half, ((alpha * 255f).toInt().coerceIn(0, 255) shl 24) or col, 1 + sym[i])
        }
        batch.draw(canvas)
    }
}
private const val BUILD_BINS = 48
private const val BUILD_MS = 2100f
private val BuildFly = CubicBezierEasing(0.25f, 0.1f, 0.1f, 1f)
// the flight curve as a table (512 steps, interpolated): the bezier was solved again for every symbol every frame
private val BuildFlyLut = FloatArray(513) { BuildFly.transform(it / 512f) }
private fun buildFly(u: Float): Float {
    val p = u.coerceIn(0f, 1f) * 512f; val i = p.toInt().coerceAtMost(511); val f = p - i
    return BuildFlyLut[i] + (BuildFlyLut[i + 1] - BuildFlyLut[i]) * f
}

/** Remote Play: until when the reveal waits for the light bars to finish building (uptime ms; 0 = no wait). */
internal object ConnectBuild { @Volatile var holdUntil = 0L }
