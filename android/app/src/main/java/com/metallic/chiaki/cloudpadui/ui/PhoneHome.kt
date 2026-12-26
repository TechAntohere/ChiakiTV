package com.metallic.chiaki.cloudpadui.ui

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import coil.imageLoader
import com.metallic.chiaki.cloudpadui.data.Accounts
import com.metallic.chiaki.cloudpadui.data.CloudScrape
import com.metallic.chiaki.cloudpadui.data.ConceptLookup
import com.metallic.chiaki.cloudpadui.data.Console
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.Game
import com.metallic.chiaki.cloudpadui.data.GameBackdrops
import com.metallic.chiaki.cloudpadui.data.MenuMusic
import com.metallic.chiaki.cloudpadui.data.NowPlaying
import com.metallic.chiaki.cloudpadui.data.PlayBaseline
import com.metallic.chiaki.cloudpadui.data.PremiumAccess
import com.metallic.chiaki.cloudpadui.data.TrimTransparent
import com.metallic.chiaki.cloudpadui.data.genreLabel
import com.metallic.chiaki.cloudpadui.data.stableImageRequest
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.cloudplay.api.PsPlusPremium
import com.metallic.chiaki.trophy.TrophyMatcher
import com.metallic.chiaki.trophy.TrophyRepository
import com.metallic.chiaki.trophy.model.TrophyTitleSummary
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/* ---------- a game's art ---------- */

/** A game's pictures for the phone's pages, found and decoded before they're shown. */
internal data class PhoneArt(
    val game: RecentGame, val conceptId: Long?,
    /** the wide picture with everyone in it, and the one without the character */
    val cover: String? = null, val scene: String? = null,
    /** the character cut-out, only when it isn't much wider than tall */
    val figure: String? = null, val logo: String? = null, val square: String? = null,
    /** the cut-out's visible part, width to height; [figureCut]: it ends in a cut at the bottom instead of the character's feet */
    val figureAspect: Float = 1f, val figureCut: Boolean = false,
    val facts: PhoneFacts = PhoneFacts()
) { val wide: String? get() = cover ?: scene }

/** A game's words and numbers, shown together with its art. */
@Immutable
internal data class PhoneFacts(val description: String = "", val time: String? = null, val cups: String? = null,
                               /** its trophy lists by platform, the version played last first */ val lists: List<Pair<String, TrophyTitleSummary>> = emptyList())

private object PhoneArts {
    private val known = java.util.concurrent.ConcurrentHashMap<String, PhoneArt>()
    private val knownFacts = java.util.concurrent.ConcurrentHashMap<String, PhoneFacts>()
    // its own scope: a slow look-up goes on when the page stops waiting for it
    private val io = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    // play time and trophies are the account's
    private fun factsKey(e: RecentGame) = "${Accounts.epoch}|${e.key}"

    // the same words and numbers from the last time, on the phone: the app opens with them instead of waiting for PSN
    private fun saved(ctx: Context) = ctx.applicationContext.getSharedPreferences("phone_facts", Context.MODE_PRIVATE)
    private fun savedKey(e: RecentGame) = "${Accounts.mainId}|${e.key}"
    suspend fun remembered(ctx: Context, e: RecentGame): PhoneFacts? = withContext(Dispatchers.IO) { runCatching {
        val o = org.json.JSONObject(saved(ctx).getString(savedKey(e), null) ?: return@runCatching null)
        val lists = com.metallic.chiaki.trophy.TrophyService.deserializeTitles(o.getString("lists")); val on = o.getJSONArray("on")
        PhoneFacts(o.optString("description"), o.optString("time").ifBlank { null }, o.optString("cups").ifBlank { null },
            lists.takeIf { it.size == on.length() }.orEmpty().mapIndexed { i, t -> on.getString(i) to t })
    }.getOrNull() }
    private fun remember(ctx: Context, e: RecentGame, f: PhoneFacts) = runCatching {
        val p = saved(ctx); val edit = p.edit()
        if (p.all.size > 40) edit.clear()
        edit.putString(savedKey(e), org.json.JSONObject().put("description", f.description).put("time", f.time.orEmpty()).put("cups", f.cups.orEmpty())
            .put("on", org.json.JSONArray(f.lists.map { it.first })).put("lists", com.metallic.chiaki.trophy.TrophyService.serializeTitles(f.lists.map { it.second })).toString()).apply()
    }

    /** Its art with everything that goes with it, when all of it is known. */
    fun peek(e: RecentGame): PhoneArt? = known[e.key]?.let { a -> knownFacts[factsKey(e)]?.let { a.copy(game = e, facts = it) } }

    fun facts(ctx: Context, e: RecentGame, concept: Long?): kotlinx.coroutines.Deferred<PhoneFacts> {
        val key = factsKey(e); val clouds = e.clouds.toList(); val consoles = e.consoles.toList()
        return io.async {
            val description = async { concept?.let { c -> CloudScrape.peekDescription(c) ?: runCatching { CloudScrape.fetchDescription(ctx, c) }.getOrNull() }.orEmpty() }
            // the version played last first: its play time and trophies are the ones shown
            val last = if (clouds.size < 2) null else runCatching { GameBackdrops.playedPlatform(ctx, clouds.first().name) }.getOrNull()
            val versions = (clouds.sortedByDescending { it.platform.equals(last, ignoreCase = true) }.map { it.name to it.platform.uppercase() } +
                consoles.map { it.second.name to it.second.plat.uppercase() }).distinctBy { it.second }.ifEmpty { listOf(e.name to "PS5") }
            val time = async { runCatching { GameBackdrops.playMinutes(ctx, versions.first().first) }.getOrNull()?.takeIf { it > 0 }
                ?.let { m -> if (m < 60) "$m min" else "${m / 60} h" } }
            val all = runCatching { TrophyRepository(com.metallic.chiaki.common.Preferences(ctx)).fetchMyTrophyTitles() }.getOrNull().orEmpty()
            val lists = runCatching { versions.mapNotNull { (n, p) -> TrophyMatcher.findBestMatch(n, p, all)?.let { p to it } } }.getOrDefault(emptyList())
            val cups = lists.firstOrNull { it.first == versions.first().second }?.second?.takeIf { it.definedTrophies.total > 0 }
                ?.let { "${it.earnedTrophies.total}/${it.definedTrophies.total}" }
            // (what PSN didn't answer this time stays as it was)
            val old = remembered(ctx, e) ?: PhoneFacts()
            PhoneFacts(description.await().ifBlank { old.description }, time.await() ?: old.time, cups ?: old.cups, lists.distinctBy { it.second.npCommunicationId }.ifEmpty { old.lists })
                .also { knownFacts[key] = it; if (it != old) remember(ctx, e, it) }
        }
    }

    suspend fun concept(ctx: Context, e: RecentGame): Long? = recentConceptNow(e)
        ?: ConceptLookup.forTitle(ctx, e.consoles.firstNotNullOfOrNull { it.second.titleId })
        ?: e.clouds.firstNotNullOfOrNull { c -> c.storeProductId.ifBlank { c.productId }.takeIf { it.isNotBlank() } }?.let { pid ->
            CloudScrape.cachedConceptForProduct(ctx, pid) ?: runCatching { CloudScrape.conceptIdForProduct(ctx, pid) }.getOrNull() }

    fun square(e: RecentGame): String? = e.imageUrl ?: e.artKey?.let { com.metallic.chiaki.cloudpadui.data.artUri(it, "icon") }

    suspend fun resolve(ctx: Context, e: RecentGame, id: Long?): PhoneArt {
        known[e.key]?.let { return it.copy(game = e) }
        val a = id?.let { CloudScrape.peekArt(it) ?: runCatching { CloudScrape.fetchArt(ctx, it) }.getOrNull() }
        val cover = a?.coverUrl(W, H); val scene = a?.bg(W, H)
        val wide = if (cover == null && scene == null) recentWideArt(ctx, e) else null
        var aspect = 1f; var cut = false
        val figure = a?.heroUrl(1920)?.takeIf { scene != null }?.takeIf { url ->
            // a cut-out that's much wider than tall (a car, a crowd) would be a strip on an upright screen: the full picture then
            val d = (ctx.imageLoader.execute(figureRequest(ctx, url, id!!)) as? coil.request.SuccessResult)?.drawable
            if (d == null || d.intrinsicHeight <= 0) return@takeIf false
            aspect = d.intrinsicWidth.toFloat() / d.intrinsicHeight
            cut = (d as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { TrimFigure.endsInCut(it) } == true
            aspect in .3f..1.7f
        }
        val out = PhoneArt(e, id, cover ?: wide, scene, figure, a?.logoUrl(520), a?.masterUrl(900, 900) ?: square(e), aspect, cut)
        coroutineScope {
            out.logo?.let { launch { ctx.imageLoader.execute(heroLogoRequest(ctx, it, "$id")) } }
            (if (figure != null) scene else out.wide)?.let { launch { ctx.imageLoader.execute(wideRequest(ctx, it)) } }
        }
        // only when the store answered: a failed look-up is tried again the next time
        if (a != null) known[e.key] = out
        return out
    }

    private const val W = 2560; private const val H = 1440
    fun wideRequest(ctx: Context, url: String) = stableImageRequest(ctx, url, "phone-wide:${url.hashCode()}", W, H)
    fun figureRequest(ctx: Context, url: String, concept: Long) = stableImageRequest(ctx, url, "phone-figure-trimmed:$concept", 1920, 1920)
        .newBuilder().allowHardware(false).transformations(TrimFigure).build()
}

/** A character cut-out without the empty space around it: Sony's are square, with the character anywhere in them (WALL-E in
 *  the lower half), so it can only be placed by what's visible. */
private object TrimFigure : coil.transform.Transformation {
    override val cacheKey = "trimFigure"
    override suspend fun transform(input: android.graphics.Bitmap, size: coil.size.Size): android.graphics.Bitmap {
        val w = input.width; val h = input.height
        if (!input.hasAlpha() || w == 0 || h == 0) return input
        val row = IntArray(w); var l = w; var r = -1; var t = -1; var b = -1
        for (y in 0 until h) {
            input.getPixels(row, 0, w, 0, y, w, 1)
            // (its faint glow and dust don't count)
            val a = row.indexOfFirst { it ushr 24 > SEEN }; if (a < 0) continue
            l = minOf(l, a); r = maxOf(r, row.indexOfLast { it ushr 24 > SEEN }); if (t < 0) t = y; b = y
        }
        if (r < l || b < t) return input
        return android.graphics.Bitmap.createBitmap(input, l, t, r - l + 1, b - t + 1)
    }

    /** Whether its last lines are a wide solid edge, not the tip of a foot. */
    fun endsInCut(b: android.graphics.Bitmap): Boolean {
        if (b.config == android.graphics.Bitmap.Config.HARDWARE || b.height < 50) return false
        val row = IntArray(b.width); b.getPixels(row, 0, b.width, 0, b.height - 1 - b.height / 100, b.width, 1)
        return row.count { it ushr 24 > 128 } > b.width * .14f
    }

    private const val SEEN = 24
}

/** The art of [game] with its words, kept until the next game's is ready: everything about a game changes at once. */
@Composable
private fun rememberPhoneArt(game: RecentGame?): PhoneArt? {
    val ctx = LocalContext.current
    var art by remember { mutableStateOf(game?.let { PhoneArts.peek(it) }) }
    // again when a version of it turns up (the cloud list after the consoles'), and back from a stream (its play time, its trophies)
    LaunchedEffect(game?.key, game?.clouds?.size, game?.consoles?.size, Accounts.epoch, HomeWidgetData.returns) {
        if (game == null) { art = null; return@LaunchedEffect }
        if (art != null && art?.game?.key != game.key) delay(130)   // swiping along the row: only where it rests
        PhoneArts.peek(game)?.let { art = it }
        val opening = !AppOpen.contentReady
        coroutineScope {
            // a slow connection: the game's name and its tile's picture meanwhile
            val early = launch { delay(if (opening) 2100 else 1100); if (art?.game?.key != game.key) art = PhoneArt(game, recentConceptNow(game), square = PhoneArts.square(game)) }
            val id = PhoneArts.concept(ctx, game)
            val facts = PhoneArts.facts(ctx, game, id)
            val a = PhoneArts.resolve(ctx, game, id)
            // the app opening: with what was known the last time, the new numbers follow
            val now = (if (opening) PhoneArts.remembered(ctx, game) else null) ?: kotlinx.coroutines.withTimeoutOrNull(if (opening) 1600 else 700) { facts.await() }
            early.cancel()
            // the words are late: the picture doesn't wait any longer for them
            if (now == null && (art?.game?.key != game.key || art?.logo != a.logo)) art = a
            if (now != null) art = a.copy(facts = now)
            val fresh = facts.await()
            if (fresh != now) art = a.copy(facts = fresh)
        }
    }
    return art
}

/** The full-screen art of the tab on show, its shades, and Remote Play's light where there's none. */
@Composable
private fun PhoneBackdrop(art: PhoneArt?, figure: Boolean, wide: Boolean, /** Home sideways: the still dark room */ room: Boolean, /** a stream's closing animation is playing: the wave it lands in */ wave: Boolean, /** the library's sparkles over the light */ sparkles: Boolean, scroll: () -> Float) {
    val ctx = LocalContext.current
    val size = LocalPhone.current ?: return
    // a stream closing: only the wave behind its animation, from the very first frame
    val closing = wave && CloseDissolve.uiHidden
    val shadeIn = animateFloatAsState(if (art != null) 1f else 0f, tween(480, easing = PhoneEase), label = "shade")
    LaunchedEffect(sparkles) { android.util.Log.i("PhoneHome", "Remote Play particles ${if (sparkles) "on" else "off"}") }
    val shade = remember(closing) { object { val value get() = if (closing) 0f else shadeIn.value } }
    // the character is a layer of its own: it moves a little as the phone does, or as the controller in your hands
    val tilt = rememberPhoneTilt(art?.figure != null && !closing)
    Box(Modifier.fillMaxSize().background(PhoneInk)) {
        val lightOn by remember(shade) { derivedStateOf { shade.value < 1f } }
        val waveIn = animateFloatAsState(if (wave) 1f else 0f, tween(900, easing = PhoneEase), label = "wave")
        val waveOn by remember { derivedStateOf { waveIn.value > 0f } }
        val waveOnly by remember { derivedStateOf { waveIn.value >= 1f } }
        val roomIn = animateFloatAsState(if (room) 1f else 0f, tween(420, easing = PhoneEase), label = "room")
        val roomOn by remember { derivedStateOf { roomIn.value > 0f } }
        val roomOnly by remember { derivedStateOf { roomIn.value >= 1f } }
        if (lightOn && !(waveOnly || roomOnly || closing)) PhoneLight()
        // (kept, undrawn, under a game's art: its picture is big, and loading it again held up the way back to the widgets)
        if (roomOn && !(waveOnly || closing)) Box(Modifier.fillMaxSize().graphicsLayer { alpha = roomIn.value }.drawWithContent { if (lightOn) drawContent() }) { RoomStill() }
        if (lightOn && (waveOn || closing)) Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (closing) 1f else waveIn.value }) {
            Box(Modifier.fillMaxSize().homePage(Color.Transparent, 0f, 0f, 0f, 0f))
            PhoneWaveScale { RpBackdrop(0xFF2A6BFF, 0, false, com.metallic.chiaki.cloudpadui.data.HomeLayout.background) }
        }
        androidx.compose.animation.AnimatedVisibility(sparkles && !closing, enter = fadeIn(tween(420, easing = PhoneEase)), exit = fadeOut(tween(300, easing = PhoneEase))) {
            ParticleField(flowX = 1f, slant = 0.18f, ribbonAlpha = 0f, strandAlpha = 0f, sparkleGain = 1.6f)
        }
        // each picture with the tab it was for: held upright Cloud's sits lower than Home's, and the one fading out must stay
        // as it was (it changed to the other kind the moment the tab did: a reload just before the switch)
        if (!closing) AnimatedContent(art?.let { it to figure }, Modifier.fillMaxSize().graphicsLayer { translationY = if (wide) 0f else -.45f * scroll() },
            transitionSpec = {
                (fadeIn(tween(420, easing = PhoneEase)) + scaleIn(tween(420, easing = PhoneEase), 1.025f)) togetherWith fadeOut(tween(500, delayMillis = 60, easing = PhoneEase)) using null
            }, contentKey = { it?.let { (a, f) -> a.game.key + (a.wide != null) + f } }, label = "phoneArt") { shown ->
            Box(Modifier.fillMaxSize()) {
                val (a, figure) = shown ?: return@Box
                when {
                    // (sideways a game without a cut-out keeps its cover, the character painted in)
                    wide && (a.figure == null || a.scene == null || a.conceptId == null) -> (a.cover ?: a.scene)?.let {
                        AsyncImage(PhoneArts.wideRequest(ctx, it), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = BiasAlignment(0f, -.4f))
                    } ?: SquareArt(a, size, true)
                    a.figure != null && a.scene != null && a.conceptId != null -> {
                        // (both raised a little: the game's name and buttons take the lower half)
                        if (wide) AsyncImage(PhoneArts.wideRequest(ctx, a.scene), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = BiasAlignment(0f, -.4f))
                        else AsyncImage(PhoneArts.wideRequest(ctx, a.scene), null, Modifier.fillMaxWidth().offset(y = size.h * -.05f).height(size.h * .97f),
                            contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                        val drift = rememberInfiniteTransition(label = "drift").animateFloat(-1f, 1f,
                            infiniteRepeatable(tween(13_000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "drift")
                        // as wide as the screen and a touch more, by what's visible of it. One that ends in a cut reaches down into
                        // the dark and fades out there; one that floats keeps its feet, near the top
                        // (an outstretched pose, Miles Morales', runs off the sides: fitted between them it was small)
                        // (wide enough that neither the sway nor the phone's tilt brings its sides in)
                        // sideways it stands right of the middle, clear of the game's name: a cut one down to the screen's bottom edge,
                        // behind the row of games, one with feet above it
                        val fw = if (wide) minOf(size.w * .62f, size.h * (if (a.figureCut) .98f else .66f) * a.figureAspect)
                            else minOf(size.w * if (a.figureAspect > 1.45f) 1.35f else 1.12f, size.h * .56f * a.figureAspect)
                        val fh = fw / a.figureAspect
                        // Cloud has no widgets: everything there sits lower
                        val low = if (figure) size.h * .045f else 0.dp
                        val top = if (wide) (if (a.figureCut) minOf(size.h - fh, size.h * .16f) else size.h * .07f) else low + if (a.figureCut) (size.h * .54f - fh).coerceIn(size.h * .065f, size.h * .15f) else size.h * .075f
                        // the scene goes dark behind that fade: a bright sky would shine through the character
                        if (a.figureCut && !wide) Box(Modifier.fillMaxSize().drawBehind {
                            drawRect(Brush.verticalGradient(0f to PhoneInk.copy(alpha = 0f), .5f to PhoneInk.copy(alpha = .4f), 1f to PhoneInk.copy(alpha = .86f),
                                startY = (top + fh * .45f).toPx(), endY = (top + fh * .97f).toPx()))
                        })
                        Box((if (wide) Modifier.align(Alignment.TopStart).offset(x = size.w * .66f - fw / 2) else Modifier.align(Alignment.TopCenter)).padding(top = top).requiredSize(fw, fh)
                            .graphicsLayer {
                                translationX = drift.value * 5.dp.toPx() + tilt.x * 16.dp.toPx()
                                translationY = -drift.value * 4.dp.toPx() + tilt.y * 11.dp.toPx()
                            }) {
                            AsyncImage(PhoneArts.figureRequest(ctx, a.figure, a.conceptId), null,
                                Modifier.fillMaxSize().then(if (!a.figureCut) Modifier else Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                                    drawContent()
                                    // eased, so no line shows where it starts or ends
                                    drawRect(Brush.verticalGradient(.62f to Color.Black, .71f to Color.Black.copy(alpha = .84f), .8f to Color.Black.copy(alpha = .5f),
                                        .89f to Color.Black.copy(alpha = .16f), .97f to Color.Transparent), blendMode = BlendMode.DstIn)
                                }), contentScale = ContentScale.Fit, alignment = Alignment.TopCenter)
                        }
                    }
                    // the store's covers have their characters right of the middle, for the words at the left: the crop follows them.
                    // Further right than this cuts off the ones nearer the middle
                    a.wide != null -> AsyncImage(PhoneArts.wideRequest(ctx, a.wide!!), null, Modifier.fillMaxWidth().offset(y = size.h * -.045f).height(size.h * .86f),
                        contentScale = ContentScale.Crop, alignment = BiasAlignment(.32f, -1f))
                    else -> SquareArt(a, size, false)
                }
            }
        }
        Box(Modifier.fillMaxSize().drawBehind {
            val k = shade.value
            if (k <= 0f) return@drawBehind
            if (wide) {
                drawRect(Brush.verticalGradient(0f to Color(0x800A0C12), .24f to Color(0x000A0C12)), alpha = k)
                drawRect(Brush.horizontalGradient(0f to Color(0xC70A0E18), .36f to Color(0x570A0E18), .62f to Color(0x000A0E18)), alpha = k)
                drawRect(Brush.verticalGradient(.34f to PhoneInk.copy(alpha = 0f), .52f to PhoneInk.copy(alpha = .34f), .72f to PhoneInk.copy(alpha = .82f), 1f to PhoneInk.copy(alpha = .97f)), alpha = k)
            } else {
                drawRect(Brush.verticalGradient(0f to Color(0x9E0A0C12), .07f to Color(0x3D0A0C12), .15f to Color(0x000A0C12)), alpha = k)
                drawRect(Brush.verticalGradient(.36f to PhoneInk.copy(alpha = 0f), .43f to PhoneInk.copy(alpha = .14f), .51f to PhoneInk.copy(alpha = .42f),
                    .59f to PhoneInk.copy(alpha = .72f), .67f to PhoneInk.copy(alpha = .9f), .75f to PhoneInk.copy(alpha = .975f), .85f to PhoneInk), alpha = k)
                val sd = (scroll() / 380.dp.toPx()).coerceIn(0f, 1f)
                if (sd > 0f) drawRect(PhoneInk, alpha = .86f * sd * k)
            }
        })
    }
}

/** A game with only its tile's picture: that picture sharp over itself blurred. */
@Composable
private fun BoxScope.SquareArt(a: PhoneArt, size: PhoneSize, wide: Boolean) {
    val url = a.square ?: return
    val ctx = LocalContext.current
    // decoded tiny, so it's soft on every Android version (Modifier.blur needs 12)
    AsyncImage(remember(url) { stableImageRequest(ctx, url, "phone-soft:${url.hashCode()}", 24, 24).newBuilder().diskCacheKey("phone-square:${url.hashCode()}").build() }, null,
        Modifier.fillMaxSize().graphicsLayer { scaleX = 1.2f; scaleY = 1.2f; alpha = .8f }, contentScale = ContentScale.Crop)
    if (!wide) AsyncImage(remember(url) { stableImageRequest(ctx, url, "phone-square:${url.hashCode()}", 1080, 1080) }, null,
        Modifier.align(Alignment.TopCenter).padding(top = 78.dp).size(size.w)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0f to Color.Transparent, .14f to Color.Black, .7f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            }, contentScale = ContentScale.Crop)
}

/* ---------- a game's words ---------- */

private fun genresOf(e: RecentGame, index: ScrapedIndex): String {
    val c = e.clouds.firstOrNull()
    val meta = index.find(c?.conceptId?.ifBlank { null } ?: recentConceptNow(e)?.toString().orEmpty(), c?.productId.orEmpty(), e.name)
    return (c?.genres.orEmpty().ifEmpty { meta?.genres.orEmpty() }).take(2).joinToString(" · ") { genreLabel(it) }
}

@Composable
private fun PhoneTags(a: PhoneArt, genre: String?, center: Boolean) {
    val e = a.game
    val h = if (center) 23.dp else 20.dp
    val k = h / 24.dp
    Row(Modifier.fillMaxWidth().height(h), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, if (center) Alignment.CenterHorizontally else Alignment.Start)) {
        if (e.tag.platforms.isNotEmpty()) SplitPlatformTag(e.tag.platforms, scale = k)
        if (licenseOf(e.clouds) == com.metallic.chiaki.cloudplay.model.GameLicense.PLUS) PlusTag(k)
        a.facts.time?.let { PhonePlayTag(Ic.clock, it, h) }
        a.facts.cups?.let { PhonePlayTag(Ic.trophy, it, h) }
        if (!genre.isNullOrBlank()) Text(genre, Modifier.padding(start = 4.dp), style = phoneText(13f, 17f, 500, Color(0xFFE8EAED), OverArt), maxLines = 1)
    }
}

/** The game's logo, or its name when the store has none. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhoneLogo(a: PhoneArt, modifier: Modifier, center: Boolean, /** at the left: standing on what's under it */ low: Boolean = false) {
    val ctx = LocalContext.current
    val at = if (center) Alignment.BottomCenter else if (low) Alignment.BottomStart else Alignment.CenterStart
    Box(modifier, contentAlignment = at) {
        if (a.logo != null) AsyncImage(heroLogoRequest(ctx, a.logo, "${a.conceptId}"), a.game.name, Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit, alignment = at)
        else Text(versionlessName(a.game.name), style = phoneText(27f, 31f, 800, shadow = OverArt).copy(textAlign = if (center) TextAlign.Center else TextAlign.Start),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** There's more than one way to play it (Remote Play or Stream, PS5 or PS4, one console or another): playing it opens a window that
 *  asks which, so a stray tap can't start it. Only the others get the frosted play button. The Cloud tab only streams. */
private val RecentGame.asksFirst: Boolean get() = if (key.startsWith("cloud:")) clouds.size > 1 else consoles.size + clouds.size > 1

/** On a console, and in the cloud only as a PS5 version while those can't be streamed: Home's main button goes straight back into
 *  it on the console. (Its tile, the library and the search still offer the cloud.) */
private val RecentGame.consoleOnly: Boolean get() = consoles.isNotEmpty() && clouds.isNotEmpty() && clouds.none { com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(it.platform) }

/** What the main button says for a game, and whether something is in the way of streaming it. */
private fun actionOf(e: RecentGame): Pair<String, Boolean> = when {
    e.consoles.isNotEmpty() && (e.clouds.isEmpty() || e.consoleOnly) -> "Remote Play" to false
    e.consoles.isNotEmpty() -> "Play" to false
    e.clouds.firstOrNull()?.plusLocked == true -> "PS Plus Required" to true
    PremiumAccess.access == PsPlusPremium.Access.UPGRADE -> "Upgrade to Premium" to true
    PremiumAccess.access == PsPlusPremium.Access.NONE -> "PS Plus Premium Required" to true
    else -> "Stream" to false
}

/** The main button and, beside it, the game's trophies (when it has a list). They change with the art above, not before it. */
@Composable
private fun HeroActions(e: RecentGame, art: PhoneArt?, modifier: Modifier, req: FocusRequester, onFocus: () -> Unit, height: Dp = 44.dp, onPlay: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx.findActivity()
    val scope = rememberCoroutineScope()
    val prefs = remember { com.metallic.chiaki.common.Preferences(ctx) }
    val shown = if (art == null || art.game.key == e.key) e else art.game
    val now = art?.facts?.lists.orEmpty()
    // the last ones stay while the button folds away
    val kept = remember { arrayOf(now) }
    if (now.isNotEmpty()) kept[0] = now
    var opening by remember { mutableStateOf(false) }
    val (text, locked) = actionOf(shown)
    Row(modifier.graphicsLayer { alpha = if (art == null) 0f else 1f }, verticalAlignment = Alignment.CenterVertically) {
        PhoneButton(text, Modifier.weight(1f).focusRequester(req), icon = if (locked) Ic.cloudLock else null, height = height, onFocus = onFocus, onClick = onPlay)
        androidx.compose.animation.AnimatedVisibility(now.isNotEmpty() && activity != null, enter = androidx.compose.animation.expandHorizontally(tween(280, easing = PhoneEase)) + fadeIn(tween(280)),
            exit = androidx.compose.animation.shrinkHorizontally(tween(240, easing = PhoneEase)) + fadeOut(tween(160))) { PhoneRound(Ic.trophy, "Trophies", Modifier.padding(start = 10.dp), size = height, iconSize = height * .45f, fill = Color(0x24FFFFFF), onFocus = onFocus) {
            val lists = kept[0]
            if (activity == null) return@PhoneRound
            fun show(t: TrophyTitleSummary) { if (!opening) { opening = true; scope.launch { TrophyGames.openGame(activity, prefs, t); opening = false } } }
            if (lists.size < 2) show(lists[0].second)
            else {
                val name = versionlessName(shown.name)
                showCloudPadDialog(activity, title = name, message = "Which version's trophies do you want to see?",
                    primary = DialogAction(lists[0].first, Ic.trophy) { show(lists[0].second) }, secondary = DialogAction(lists[1].first, Ic.trophy) { show(lists[1].second) },
                    game = DialogGame(name, art?.conceptId))
            }
        } }
    }
}

/* ---------- the tabs ---------- */

/** What the pages need from Home. */
internal class PhoneActions(
    val play: (RecentGame) -> Unit,
    /** on its console, without asking about the cloud */ val remotePlay: (RecentGame) -> Unit,
    val quickLaunch: (Console, Game) -> Unit,
    val connect: (Console, Game?) -> Unit, val wake: (Console) -> Unit, val removeConsole: (Console) -> Unit,
    val removeCloud: (RecentGame) -> Unit, val library: () -> Unit, val search: () -> Unit,
    val menu: () -> Unit, val addConsole: () -> Unit, val signIn: () -> Unit
)

@Composable
internal fun PhoneHome(
    hf: HomeFocus, tab: Tab, onTab: (Tab) -> Unit,
    consoles: List<Console>, consoleGames: Map<String, List<Game>>, focusedConsole: String, onConsole: (String) -> Unit,
    controllers: List<ControllerUi>, avatar: String, prefs: com.metallic.chiaki.common.Preferences,
    recent: List<RecentGame>, cloud: List<RecentGame>, cloudCount: String, cloudAny: Boolean,
    /** a page or window is over Home: nothing behind it takes the controller */
    covered: Boolean, act: PhoneActions
) {
    val size = LocalPhone.current ?: return
    val wide = size.wide
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // the game on show in each tab: the first until one is picked
    var homeKey by rememberSaveableKey(); var cloudKey by rememberSaveableKey()
    // Home sideways opens with nothing picked, over the still dark room; a game's art only once that game is
    val homeGame = if (wide) recent.firstOrNull { it.key == homeKey } else recent.firstOrNull()
    fun unpick() { if (homeKey != null) { homeKey = null; MenuMusic.leave(ctx, "home") } }
    // turned upright, Home is on the last game again: the one picked sideways goes, its music with it
    LaunchedEffect(wide) { if (!wide) { homeKey = null; MenuMusic.leave(ctx, "home") } }
    // a stream just closed: nothing picked, so the closing animation has the wave it flows into
    LaunchedEffect(CloseDissolve.tick, CloseDissolve.uiHidden) { if (CloseDissolve.uiHidden) unpick() }
    androidx.activity.compose.BackHandler(enabled = wide && tab == Tab.Home && homeGame != null && !covered) { unpick() }
    val cloudGame = cloud.firstOrNull { it.key == cloudKey } ?: cloud.firstOrNull()
    val homeArt = rememberPhoneArt(homeGame); val cloudArt = rememberPhoneArt(cloudGame)
    val homeGrid = rememberLazyGridState(); val cloudGrid = rememberLazyGridState()
    val homeSpot = remember { TileSpot() }; val cloudSpot = remember { TileSpot() }
    val px = LocalDensity.current
    fun LazyGridState.y(): Float = if (firstVisibleItemIndex == 0) firstVisibleItemScrollOffset.toFloat() else with(px) { 2000.dp.toPx() }
    val scroll = { when (tab) { Tab.Home -> homeGrid.y(); Tab.Cloud -> cloudGrid.y(); else -> 0f } }
    val scraped by produceState(CloudScrape.peek().orEmpty()) { value = runCatching { CloudScrape.fetch(ctx) }.getOrDefault(emptyList()) }
    val index = remember(scraped) { ScrapedIndex.of(scraped) }
    val art = when (tab) { Tab.Home -> homeArt; Tab.Cloud -> cloudArt; else -> null }
    val first = remember { FocusRequester() }

    // the app opening: Home shows once what's on it is in, instead of filling in piece by piece: the last game's art, words and
    // buttons, and the widgets (these for 1 s at most, everything for 2.4 s). Then it all comes up together
    val lead = recent.firstOrNull()
    var widgetsLate by remember { mutableStateOf(false) }
    val widgetsIn = widgetsLate || HomeWidgetData.signedOut || 
        // (upright the friends are past the edge of the screen; the last game and the trophies can be the saved ones)
        ((!wide || HomeWidgetData.friends != null) && HomeWidgetData.trophies != null && (HomeWidgetData.lastPlayedLoaded || HomeWidgetData.lastPlayed != null))
    val allIn = tab != Tab.Home || (widgetsIn && if (lead == null) !Accounts.signedIn else wide || homeArt?.game?.key == lead.key)
    val openedAt = remember { android.os.SystemClock.elapsedRealtime() }
    fun opened(what: String) = android.util.Log.i("PhoneOpen", "$what after ${android.os.SystemClock.elapsedRealtime() - openedAt} ms (app started ${android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()} ms ago)")
    LaunchedEffect(Unit) {
        if (AppOpen.contentReady) return@LaunchedEffect
        delay(1000); widgetsLate = true; delay(1400)
        if (!AppOpen.contentReady) { opened("not everything in, opening anyway"); AppOpen.contentReady = true }
    }
    if (!AppOpen.contentReady) {
        LaunchedEffect(lead != null) { if (lead != null) opened("game list") }
        LaunchedEffect(widgetsIn) { if (widgetsIn) opened("widgets") }
        LaunchedEffect(homeArt != null) { if (homeArt != null) opened("art") }
    }
    // (a moment more: the lists come in one after another and can still change which game is first, or how it plays)
    LaunchedEffect(allIn, lead?.key, lead?.clouds?.size, lead?.consoles?.size) { if (allIn && !AppOpen.contentReady) { delay(120); opened("everything in"); AppOpen.contentReady = true } }

    // the widget leaves its picture out when the same game is already behind Home
    val sameAsWidget = tab == Tab.Home && homeGame != null && HomeWidgetData.widgetLastPlayed?.name?.let {
        PlayBaseline.norm(versionlessName(it)) == PlayBaseline.norm(versionlessName(homeGame.name)) } == true
    SideEffect { HomeArtBehind.shown = tab == Tab.Home && homeArt != null; HomeArtBehind.sameAsWidget = sameAsWidget }

    fun music(e: RecentGame, from: String) = MenuMusic.focus(ctx, e.titleId(), e.name, from, e.ps4Id())
    fun frontHome(e: RecentGame) { if (homeKey != e.key) { homeKey = e.key; music(e, "home") } }
    // (which game is on show is looked up at the moment of the pick. The row keeps the first copy of this function it gets, all
    // copies count as equal: with [cloudGame] in it, the game the tab opened on could never be picked again)
    val cloudNow by rememberUpdatedState(cloud)
    fun frontCloud(e: RecentGame) {
        val on = cloudNow.firstOrNull { it.key == cloudKey } ?: cloudNow.firstOrNull()
        if (on?.key != e.key) { cloudKey = e.key; music(e, "cloud") }
    }
    // Cloud sideways opens with a game already on show, which nobody selected: its song starts with the tab. Only while the app
    // is in front, and not over a stream still playing in its small window
    val life = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    val cloudShown by rememberUpdatedState(cloudGame)
    if (wide && tab == Tab.Cloud && !covered) LaunchedEffect(cloudGame?.key) {
        life.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            if (com.metallic.chiaki.stream.DualSenseFeedbackFanOut.active?.running != true) cloudShown?.let { music(it, "cloud") }
        }
    }

    // a controller picked up, or something over Home closed: the selector on the page's first button
    // (turned too: the page is laid out anew)
    LaunchedEffect(hf.restoreTick, PhoneUi.touching, tab, covered, wide) {
        if (PhoneUi.touching || covered) return@LaunchedEffect
        // upright and scrolled down to the games: on the one selected last, or the one in the middle. (The page's button is far
        // above: selecting it threw the page back to its top each time the controller was picked up or a menu closed)
        val spot = if (wide) null else when (tab) { Tab.Home -> homeSpot; Tab.Cloud -> cloudSpot; else -> null }
        val at = if (tab == Tab.Home) homeGrid else cloudGrid
        val stay = spot != null && at.firstVisibleItemIndex > 0
        if (stay) spot!!.settle(at)
        repeat(12) { withFrameNanos { }; if (runCatching { (if (stay) spot!!.req(spot.index) else first).requestFocus() }.isSuccess && it > 3) return@LaunchedEffect }
    }

    // Upright the picture and the bar lie over a page that scrolls under them, so for a press up or down they were often the
    // nearest thing on the screen and the selector went to them instead of a game. The page moves the selector itself there
    // ([steer]); it gets to the picture from the page's top and to the bar from its last games.
    val guided = !wide && when (tab) { Tab.Home -> recent.isNotEmpty(); Tab.RemotePlay -> consoles.isNotEmpty(); else -> cloudGame != null }
    val rim = remember { Rim() }
    SideEffect { rim.tab = tab.ordinal }
    /** Back into the page: from the bar to the game it was reached from, from the picture to the page's first button. */
    fun page(fromBar: Boolean) {
        if (tab == Tab.RemotePlay) return rim.remote(fromBar)
        val spot = when (tab) { Tab.Home -> homeSpot; Tab.Cloud -> cloudSpot; else -> null }
        val at = if (tab == Tab.Home) homeGrid else cloudGrid
        if (spot != null && fromBar && at.layoutInfo.visibleItemsInfo.any { it.index == spot.index + 1 } && runCatching { spot.req(spot.index).requestFocus() }.isSuccess) return
        if (spot != null && at.firstVisibleItemIndex > 0) { spot.settle(at); if (runCatching { spot.req(spot.index).requestFocus() }.isSuccess) return }
        runCatching { first.requestFocus() }
    }

    Box(Modifier.fillMaxSize()) {
        PhoneBackdrop(art.takeIf { AppOpen.contentReady }, figure = tab == Tab.Cloud, wide = wide, room = wide && tab == Tab.Home,
            wave = wide && (CloseDissolve.uiHidden || CloseDissolve.current != null),
            sparkles = tab == Tab.RemotePlay && com.metallic.chiaki.cloudpadui.data.DebugFlags.remoteSparkles, scroll = scroll)
        PhoneLoading(wide)
        Box(Modifier.fillMaxSize().appOpenReveal().dissolveReveal()) {
            AnimatedContent(tab, Modifier.fillMaxSize(), transitionSpec = {
                val d = if (targetState.ordinal > initialState.ordinal) 1 else -1
                val by = with(px) { 28.dp.roundToPx() }
                (slideInHorizontally(tween(340, easing = PhoneEase)) { d * by } + fadeIn(tween(340, easing = PhoneEase))) togetherWith
                    (slideOutHorizontally(tween(240, easing = PhoneEase)) { -d * by } + fadeOut(tween(160, easing = PhoneEase))) using null
            }, label = "phoneTab") { t ->
                when (t) {
                    Tab.Home -> if (recent.isEmpty()) PhoneWelcome(consoles, controllers, prefs, first, act)
                        else if (wide) WideHome(homeArt, homeGame, index, recent, first, { PhoneWidgets(consoles, controllers, prefs, { onTab(Tab.RemotePlay) }, act.menu, homeGame) }, ::frontHome, ::unpick, act.play)
                        else TallPage(homeGrid, homeSpot, homeArt, homeGame ?: recent.first(), index, recent, remember(recent) { recent.associate { it.key to it.phoneTile() } }, 74.dp, first,
                            title = "Recently played", sub = "Consoles and cloud", onAll = null,
                            widgets = { PhoneWidgets(consoles, controllers, prefs, { onTab(Tab.RemotePlay) }, act.menu) }, onPlay = { e -> if (e.consoleOnly) act.remotePlay(e) else act.play(e) }, onTile = act.play, twoTaps = true, onRemove = null, rim = rim)
                    Tab.RemotePlay -> PhoneRemotePlay(wide, consoles, consoleGames, focusedConsole, onConsole, first, rim, act)
                    Tab.Cloud -> {
                        val keys = remember(consoleGames) { remotePlayKeys(consoleGames) }
                        val tiles = remember(cloud, keys) { cloud.associate { e -> e.key to e.phoneTile(remote = e.clouds.any { isRemotePlayable(it, keys) }).copy(cloud = false) } }
                        if (cloudGame == null) PhoneCloudEmpty(cloudAny, first, act)
                        else if (wide) WideCloud(cloudArt, cloudGame, index, cloud, tiles, cloudCount, first, ::frontCloud, act)
                        else TallPage(cloudGrid, cloudSpot, cloudArt, cloudGame, index, cloud, tiles, 80.dp, first,
                            title = "Your games", sub = cloudCount, onAll = null, widgets = null, onPlay = act.play,
                            onTile = act.play, twoTaps = true, onRemove = act.removeCloud,
                            onDetails = { e -> frontCloud(e); scope.launch { cloudGrid.animateScrollToItem(0) } }, rim = rim)
                    }
                }
            }
            if (!wide) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(158.dp)
                .background(Brush.verticalGradient(0f to PhoneInk.copy(alpha = 0f), .45f to PhoneInk.copy(alpha = .7f), 1f to PhoneInk.copy(alpha = .96f))))
            Row(Modifier.align(Alignment.TopEnd).padding(top = size.pageTop - 2.dp, end = if (wide) size.pageEnd + 12.dp else 20.dp).height(42.dp)
                    .focusProperties { canFocus = !guided || rim.top }.onFocusChanged { if (!it.hasFocus) rim.top = false }
                    .steer(guided) { way ->
                        when (way) {
                            Way.Down -> page(false)
                            Way.Left -> if (tab == Tab.RemotePlay) runCatching { rim.add.requestFocus() }
                            Way.Right -> runCatching { rim.avatar.requestFocus() }
                            Way.Up -> {}
                        }
                        true
                    },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.animation.AnimatedVisibility(tab == Tab.RemotePlay, enter = fadeIn(tween(240)), exit = fadeOut(tween(160))) {
                    PhoneRound(com.pylux.stream.R.drawable.ic_add, "Add console", Modifier.focusRequester(rim.add), size = 42.dp, iconSize = 22.dp, onClick = act.addConsole)
                }
                PhoneAvatar(avatar, Modifier.focusRequester(rim.avatar), size = 42.dp, onClick = act.menu)
            }
            PhoneBar(tab.ordinal, wide, Modifier.focusProperties { canFocus = !guided || rim.bottom }.onFocusChanged { if (!it.hasFocus) rim.bottom = false }
                // (left and right along the bar only: a game beside or over it isn't next to it)
                .steer(guided) { way -> when (way) { Way.Up -> { page(true); true }; Way.Down -> true; else -> { rim.along(if (way == Way.Left) -1 else 1); true } } }, rim::slot, onSearch = act.search, onTab = { i ->
                val to = Tab.values()[i]
                if (to != tab) onTab(to)
                // the tab you're on: back to its top
                else if (wide && to == Tab.Home) unpick()
                else scope.launch { when (to) { Tab.Home -> homeGrid.animateScrollToItem(0); Tab.Cloud -> cloudGrid.animateScrollToItem(0); else -> {} } }
            })
        }
    }
}

@Composable
private fun rememberSaveableKey(): MutableState<String?> = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }

/** The tile of an upright page's games the selector is on, or was last. */
private class TileSpot {
    private val reqs = HashMap<Int, FocusRequester>()
    fun req(i: Int): FocusRequester = reqs.getOrPut(i) { FocusRequester() }
    var index by mutableIntStateOf(0)
    /** the selector is on a tile (or on its way to one) */
    var on = false
    private var coming: kotlinx.coroutines.Job? = null

    /** On tile [i]'s own modifier. */
    fun mark(i: Int): Modifier = Modifier.focusRequester(req(i)).onFocusChanged { if (it.hasFocus) { coming?.cancel(); index = i; on = true } else if (index == i) on = false }

    /** The selector to tile [i]; one that isn't laid out yet takes it as soon as the page has scrolled there. */
    fun go(i: Int, grid: LazyGridState, lead: Int, follow: RowFollow, scope: kotlinx.coroutines.CoroutineScope) {
        coming?.cancel()
        index = i
        follow.to(i, scope)
        fun take() = grid.layoutInfo.visibleItemsInfo.any { it.index == i + lead } && runCatching { req(i).requestFocus() }.isSuccess
        if (!take()) coming = scope.launch { repeat(60) { withFrameNanos { }; if (take()) return@launch } }
    }

    /** A press on a tile of a two-wide page of [count] games: true = done with here. Past the first row: [up], past the last: [down]. */
    fun step(way: Way, count: Int, grid: LazyGridState, lead: Int, follow: RowFollow, scope: kotlinx.coroutines.CoroutineScope, up: () -> Unit, down: () -> Unit) {
        val i = index
        val to = when (way) {
            Way.Left -> if (i % 2 == 1) i - 1 else return
            Way.Right -> if (i % 2 == 0 && i + 1 < count) i + 1 else return
            Way.Up -> if (i >= 2) i - 2 else { coming?.cancel(); return up() }
            // (an odd number of games: from the right of the last full row to the last one)
            Way.Down -> if (i + 2 < count) i + 2 else if (i / 2 < (count - 1) / 2) count - 1 else return down()
        }
        go(to, grid, lead, follow, scope)
    }

    /** Where the selector goes when it comes back: that tile if it's still on the screen, else the one nearest the middle. */
    fun settle(grid: LazyGridState) {
        val info = grid.layoutInfo
        val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2
        fun off(it: androidx.compose.foundation.lazy.grid.LazyGridItemInfo) = kotlin.math.abs(it.offset.y + it.size.height / 2 - middle)
        val games = info.visibleItemsInfo.filter { it.index > 0 }
        if (games.any { it.index == index + 1 && off(it) < info.viewportSize.height / 3 }) return
        games.minByOrNull { off(it) }?.let { index = it.index - 1 }
    }
}

/** What lies over an upright page: your picture (and Add console) at its top, the bar at its bottom. A controller gets there
 *  only when the page sends it ([top], [bottom]: they can take the selector). */
private class Rim {
    var top by mutableStateOf(false)
    var bottom by mutableStateOf(false)
    /** the tab on show: where the selector lands on the bar */
    var tab = 0
    /** Remote Play's own way back into its page (true: from the bar) */
    var remote: (Boolean) -> Unit = {}
    val avatar = FocusRequester(); val add = FocusRequester()
    private val slots = List(4) { FocusRequester() }
    private var at = 0
    fun slot(i: Int): Modifier = Modifier.focusRequester(slots[i]).onFocusChanged { if (it.hasFocus) at = i }
    fun along(by: Int) { slots.getOrNull(at + by)?.let { runCatching { it.requestFocus() } } }
    fun toTop() { top = true; if (runCatching { avatar.requestFocus() }.isFailure) top = false }
    fun toBar(tab: Int) { bottom = true; if (runCatching { slots[tab].requestFocus() }.isFailure) bottom = false }
}

private enum class Way { Up, Down, Left, Right }

/** A controller's direction presses go to [on] first; true = that was it, false = the usual search for what's nearest. */
private fun Modifier.steer(active: Boolean = true, on: (Way) -> Boolean): Modifier = if (!active) this else onPreviewKeyEvent { e ->
    val way = when (e.key) {
        Key.DirectionUp -> Way.Up; Key.DirectionDown -> Way.Down; Key.DirectionLeft -> Way.Left; Key.DirectionRight -> Way.Right
        else -> return@onPreviewKeyEvent false
    }
    e.type == KeyEventType.KeyDown && on(way)
}

/**
 * Home and Cloud held upright: the game on show over its art, placed low, and the other games two by two under it, their
 * tops peeking over the bar. One page that scrolls; the art slides away behind.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TallPage(
    grid: LazyGridState, spot: TileSpot, art: PhoneArt?, game: RecentGame, index: ScrapedIndex, list: List<RecentGame>, tiles: Map<String, PhoneTile>, logoH: Dp, first: FocusRequester,
    title: String, sub: String, onAll: (() -> Unit)?, widgets: (@Composable () -> Unit)?,
    onPlay: (RecentGame) -> Unit, onTile: (RecentGame) -> Unit, onRemove: ((RecentGame) -> Unit)?,
    /** a game that would start at once asks for a second tap ([asksFirst]: the others ask how to play anyway) */ twoTaps: Boolean = false, onDetails: ((RecentGame) -> Unit)? = null, rim: Rim
) {
    val size = LocalPhone.current ?: return
    val short = size.h < 740.dp
    val scope = rememberCoroutineScope()
    val d = LocalDensity.current
    val scrolled = { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0 }
    val others = remember(list, game.key) { list.filter { it.key != game.key } }
    val keys = remember(others) { uniqueKeys(others) { it.key } }
    // the tile tapped once; scrolling on, or a game launched and back, puts it away
    var armed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(grid) { snapshotFlow { grid.isScrollInProgress }.collect { if (it) armed = null } }
    // the selected game's row in the middle, between the picture at the top and the bar: the page alone scrolled it only just into
    // the screen, which is behind the bar
    val follow = rememberRowFollow(grid, lead = 1, top = 92.dp, bottom = 126.dp + size.moreUp)
    fun toTop() { if (!PhoneUi.touching) follow.to(-1, scope) }
    // the selector's way: your picture, the game's buttons, the widgets, the games two by two, the bar
    val widgetRow = remember { FocusRequester() }
    val inWidgets = remember { booleanArrayOf(false) }
    val games by rememberUpdatedState(others.size)
    fun steered(way: Way): Boolean {
        fun hero() { runCatching { first.requestFocus() } }
        when {
            spot.on -> spot.step(way, games, grid, 1, follow, scope, up = { if (widgets != null) runCatching { widgetRow.requestFocus() } else hero() }, down = { rim.toBar(rim.tab) })
            way == Way.Down -> if (widgets != null && !inWidgets[0]) runCatching { widgetRow.requestFocus() } else if (games > 0) spot.go(0, grid, 1, follow, scope) else rim.toBar(rim.tab)
            way == Way.Up -> if (inWidgets[0]) hero() else rim.toTop()
            else -> return false   // along the buttons or the widgets
        }
        return true
    }
    LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxSize().steer(on = ::steered).phoneFade(top = 92.dp, topFrom = 34.dp, on = scrolled), state = grid,
        contentPadding = PaddingValues(bottom = 126.dp + size.moreUp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
        item(key = "top", span = { GridItemSpan(2) }, contentType = "top") {
            Column(Modifier.fillMaxWidth().heightIn(min = size.h - size.moreUp - if (short) 168.dp else 208.dp), verticalArrangement = Arrangement.Bottom) {
                Column(Modifier.fillMaxWidth().graphicsLayer {
                    val sd = if (grid.firstVisibleItemIndex > 0) 1f else (grid.firstVisibleItemScrollOffset / with(d) { 380.dp.toPx() }).coerceIn(0f, 1f)
                    alpha = (1f - sd * 1.15f).coerceIn(0f, 1f); compositingStrategy = CompositingStrategy.ModulateAlpha
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                    // a soft dark pool behind the logo, so a light logo reads over light art. Not inside the part that fades: it's
                    // larger than the logo, and something fading is cut to its own size (the pool jumped to full size at the end)
                    val pool = animateFloatAsState(if (art != null) 1f else 0f, tween(460, 110, PhoneEase), label = "pool")
                    val logoTall = if (short) 58.dp else logoH
                    AnimatedContent(art, Modifier.drawBehind {
                        val k = pool.value; if (k <= 0f) return@drawBehind
                        val r = size.w.toPx() * .5f; val ry = logoTall.toPx() / 2 + 46.dp.toPx()
                        drawContext.canvas.save()
                        drawContext.transform.translate(this.size.width / 2, logoTall.toPx() / 2); drawContext.transform.scale(1f, ry / r, Offset.Zero)
                        drawCircle(Brush.radialGradient(0f to Color(0x8008090E), .5f to Color(0x4208090E), 1f to Color(0x0008090E), center = Offset.Zero, radius = r), r, Offset.Zero, alpha = k)
                        drawContext.canvas.restore()
                    }, transitionSpec = {
                        (fadeIn(tween(460, 110, PhoneEase)) + slideInVertically(tween(460, 110, PhoneEase)) { with(d) { 8.dp.roundToPx() } }) togetherWith fadeOut(tween(180)) using null
                    }, contentAlignment = Alignment.BottomCenter, contentKey = { it?.let { a -> a.game.key + (a.logo != null) } }, label = "hero") { a ->
                        if (a == null) Spacer(Modifier.fillMaxWidth().height(logoH + 88.dp))
                        else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            PhoneLogo(a, Modifier.padding(horizontal = 56.dp).fillMaxWidth().height(logoTall), center = true)
                            val genre = remember(a, index) { genresOf(a.game, index) }
                            if (genre.isNotBlank()) Text(genre, Modifier.padding(top = 14.dp), style = phoneText(12.5f, 16f, 500, Color(0xFFE8EAED), OverArt), maxLines = 1)
                            if (!short || widgets == null) {
                                val text = a.facts.description
                                if (text.isNotBlank()) Text(text, Modifier.padding(start = 24.dp, end = 24.dp, top = 5.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = phoneText(13f, 18.5f, 400, Color(0xFFD9DCE1), OverArt).copy(textAlign = TextAlign.Center))
                            }
                            Spacer(Modifier.height(14.dp))
                            PhoneTags(a, null, center = true)
                        }
                    }
                    HeroActions(game, art, Modifier.padding(top = 14.dp, bottom = 20.dp).width(248.dp), first,
                        onFocus = { toTop() }) { onPlay(game) }
                }
                if (widgets != null) { Box(Modifier.onFocusChanged { inWidgets[0] = it.hasFocus; if (it.hasFocus) toTop() }.focusRequester(widgetRow)) { widgets() }; Spacer(Modifier.height(16.dp)) }
                PhoneSection(title, sub, Modifier.padding(bottom = 0.dp), onAll)
            }
        }
        itemsIndexed(others, key = { i, _ -> keys[i] }, contentType = { _, _ -> "tile" }) { i, e ->
            var menu by remember { mutableStateOf(false) }
            PhoneGridTile(tiles[e.key] ?: e.phoneTile(), spot.mark(i).padding(start = if (i % 2 == 0) 20.dp else 6.5.dp, end = if (i % 2 == 0) 6.5.dp else 20.dp),
                onFocus = { if (!PhoneUi.touching) follow.to(i, scope) },
                armed = armed == e.key && PhoneUi.touching, locked = actionOf(e).second,
                onLong = if (onRemove != null) ({ menu = true }) else null,
                menu = { if (onRemove != null) PhoneMenu(menu, listOfNotNull(onDetails?.let { d -> "Show details" to { d(e) } }, "Remove from list" to { onRemove(e) })) { menu = false } }) {
                // (touch only: a controller's press plays, and asks which version when there are two)
                if (twoTaps && PhoneUi.touching && !e.asksFirst && armed != e.key) armed = e.key else { armed = null; onTile(e) }
            }
        }
    }
}

/** A tile's or console's own menu, over it. */
@Composable
private fun PhoneMenu(open: Boolean, actions: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) {
    val o = with(LocalDensity.current) { 8.dp.roundToPx() }
    ConsoleMenuPopup(open, IntOffset(o, o * 4), fromRight = false, actions = actions, onDismiss = onDismiss)
}

/** A light tap in the hand for every game that passes the row's start, while a finger moves it ([by]). */
@Composable
private fun ScrollTicks(state: androidx.compose.foundation.lazy.LazyListState, by: () -> Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    val half = with(LocalDensity.current) { 58.dp.toPx() }
    LaunchedEffect(state) {
        var last = -1
        snapshotFlow { state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > half) 1 else 0 }.collect { i ->
            if (last >= 0 && i != last && state.isScrollInProgress && by()) view.performHapticFeedback(
                if (android.os.Build.VERSION.SDK_INT >= 34) android.view.HapticFeedbackConstants.SEGMENT_TICK else android.view.HapticFeedbackConstants.CLOCK_TICK)
            last = i
        }
    }
}

/** Sideways: one row of games; the one at its start is the one on show. Swiping brings the next, a controller moves along it.
 *  A tap picks a game, and once its art is up ([shown]) its tile frosts over with the play button: the next tap plays it. One
 *  with several ways to play doesn't frost: the next tap opens the window that asks. */
@Composable
private fun WideRow(list: List<RecentGame>, tiles: Map<String, PhoneTile>, front: RecentGame?, shown: String?, onFront: (RecentGame) -> Unit, onPress: (RecentGame) -> Unit,
                    onRemove: ((RecentGame) -> Unit)? = null, modifier: Modifier = Modifier,
                    /** Home: the picked tile frosts over with its play button. Off (Cloud): the Stream button above plays it */ frost: Boolean = true) {
    val size = LocalPhone.current ?: return
    val at = remember { list.indexOfFirst { it.key == front?.key }.coerceAtLeast(0) }
    val state = rememberLazyListState(at)
    val scope = rememberCoroutineScope()
    val now by rememberUpdatedState(list); val toFront by rememberUpdatedState(onFront)
    val half = with(LocalDensity.current) { 58.dp.toPx() }
    val own = remember { object { /** a finger is moving the row, or it's still running on from that */ var swiped = false } }
    var letGo by remember { mutableIntStateOf(0) }
    var armed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(front?.key) { if (armed != front?.key) armed = null }
    androidx.activity.compose.BackHandler(enabled = armed != null) { armed = null }
    fun nearest() = state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > half) 1 else 0
    var coming by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun bring(i: Int) {
        own.swiped = false
        coming?.cancel()
        coming = scope.launch {
            // the row also scrolls by itself to what the selector is on, only until it's just in: under the fade at the row's
            // start, going left. It cuts this one off, which then goes on from there
            repeat(4) {
                try { state.animateScrollToItem(i); return@launch }
                catch (e: kotlinx.coroutines.CancellationException) {
                    coroutineContext.ensureActive()
                    if (PhoneUi.touching || own.swiped) return@launch
                }
            }
        }
    }
    LaunchedEffect(state) {
        state.interactionSource.interactions.collect { when (it) {
            is androidx.compose.foundation.interaction.DragInteraction.Start -> own.swiped = true
            is androidx.compose.foundation.interaction.DragInteraction.Stop, is androidx.compose.foundation.interaction.DragInteraction.Cancel -> letGo++
        } }
    }
    // only a finger's own scroll picks by position: a game tapped or reached with a controller is picked already, and the row
    // merely follows it
    LaunchedEffect(state) {
        snapshotFlow { Triple(nearest(), state.isScrollInProgress, letGo) }.distinctUntilChanged().collectLatest { (i, moving, _) ->
            if (!own.swiped) return@collectLatest
            armed = null
            now.getOrNull(i)?.let(toFront)
            if (moving) return@collectLatest
            // (between the finger letting go and the row running on it stands still for a moment)
            repeat(4) { withFrameNanos { } }
            if (state.isScrollInProgress || !own.swiped) return@collectLatest
            own.swiped = false
            if (state.firstVisibleItemScrollOffset > 0) bring(i)
        }
    }
    ScrollTicks(state) { own.swiped }
    val keys = remember(list) { uniqueKeys(list) { it.key } }
    LazyRow(modifier.fillMaxWidth().phoneFade(start = 18.dp, end = 52.dp), state, contentPadding = PaddingValues(start = 20.dp, end = size.w - 230.dp, top = 7.dp, bottom = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(list, key = { i, _ -> keys[i] }, contentType = { _, _ -> "tile" }) { i, e ->
            var menu by remember { mutableStateOf(false) }
            PhoneRowTile(tiles[e.key] ?: e.phoneTile(), front = e.key == front?.key,
                armed = frost && armed == e.key && PhoneUi.touching && front?.key == e.key && shown == e.key, locked = actionOf(e).second,
                onLong = if (onRemove != null) ({ menu = true }) else null,
                onFocus = { onFront(e); bring(i) },
                menu = { if (onRemove != null) PhoneMenu(menu, listOf("Remove from list" to { onRemove(e) })) { menu = false } }) {
                // (a controller has the selector on it already: its press plays)
                val frosts = frost && !e.asksFirst
                val first = PhoneUi.touching && if (frosts) armed != e.key else front?.key != e.key
                armed = if (first && frosts) e.key else null
                if (e.key != front?.key) { onFront(e); bring(i) }
                if (!first) onPress(e)
            }
        }
    }
}

/** A tab's name at its top left, level with the picture at the right. In from the cards' edge: level with it, a round shape
 *  looked further out than the card's straight side. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhoneTitle(icon: Int, text: String, wide: Boolean, /** the icon's nudge */ up: Dp = 0.dp) {
    Row(Modifier.offset(y = (-1).dp).height(40.dp).padding(start = if (wide) 31.dp else 24.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(painterResource(icon), null, Modifier.offset(y = -up).size(25.dp), tint = Color.White)
        Text(text, style = phoneText(20f, 26f, 500, shadow = OverArt))
    }
}

@Composable
private fun WideHome(art: PhoneArt?, game: RecentGame?, index: ScrapedIndex, recent: List<RecentGame>, first: FocusRequester, widgets: @Composable () -> Unit, onFront: (RecentGame) -> Unit,
                     /** a controller back up on the widgets: nothing picked again */ onLeave: () -> Unit, onPlay: (RecentGame) -> Unit) {
    val d = LocalDensity.current
    val size = LocalPhone.current ?: return
    Box(Modifier.fillMaxSize()) {
        // nothing picked: the tab's name, where Remote Play has its own; a game's logo takes over from it
        androidx.compose.animation.AnimatedVisibility(game == null, Modifier.padding(start = size.pageStart, top = size.pageTop),
            enter = fadeIn(tween(420, 110, PhoneEase)), exit = fadeOut(tween(180))) { PhoneTitle(Ic.home, "Home", true) }
        // the picked game's logo and tags, 12 dp over the pills (the games 118, the line 22, 15 between, the pills 34)
        AnimatedContent(art, Modifier.align(Alignment.BottomStart).padding(start = size.pageStart + 20.dp, end = size.pageEnd, bottom = size.rowUp + 201.dp), transitionSpec = {
            (fadeIn(tween(460, 110, PhoneEase)) + slideInVertically(tween(460, 110, PhoneEase)) { with(d) { 8.dp.roundToPx() } }) togetherWith fadeOut(tween(180)) using null
        }, contentAlignment = Alignment.BottomStart, contentKey = { it?.let { a -> a.game.key + (a.logo != null) } }, label = "hero") { a ->
            if (a == null) Spacer(Modifier.size(250.dp, 112.dp)) else Column {
                PhoneLogo(a, Modifier.size(250.dp, 80.dp), center = false, low = true)
                Spacer(Modifier.height(12.dp))
                Box(Modifier.padding(start = 5.dp)) { PhoneTags(a, remember(a, index) { genresOf(a.game, index) }, center = false) }
            }
        }
        Column(Modifier.align(Alignment.BottomStart).padding(start = size.pageStart, end = size.pageEnd, bottom = size.rowUp)) {
            Box(Modifier.phoneFade(start = 18.dp, end = 52.dp).onFocusChanged { if (it.hasFocus && !PhoneUi.touching) onLeave() }.focusRequester(first)) { widgets() }
            PhoneSection("Recently played", "Consoles and cloud", Modifier.padding(top = 15.dp - PhoneWidgetRoom))
            WideRow(recent, remember(recent) { recent.associate { it.key to it.phoneTile() } }, game, art?.game?.key, onFront, { e -> if (e.key == game?.key) onPlay(e) })
        }
    }
}

@Composable
private fun WideCloud(art: PhoneArt?, game: RecentGame, index: ScrapedIndex, list: List<RecentGame>, tiles: Map<String, PhoneTile>, count: String, first: FocusRequester,
                      onFront: (RecentGame) -> Unit, act: PhoneActions) {
    val d = LocalDensity.current
    val size = LocalPhone.current ?: return
    Column(Modifier.fillMaxSize().padding(start = size.pageStart, end = size.pageEnd, bottom = size.rowUp), verticalArrangement = Arrangement.Bottom) {
        AnimatedContent(art, Modifier.padding(start = 20.dp), transitionSpec = {
            (fadeIn(tween(460, 110, PhoneEase)) + slideInVertically(tween(460, 110, PhoneEase)) { with(d) { 8.dp.roundToPx() } }) togetherWith fadeOut(tween(180)) using null
        }, contentAlignment = Alignment.BottomStart, contentKey = { it?.let { a -> a.game.key + (a.logo != null) } }, label = "hero") { a ->
            Column {
                if (a == null) Spacer(Modifier.height(108.dp)) else {
                    PhoneLogo(a, Modifier.size(250.dp, 74.dp), center = false)
                    Spacer(Modifier.height(14.dp))
                    // (in a little: the tag's white block looked further out than the logo)
                    Box(Modifier.padding(start = 5.dp)) { PhoneTags(a, remember(a, index) { genresOf(a.game, index) }, center = false) }
                }
            }
        }
        HeroActions(game, art, Modifier.padding(start = 16.dp, top = 14.dp, bottom = 20.dp).width(244.dp), first, {}, height = 38.dp) { act.play(game) }
        PhoneSection("Your games", count)
        WideRow(list, tiles, game, art?.game?.key, onFront, { e -> if (e.key == game.key) act.play(e) }, act.removeCloud, frost = false)
    }
}

/* ---------- Remote Play ---------- */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhoneRemotePlay(wide: Boolean, consoles: List<Console>, gamesBy: Map<String, List<Game>>, focused: String, onConsole: (String) -> Unit, first: FocusRequester, rim: Rim, act: PhoneActions) {
    val ctx = LocalContext.current
    val size = LocalPhone.current ?: return
    val card = remember { FocusRequester() }   // the console whose games are listed
    LaunchedEffect(Unit) { while (true) { NowPlaying.refresh(ctx); delay(30_000) } }
    val np = NowPlaying.current
    // PSN names the platform only: on a console only when it's your one console of that kind
    fun playing(c: Console): Pair<String, Game?>? {
        val n = np ?: return null; val kind = n.platform.lowercase()
        if (c.kind != kind || consoles.count { it.kind == kind } != 1) return null
        return n.name to gamesBy[c.id]?.firstOrNull { NowPlaying.sameTitle(it.titleId, n.titleId) }
    }
    val rowState = rememberScrollState()
    // the console in rest mode tapped once: its card asks whether to wake it or stream; swiping on puts it away
    var armed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(rowState.isScrollInProgress) { if (rowState.isScrollInProgress) armed = null }
    androidx.activity.compose.BackHandler(enabled = armed != null) { armed = null }
    val list by rememberUpdatedState(consoles); val pick by rememberUpdatedState(onConsole)
    // the card you've swiped to is the console whose games are listed
    LaunchedEffect(rowState) {
        snapshotFlow { if (rowState.maxValue <= 0) -1 else (rowState.value.toFloat() / rowState.maxValue * (list.size - 1) + .5f).toInt() }.distinctUntilChanged().collect { i ->
            if (rowState.isScrollInProgress && PhoneUi.touching) list.getOrNull(i)?.let { pick(it.id) } }
    }
    val console = consoles.firstOrNull { it.id == focused } ?: consoles.firstOrNull()
    val games = console?.let { gamesBy[it.id] }.orEmpty()
    val cards: @Composable (Modifier) -> Unit = { m ->
        Row(m.fillMaxWidth().horizontalScroll(rowState).padding(start = 20.dp, end = if (wide) 56.dp else 20.dp).padding(vertical = if (wide) (8.dp - (size.rowUp - 13.dp) / 2).coerceAtLeast(3.dp) else 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            consoles.forEachIndexed { i, c -> key(c.id) {
                val p = playing(c)
                PhoneConsoleCard(c, p?.first, p?.second, wide, (if (i == 0) Modifier.focusRequester(first) else Modifier).then(if (c.id == console?.id) Modifier.focusRequester(card) else Modifier).clearInRow(rowState, after = if (wide) 56.dp else 20.dp), armed == c.id, { armed = if (it) c.id else null }, onFocus = { onConsole(c.id) }, act = act) {
                    onConsole(c.id)
                    act.connect(c, if (p == null) null else p.second ?: np?.let { n -> Game(name = n.name, plat = n.platform, titleId = n.titleId, conceptId = ConceptLookup.cached(n.titleId)) })
                }
            } }
            if (consoles.isEmpty()) PhoneTap(act.addConsole, Modifier.size(if (wide) 212.dp else 240.dp, if (wide) 137.dp else 168.dp).focusRequester(first), corner = 16.dp, align = Alignment.Center) {
                Box(Modifier.matchParentSize().clip(RoundedCornerShape(16.dp)).background(Color(0x12FFFFFF)).border(1.dp, Color(0x2BFFFFFF), RoundedCornerShape(16.dp)))
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(com.pylux.stream.R.drawable.ic_add), null, Modifier.size(28.dp), tint = Color.White)
                    Text("Add your console", style = phoneText(15f, 20f, 500))
                }
            }
        }
    }
    // (the icon's pad sits low in it, the two dots are over it: raised so its middle is the words')
    val titleRow: @Composable () -> Unit = { PhoneTitle(Ic.remotePlay, "Remote Play", wide, up = 1.5.dp) }
    val keys = remember(games) { uniqueKeys(games) { it.titleId?.takeIf(String::isNotBlank) ?: it.name } }
    if (wide) Column(Modifier.fillMaxSize().padding(start = size.pageStart, end = size.pageEnd, top = size.pageTop, bottom = size.rowUp)) {
        titleRow(); Spacer(Modifier.weight(1f)); cards(Modifier.phoneFade(start = 18.dp, end = 52.dp))
        if (console != null && games.isNotEmpty()) {
            // the cards halfway between the title and the games
            Spacer(Modifier.weight(1f))
            PhoneSection("Installed on ${console.name}", "Quick launch", Modifier.padding(top = 8.dp))
            val installed = rememberLazyListState(); val clearing = rememberCoroutineScope()
            ScrollTicks(installed) { PhoneUi.touching }
            LazyRow(Modifier.fillMaxWidth().phoneFade(start = 18.dp, end = 52.dp), installed, contentPadding = PaddingValues(start = 20.dp, end = 60.dp, top = 7.dp, bottom = 7.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                itemsIndexed(games, key = { i, _ -> keys[i] }) { i, g ->
                    PhoneRowTile(remember(g) { g.phoneTile() }, front = false, onFocus = { if (!PhoneUi.touching) clearing.launch { installed.clearItem(i) } }) { act.quickLaunch(console, g) }
                }
            }
        }
    } else Column(Modifier.fillMaxSize().padding(top = size.pageTop)) {
        val grid = rememberLazyGridState(); val rows = rememberCoroutineScope()
        val follow = rememberRowFollow(grid, top = 22.dp, bottom = 126.dp + size.moreUp)
        val spot = remember(console?.id) { TileSpot() }
        // (to the console on show, not the first one: selecting a console lists its games)
        SideEffect { rim.remote = { fromBar ->
            if (!(fromBar && games.isNotEmpty() && grid.layoutInfo.visibleItemsInfo.any { it.index == spot.index } && runCatching { spot.req(spot.index).requestFocus() }.isSuccess))
                runCatching { (if (console != null) card else first).requestFocus() }
        } }
        // your picture, the consoles, the games two by two, the bar
        titleRow(); cards(Modifier.steer(consoles.isNotEmpty()) { way ->
            when (way) { Way.Up -> rim.toTop(); Way.Down -> if (games.isNotEmpty()) spot.go(0, grid, 0, follow, rows) else rim.toBar(rim.tab); else -> return@steer false }
            true
        })
        if (console != null && games.isNotEmpty()) {
            PhoneSection("Installed on ${console.name}", "Quick launch", Modifier.padding(top = 4.dp))
            LaunchedEffect(console.id) { grid.scrollToItem(0) }
            LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f).fillMaxWidth()
                .steer { way -> spot.step(way, games.size, grid, 0, follow, rows, up = { runCatching { card.requestFocus() } }, down = { rim.toBar(rim.tab) }); true }
                .phoneFade(top = 22.dp, on = { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 0 }), state = grid,
                contentPadding = PaddingValues(top = 12.dp, bottom = 126.dp + size.moreUp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
                itemsIndexed(games, key = { i, _ -> keys[i] }) { i, g ->
                    PhoneGridTile(remember(g) { g.phoneTile() }, spot.mark(i).padding(start = if (i % 2 == 0) 20.dp else 6.5.dp, end = if (i % 2 == 0) 6.5.dp else 20.dp),
                        onFocus = { if (!PhoneUi.touching) follow.to(i, rows) }) { act.quickLaunch(console, g) }
                }
            }
        } else if (consoles.isEmpty()) Text("Link your PS5 or PS4 to play it from this phone, at home or away.", Modifier.padding(horizontal = 20.dp), style = phoneText(14f, 20f, 400, Color(0xFFC3C6CC)))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhoneConsoleCard(c: Console, playingName: String?, playingGame: Game?, wide: Boolean, modifier: Modifier,
                             /** in rest mode and tapped once: frosted over, with Wake and Stream on it */ armed: Boolean, onArm: (Boolean) -> Unit,
                             onFocus: () -> Unit, act: PhoneActions, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val npTitle = if (playingName != null) NowPlaying.current?.titleId else null
    val concept by produceState(playingGame?.conceptId, playingGame?.conceptId, npTitle) {
        if (value == null && npTitle != null) value = ConceptLookup.forTitle(ctx, playingGame?.titleId ?: npTitle) }
    val art by produceState(concept?.let { CloudScrape.peekArt(it) }, concept) {
        val k = concept; if (k != null && value == null) value = runCatching { CloudScrape.fetchArt(ctx, k) }.getOrNull() }
    val bg = if (playingName != null) art?.let { it.coverUrl(1280, 720) ?: it.bg(1280, 720) } else null
    val logo = if (playingName != null) art?.logoUrl(320) else null
    val actions = buildList<Pair<String, () -> Unit>> {
        if (c.status == "standby" && c.linked) add("Wake from rest mode" to { act.wake(c) })
        if (c.linked) add("Remove console" to { act.removeConsole(c) })
    }
    var menu by remember { mutableStateOf(false) }
    // waking: the card's edge takes the console's own light, orange, blue, then white
    val phase = wakePhase(c)
    val glow by androidx.compose.animation.animateColorAsState(when (phase) { 0 -> WakeOrange; 1 -> WakeBlue; 2 -> Color.White; else -> Color.Transparent }, tween(900), label = "wake")
    val on = c.status == "ready" || playingName != null
    val shape = RoundedCornerShape(16.dp)
    // touch only: a controller's press streams it, as on the TV (Wake is in its menu)
    val asks = c.status == "standby" && c.linked && PhoneUi.touching
    val frosted = armed && asks
    val frost = animateFloatAsState(if (frosted) 1f else 0f, tween(if (frosted) 260 else 180, easing = PhoneEase), label = "consoleFrost")
    val frostOn by remember { derivedStateOf { frost.value > 0f } }
    val blurs = android.os.Build.VERSION.SDK_INT >= 31
    PhoneTap({ if (asks && !armed) onArm(true) else { onArm(false); onClick() } }, modifier.size(if (wide) 212.dp else 240.dp, if (wide) 137.dp else 168.dp), corner = 16.dp, onLong = if (actions.isNotEmpty()) ({ menu = true }) else null,
        onFocus = onFocus, label = "${c.name}, ${if (playingName != null) "in game, $playingName" else c.label}") {
        Box(Modifier.matchParentSize().phoneLift(16.dp, 12.dp).clip(shape).background(Brush.linearGradient(listOf(Color(0xFF26272D), Color(0xFF1B1C20))))) {
            if (bg != null) AsyncImage(stableImageRequest(ctx, bg, "console-playing:$concept:p", 960, 540), null, Modifier.fillMaxSize().graphicsLayer { alpha = .16f }, contentScale = ContentScale.Crop,
                alignment = BiasAlignment(.4f, -.4f))
        }
        Box(Modifier.matchParentSize().phoneEdge(16.dp, 1.2f).border(1.5.dp, glow, shape))
        Box(Modifier.fillMaxSize().graphicsLayer {
            val f = frost.value
            if (f > 0f) { if (blurs) { val r = 9.dp.toPx() * f; renderEffect = androidx.compose.ui.graphics.BlurEffect(r, r, androidx.compose.ui.graphics.TileMode.Decal); alpha = 1f - .35f * f } else alpha = 1f - .85f * f }
        }) {
        // (as far in as the words at the left)
        Icon(painterResource(Ic.console(c.kind)), null, Modifier.align(Alignment.TopEnd).padding(top = 14.dp, end = 16.dp).consoleInCorner(c.kind, if (wide) 39.dp else 42.dp), tint = Color.White.copy(alpha = if (on) 1f else .3f))
        Column(Modifier.padding(start = 16.dp, top = 14.dp)) {
            Text(if (playingName != null) "In game" else c.label, style = phoneText(13f, 18f, 400, Palette.Text2), maxLines = 1)
            if (playingName != null && logo == null) Text(playingName, Modifier.widthIn(max = 150.dp), style = phoneText(13f, 18f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 14.dp)) {
            Text(c.type, style = phoneText(13f, 18f, 400, Palette.Text2))
            Text(c.name, Modifier.widthIn(max = if (wide) 128.dp else 140.dp), style = phoneText(if (wide) 18f else 19f, if (wide) 24f else 25f, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (logo != null) AsyncImage(remember(logo) { stableImageRequest(ctx, logo, "console-playing-logo-trim:$concept", 320, 160).newBuilder().transformations(TrimTransparent).build() },
            playingName, Modifier.align(Alignment.BottomEnd).padding(end = 15.dp, bottom = 16.dp).size(if (wide) 64.dp else 72.dp, if (wide) 39.dp else 44.dp), contentScale = ContentScale.Fit, alignment = Alignment.BottomEnd)
        }
        if (frosted || frostOn) {
            Box(Modifier.matchParentSize().graphicsLayer { alpha = frost.value }.clip(shape).background(Brush.verticalGradient(listOf(Color(0x24FFFFFF), Color(0x5208090C)))))
            PhoneChoices(c.name, frosted, remember(c.id, act, onClick) { listOf(
                PhoneVersion("Wake", null, true, com.pylux.stream.R.drawable.ic_power) { onArm(false); act.wake(c) },
                PhoneVersion("Stream", null, true) { onArm(false); onClick() }) }, if (actions.isNotEmpty()) ({ menu = true }) else null) { frost.value }
        }
        if (actions.isNotEmpty()) PhoneMenu(menu, actions) { menu = false }
    }
}

/* ---------- nothing there yet ---------- */

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PhoneMessage(title: String, text: String, modifier: Modifier = Modifier, buttons: @Composable ColumnScope.() -> Unit) {
    Column(modifier.widthIn(max = 330.dp).padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = phoneText(23f, 30f, 500).copy(textAlign = TextAlign.Center))
        Text(text, Modifier.padding(top = 8.dp, bottom = 20.dp), style = phoneText(14f, 20f, 400, Color(0xFFC3C6CC)).copy(textAlign = TextAlign.Center))
        buttons()
    }
}

@Composable
private fun PhoneWelcome(consoles: List<Console>, controllers: List<ControllerUi>, prefs: com.metallic.chiaki.common.Preferences, first: FocusRequester, act: PhoneActions) {
    val signedOut = !Accounts.signedIn
    // signed in with consoles: the list is on its way
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(2500); waited = true }
    val busy = !signedOut && !waited
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (busy) return@Box
        if (signedOut) PhoneMessage("Your games, here", "Sign in to PlayStation Network for your games, friends and trophies, or link a console to play it from this phone.") {
            PhoneButton("Sign in", Modifier.fillMaxWidth().focusRequester(first), solid = true, onClick = act.signIn)
            Spacer(Modifier.height(10.dp))
            PhoneButton("Add console", Modifier.fillMaxWidth(), onClick = act.addConsole)
        } else PhoneMessage("Nothing played yet", "Games you play on your console or from the cloud show up here.") {
            if (consoles.isEmpty()) PhoneButton("Add console", Modifier.fillMaxWidth().focusRequester(first), solid = true, onClick = act.addConsole)
            else PhoneButton("All games", Modifier.fillMaxWidth().focusRequester(first), solid = true, onClick = act.library)
        }
    }
}

@Composable
private fun PhoneCloudEmpty(any: Boolean, first: FocusRequester, act: PhoneActions) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            any -> PhoneMessage("Your list is empty", "You removed every game from this list. They're all still in the library.") {
                PhoneButton("All games", Modifier.fillMaxWidth().focusRequester(first), solid = true, onClick = act.library) }
            !Accounts.signedIn -> PhoneMessage("Cloud games", "Sign in to PlayStation Network to stream your games from the cloud.") {
                PhoneButton("Sign in", Modifier.fillMaxWidth().focusRequester(first), solid = true, onClick = act.signIn) }
            else -> PhoneMessage("Cloud games", "Loading your cloud games…") {}
        }
    }
}
