package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.foundation.lazy.grid.TvGridCells
import androidx.tv.foundation.lazy.grid.TvLazyVerticalGrid
import androidx.tv.foundation.lazy.grid.items
import androidx.tv.foundation.lazy.list.TvLazyRow
import androidx.tv.foundation.lazy.list.items as rowItems
import androidx.tv.material3.*
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.data.CloudGame as ScrapedCloudGame
import com.metallic.chiaki.cloudpadui.data.CloudScrape
import com.metallic.chiaki.cloudpadui.data.LibGame
import com.metallic.chiaki.cloudpadui.data.Library
import com.metallic.chiaki.cloudpadui.data.artUri
import com.metallic.chiaki.cloudpadui.data.stableImageRequest
import com.metallic.chiaki.cloudpadui.data.canonicalGenre
import com.metallic.chiaki.cloudpadui.data.genreLabel
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.cloudplay.model.CloudGame as PlayableCloudGame
import com.metallic.chiaki.cloudplay.model.GameLicense
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing

/**
 * The library / search and trophy screens' background: the empty studio room from the release intro (rendered in
 * Blender, no sparkles baked in), with the app's own live sparkles flowing over it at the Remote Play screen's height,
 * lean and flow (its first console: flowX 1, slant 0.18), no ribbon or strands. The debug see-through modes keep their fill.
 */
@Composable
internal fun RoomBackdrop() {
    if (BlurBackdrop.seeThrough || com.metallic.chiaki.cloudpadui.data.DebugFlags.seeThroughMenus) { BackdropFill(); return }
    Box(Modifier.fillMaxSize()) {
        RoomStill()
        // (the sparkles ride above it, a little brighter)
        ParticleField(flowX = 1f, slant = 0.18f, ribbonAlpha = 0f, strandAlpha = 0f, sparkleGain = 1.6f)
    }
}

/** The room alone, nothing moving in it (a phone's Home held sideways too). */
@Composable
internal fun RoomStill() {
    Box(Modifier.fillMaxSize().background(Palette.Page)) {
        androidx.compose.foundation.Image(painterResource(com.pylux.stream.R.drawable.library_room), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        // a dark wash: the room stays a quiet backdrop behind what's on it
        Box(Modifier.fillMaxSize().background(Color(0x94070910)))
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun LibraryScreen(
    cloudGames: List<PlayableCloudGame>,
    onBack: () -> Unit,
    onLaunch: (PlayableCloudGame?) -> Unit,
    startSearch: Boolean = false,
    consoleGames: Map<String, List<com.metallic.chiaki.cloudpadui.data.Game>> = emptyMap(),
    /** A game that's on one of your consoles too: Home asks Remote Play or Stream (its playRecent); null: cloud only */
    onPlayBoth: ((List<PlayableCloudGame>) -> Unit)? = null
) {
    // on-screen keyboard (search). Opened by the search pill, △, or straight away when Library was opened to search.
    var kbOpen by remember { mutableStateOf(startSearch) }
    var kbCursor by remember { mutableIntStateOf(0) }
    val searchReq = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.activity.compose.BackHandler(enabled = kbOpen && LocalPhone.current == null) { kbOpen = false; runCatching { searchReq.requestFocus() } }
    // anything else selected (a tile, a tab, a filter: by controller or touch) closes the keyboard; it stayed open over
    // them. Checked a moment later, so focus passing from the search bar into the keyboard isn't taken for leaving
    var kbFocused by remember { mutableStateOf(false) }
    var searchFocused by remember { mutableStateOf(false) }
    val onPhone = LocalPhone.current != null   // its own search field and focus (PhoneLibrary)
    LaunchedEffect(kbOpen, kbFocused, searchFocused) {
        if (onPhone || !kbOpen || kbFocused || searchFocused) return@LaunchedEffect
        kotlinx.coroutines.delay(150)
        if (kbOpen && !kbFocused && !searchFocused) kbOpen = false
    }
    // All = owned + PS Plus in one list (search finds a game without switching tabs): the first tab, and the default
    var src by remember { mutableStateOf("all") }
    // Owned also lists the other version of a game you own (owned cloud games are PS5; its PS4 version comes from the
    // catalog): both land on one tile with both tags, so the PS4 one can be picked while PS5 cloud is unavailable
    val ownedKeys = remember(cloudGames) { cloudGames.filter { it.isOwned }.map { versionKey(it.name) }.toSet() }
    fun inSource(g: PlayableCloudGame) = when (src) {
        "plus" -> g.plusCatalog
        // a PS4 game on your account has only the licence (isOwned is the PS5 cloud's)
        "owned" -> g.isOwned || g.license != GameLicense.NONE || versionKey(g.name) in ownedKeys
        else -> g.isOwned || g.plusCatalog
    }
    // L1 / R1 are handled on this screen's root, so they only arrive while focus is inside it. Opening the library
    // (focus still on Home behind it) or a tab switch removing the focused tile left nothing focused here, and the
    // bumpers did nothing until a tile was selected ("works only sometimes"). So focus always lands somewhere:
    // the first game when the library opens and on every tab change, the tab itself when that tab is empty.
    val allReq = remember { androidx.compose.ui.focus.FocusRequester() }
    val ownedReq = remember { androidx.compose.ui.focus.FocusRequester() }
    val plusReq = remember { androidx.compose.ui.focus.FocusRequester() }
    val firstTileReq = remember { androidx.compose.ui.focus.FocusRequester() }
    // Down from the search field (far right of the header) took the nearest thing below: a genre chip in the middle of
    // the row, skipping the platform selector on the left. Search -> selected platform -> first genre chip instead.
    val genReqs = remember { listOf("all", "PS5", "PS4", "PS3").associateWith { FocusRequester() } }
    val firstGenreReq = remember { FocusRequester() }
    val genreRowState = androidx.tv.foundation.lazy.list.rememberTvLazyListState()
    // the first chip only exists while the row is scrolled to its start; otherwise the default (nearest) target
    fun genreDown(): FocusRequester = if (genreRowState.firstVisibleItemIndex == 0) firstGenreReq else FocusRequester.Default
    val gridState = androidx.tv.foundation.lazy.grid.rememberTvLazyGridState()
    var gen by remember { mutableStateOf("all") }
    var genre by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }

    val context = LocalContext.current
    val scraped by produceState(initialValue = CloudScrape.peek().orEmpty()) {
        value = runCatching { CloudScrape.fetch(context) }.getOrDefault(emptyList())
    }
    val scrapedIndex = remember(scraped) { ScrapedIndex.of(scraped) }
    fun scrapedMeta(g: PlayableCloudGame): ScrapedCloudGame? = scrapedIndex.find(g.conceptId, g.productId, g.name)
    // the genre chips: all genres present in this tab (a game with several genres counts for each)
    val genreChips = remember(src, scraped, cloudGames) {
        val counts = HashMap<String, Int>()
        cloudGames.filter(::inSource).forEach { g ->
            g.genres.ifEmpty { scrapedMeta(g)?.genres.orEmpty() }.map(::canonicalGenre).filter { it.isNotBlank() }
                .toSet().forEach { counts[it] = (counts[it] ?: 0) + 1 }
        }
        listOf("all" to "All genres") + counts.entries.sortedByDescending { it.value }.map { it.key to genreLabel(it.key) }
    }
    // the picked genre isn't in the new tab: back to All
    LaunchedEffect(genreChips) { if (genreChips.none { it.first == genre }) genre = "all" }
    val cloudList = remember(src, gen, genre, query, scraped, cloudGames) {
        val tabGames = if (src == "plus") cloudGames
            // a game owned and also in PS Plus (same platform) is listed once: the owned copy, in the list's own order
            // (Owned too, now that it takes in the other version of an owned game)
            // PS4 games in the catalog are each their own game, even with the same name (MediEvil's remake and the original,
            // Forbidden Siren's PS2 and PS4 releases): merged by name, All had three fewer PS4 games than PS Plus
            else cloudGames.sortedByDescending { it.isOwned || it.license != GameLicense.NONE }
                .distinctBy { if (it.plusCatalog && it.platform.equals("ps4", ignoreCase = true)) it.productId else versionKey(it.name) + "|" + it.platform.uppercase() }
                .toSet().let { keep -> cloudGames.filter { it in keep } }
        tabGames.filter { g ->
            val genres = g.genres.ifEmpty { scrapedMeta(g)?.genres.orEmpty() }
            inSource(g) &&
                (gen == "all" || g.platform.equals(gen, ignoreCase = true)) &&
                (genre == "all" || genres.any { canonicalGenre(it) == genre }) &&
                (query.isBlank() || g.name.contains(query, ignoreCase = true))
        }
    }
    // a game's PS4 and PS5 versions: one tile with both console tags; pressing it asks which version to play
    // Owned: what you bought first, then PS Plus claims, free games last
    val entries = remember(cloudList, src) { groupVersions(cloudList).let { l -> if (src == "owned") l.sortedBy { licenseOf(it) } else l } }
    // installed on one of your consoles: the tile shows Remote Play
    val remoteKeys = remember(consoleGames) { remotePlayKeys(consoleGames) }
    fun remotePlayable(e: List<PlayableCloudGame>) = e.any { isRemotePlayable(it, remoteKeys) }
    val activity = LocalContext.current.let { c ->
        var x = c
        while (x is android.content.ContextWrapper && x !is android.app.Activity) x = x.baseContext
        x as? android.app.Activity
    }
    LaunchedEffect(src, entries.isEmpty()) {
        if (onPhone || kbOpen) return@LaunchedEffect   // opened to search: the keyboard keeps focus
        runCatching { gridState.scrollToItem(0) }
        // the first tile exists only once the grid has laid it out: try for a few frames
        repeat(10) {
            androidx.compose.runtime.withFrameNanos { }
            val ok = if (entries.isEmpty()) runCatching { (when (src) { "plus" -> plusReq; "owned" -> ownedReq; else -> allReq }).requestFocus() }.isSuccess
                else runCatching { firstTileReq.requestFocus() }.isSuccess
            if (ok) return@LaunchedEffect
        }
    }
    /** A version's button in the "Which version" choice. PS5 cloud streaming isn't available right now: its button
     *  says so, and pressing it plays the waiting screen for its art, then the same message (StreamViewModel). */
    fun versionAction(v: PlayableCloudGame): DialogAction =
        DialogAction(if (!com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(v.platform)) "PS5 · Unavailable" else v.platform.uppercase(), Ic.platform(v.platform.uppercase())) { onLaunch(v) }
    /** From the cloud: its version, asked when it has both. */
    fun stream(allVersions: List<PlayableCloudGame>) {
        // one that can be streamed first (PS4 while PS5 cloud is unavailable)
        val versions = allVersions.sortedByDescending { com.metallic.chiaki.cloudpadui.data.Ps5Cloud.canStream(it.platform) }
        if (versions.size < 2 || activity == null) { onLaunch(versions.first()); return }
        showCloudPadDialog(
            activity, title = versionlessName(versions.first().name), message = "Which version do you want to play?",
            primary = versionAction(versions[0]),
            secondary = versionAction(versions[1]),
            game = DialogGame(versionlessName(versions.first().name), versions.firstNotNullOfOrNull { it.conceptId.toLongOrNull() },
                music = true, titleId = versions.firstNotNullOfOrNull { v ->
                    com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(v.productId)
                        ?: com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(v.storeProductId) },
                ps4Id = ps4TitleId(versions))
        )
    }
    // on one of your consoles too: Home's own Remote Play or Stream choice (its recently played row's), then its console
    // or version choice. The tile shows the Remote Play icon, but it only ever streamed from the cloud
    fun play(versions: List<PlayableCloudGame>) {
        val both = onPlayBoth
        if (both != null && remotePlayable(versions)) { both(versions); return }
        stream(versions)
    }
    if (LocalPhone.current != null) {
        PhoneLibrary(LibraryState(src, { src = it }, gen, { gen = it }, genre, { genre = it }, genreChips,
            query, { query = it }, kbOpen, { kbOpen = it }, entries, ::remotePlayable, ::play), onBack)
        return
    }
    val list = remember(src, gen, genre, query) {
        Library.all.filter { g ->
            (if (src == "plus") g.plus else !g.plus) &&
                (gen == "all" || g.gen == gen) &&
                (genre == "all" || g.genre == genre) &&
                (query.isBlank() || g.name.contains(query, ignoreCase = true))
        }
    }

    Box(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
        // △ opens the search keyboard (inside the keyboard △ types a space); L1 / R1 step through All / Owned / PS Plus
        // (inside the keyboard L1 / R1 move the cursor, so only while it's closed)
        // no Premium: the tabs aren't shown (the Premium pill is in their place), so L1 / R1 don't switch them
        if (kbOpen || e.type != KeyEventType.KeyDown) false
        else if (com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked && e.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_BUTTON_Y) false
        else when (e.nativeKeyEvent.keyCode) {
            android.view.KeyEvent.KEYCODE_BUTTON_Y -> { kbOpen = true; true }
            // All <-> Owned <-> PS Plus, one step per press
            android.view.KeyEvent.KEYCODE_BUTTON_L1 -> { src = if (src == "plus") "owned" else "all"; true }
            android.view.KeyEvent.KEYCODE_BUTTON_R1 -> { src = if (src == "all") "owned" else "plus"; true }
            else -> false
        }
    }) {
        RoomBackdrop()
        Column(Modifier.fillMaxSize().padding(horizontal = 36.dp, vertical = 24.dp)) {
            // header
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                IconBtn(Ic.chevronLeft, onBack)
                Text("Cloud library", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.W500)
                // no PS Plus Premium on this account: said once, in place of the All / Owned / PS Plus switch (it used to
                // be a "Premium" tag on every tile; next to the switch it crowded the header and shortened the search)
                if (!com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked) SegTrack {
                    Seg("All", src == "all", modifier = Modifier.focusRequester(allReq)) { src = "all" }
                    Seg("Owned", src == "owned", modifier = Modifier.focusRequester(ownedReq)) { src = "owned" }
                    Seg("PS Plus", src == "plus", iconRes = Ic.plus, modifier = Modifier.focusRequester(plusReq)) { src = "plus" }
                } else {
                    Row(Modifier.clip(RoundedCornerShape(50)).background(Color(0x14FFFFFF)).padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Icon(painterResource(Ic.cloudLock), null, Modifier.size(18.dp), tint = Palette.Text)
                        Text("PS Plus Premium Required", style = MaterialTheme.typography.labelMedium, color = Palette.Text)
                    }
                }
                Spacer(Modifier.weight(1f))
                SearchField(query, active = kbOpen, cursor = kbCursor, modifier = Modifier.onFocusChanged { searchFocused = it.hasFocus }.focusRequester(searchReq).focusProperties {
                    down = genReqs[gen] ?: genReqs.getValue("all")
                }) { kbOpen = true }
            }
            Spacer(Modifier.height(16.dp))
            // platform filter, on every tab (it folded away on Owned, from when owned cloud games were all PS5)
            Column {
                SegTrack(rect = true) {
                    // Down from any platform goes to the first genre chip, not the chip that happens to be below it
                    fun genMod(key: String) = Modifier.focusRequester(genReqs.getValue(key)).focusProperties { down = genreDown() }
                    Seg("All", gen == "all", modifier = genMod("all")) { gen = "all" }
                    Seg("PS5", gen == "PS5", iconRes = Ic.console("ps5"), modifier = genMod("PS5")) { gen = "PS5" }
                    Seg("PS4", gen == "PS4", iconRes = Ic.console("ps4"), modifier = genMod("PS4")) { gen = "PS4" }
                    Seg("PS3", gen == "PS3", iconRes = Ic.console("ps3"), modifier = genMod("PS3")) { gen = "PS3" }
                }
                Spacer(Modifier.height(12.dp))
            }
            // genre chips (scrollable): every genre the tab's games have, most common first
            // the row clips: 3 dp of each chip's box is room for the selector, 1 dp more around them, 8 dp between chips
            val genreLeftOn by remember { derivedStateOf { genreRowState.firstVisibleItemIndex > 0 || genreRowState.firstVisibleItemScrollOffset > 0 } }
            val genreLeftShadow by androidx.compose.animation.core.animateFloatAsState(if (genreLeftOn) 1f else 0f, tween(220), label = "genreLeftShadow")
            val genreRightShadow by androidx.compose.animation.core.animateFloatAsState(if (genreRowState.canScrollForward) 1f else 0f, tween(220), label = "genreRightShadow")
            TvLazyRow(state = genreRowState, modifier = Modifier.sideShadows({ genreLeftShadow }, { genreRightShadow }), horizontalArrangement = Arrangement.spacedBy(2.dp), contentPadding = PaddingValues(1.dp)) {
                rowItems(genreChips) { (key, label) ->
                    GenreChip(label, if (key == "all") null else Ic.genre(key), genre == key,
                        modifier = if (key == genreChips.first().first) Modifier.focusRequester(firstGenreReq) else Modifier) { genre = key }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                buildCount(entries.size),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Text2
            )
            Spacer(Modifier.height(12.dp))
            // the grid runs to the screen's bottom edge: a soft fade into the page colour (a plain gradient drawn on
            // top, no offscreen layer) instead of the third row being cut off by a hard edge; the bottom padding
            // lets the last row scroll up clear of it
            // a new tab, platform or genre fades its games in (not search: that would flicker on every letter), once the
            // new list's first frames are drawn
            val listShown = remember { booleanArrayOf(false) }
            val listFade = remember(src, gen, genre) { androidx.compose.animation.core.Animatable(if (listShown[0]) 0f else 1f) }
            SideEffect { listShown[0] = true }
            LaunchedEffect(listFade) {
                withFrameNanos { }
                withFrameNanos { }
                listFade.animateTo(1f, tween(220))
            }
            Box(Modifier.fillMaxSize()) {
            // the list fades out into the room at its ends: the shades used to be near-black over the black page, and
            // over the room they read as black bars. The top one only once it has scrolled (rows cut off under the count)
            val gridScrolled by remember { derivedStateOf { gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0 } }
            val gridTopShadow by androidx.compose.animation.core.animateFloatAsState(if (gridScrolled) 1f else 0f, tween(220), label = "gridTopShadow")
            TvLazyVerticalGrid(
                columns = TvGridCells.Fixed(6),
                state = gridState,
                horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
                contentPadding = PaddingValues(bottom = 80.dp),
                modifier = Modifier.fillMaxSize()
                    .graphicsLayer {
                        alpha = listFade.value; translationY = (1f - listFade.value) * 12.dp.toPx()
                        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                    }
                    .drawWithContent {
                        drawContent()
                        val h = size.height; val top = 48.dp.toPx() / h; val bot = 1f - 96.dp.toPx() / h
                        drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = 1f - gridTopShadow), top to Color.Black,
                            bot to Color.Black, 1f to Color.Transparent), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                    }
            ) {
                val keys = uniqueKeys(entries) { e -> e.first().let { it.conceptId.ifBlank { it.productId }.ifBlank { it.name } } }
                items(entries.size, key = { keys[it] }, contentType = { "tile" }) { i ->
                    val e = entries[i]
                    CloudLibTile(e.first(), e.map { it.platform.uppercase() }, remotePlayable(e),
                        plus = src == "owned" && licenseOf(e) == GameLicense.PLUS,
                        modifier = if (i == 0) Modifier.focusRequester(firstTileReq) else Modifier) { play(e) }
                }
            }
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = kbOpen,
            // drops down right under the search bar (same width), like the PS5's keyboard under its search field
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 88.dp, end = 41.dp).onFocusChanged { kbFocused = it.hasFocus },
            // opening: slides down from the search bar while fading in, the reverse of closing (it unfolded before, read as a pop)
            enter = androidx.compose.animation.slideInVertically(tween(260, easing = FastOutSlowInEasing)) { -it / 8 } + androidx.compose.animation.fadeIn(tween(220)),
            // closing only moves and fades it: shrinking re-measured all 50-odd keys every frame, and the fade was over
            // before the shrink, so it looked like it just vanished
            exit = androidx.compose.animation.slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { -it / 8 } + androidx.compose.animation.fadeOut(tween(240, easing = FastOutSlowInEasing))
        ) {
            OnScreenKeyboard(query, onChange = { query = it }, onDone = { kbOpen = false; runCatching { searchReq.requestFocus() } },
                onCursor = { kbCursor = it })
        }
    }
}

@Composable
private fun buildCount(n: Int): String = "$n streamable ${if (n == 1) "game" else "games"}"

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun IconBtn(iconRes: Int, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            // tv-material Surfaces ignore touch taps (Touch.kt): without it the back arrow, the filters and the tiles
            // only worked with a controller
            modifier = Modifier.padding(5.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused,
                containerColor = Color(0x14FFFFFF), focusedContainerColor = Palette.Text,
                contentColor = Palette.Text, focusedContentColor = Color.Black
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                Icon(painterResource(iconRes), null, Modifier.size(18.dp), tint = LocalContentColor.current)
            }
        }
        PsFocusRing(focused, 40.dp, inset = 5.dp)
    }
}

/** A scrolling row's edges fade out (into the room behind the page), each scaled 0..1 by how much is hidden that way. It
 *  used to paint the page colour over them, which over the room read as dark bars. Masked on the row's own small layer;
 *  read while drawing so the animation doesn't recompose the page. */
private fun Modifier.sideShadows(left: () -> Float, right: () -> Float): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val l = left()
        val r = right()
        if (l <= 0f && r <= 0f) return@drawWithContent
        val f = (56.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(1f / 3f)
        drawRect(Brush.horizontalGradient(0f to Color.Black.copy(alpha = 1f - l), f to Color.Black,
            1f - f to Color.Black, 1f to Color.Black.copy(alpha = 1f - r)), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }

/** The corners of the platform and genre filters: rectangles in the tiles' platform tag's proportion (its 6 dp on 24),
 *  where the All / Owned / PS Plus switch stays a pill (tabs). */
private val FILTER_CORNER = 7.dp

/** Whether the [Seg]s inside are the platform filter's rectangles (else the pill tabs). */
private val LocalRectSeg = androidx.compose.runtime.compositionLocalOf { false }

@Composable
private fun SegTrack(rect: Boolean = false, content: @Composable () -> Unit) {
    // each pill has 3 dp of room around it for the selector, so 6 dp to the track's edge and 10 dp between pills
    SegThumbTrack(
        Modifier.clip(if (rect) RoundedCornerShape(FILTER_CORNER + 3.dp) else RoundedCornerShape(50)).background(Color(0x8C121314)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        corner = if (rect) FILTER_CORNER else null,
        content = { CompositionLocalProvider(LocalRectSeg provides rect) { content() } }
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Seg(text: String, selected: Boolean, iconRes: Int? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val rect = LocalRectSeg.current
    Box(Modifier.segThumbItem(text, selected, inset = 3.dp), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(3.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(if (rect) RoundedCornerShape(FILTER_CORNER) else RoundedCornerShape(50)),
            colors = fadeSurfaceColors(focused,
                // selected: the track's sliding pill is the white behind it
                containerColor = Color(0x00000000),
                contentColor = if (selected) Color.Black else Palette.Text2,
                focusedContainerColor = if (selected) Color(0x00000000) else Color(0x26FFFFFF),
                focusedContentColor = if (selected) Color.Black else Palette.Text
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(
                // a minimum width: "All" alone came out almost round and crowded its neighbours' focus ring
                Modifier.widthIn(min = 64.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)
            ) {
                if (iconRes != null) Icon(painterResource(iconRes), null, Modifier.size(15.dp), tint = LocalContentColor.current)
                Text(text, style = MaterialTheme.typography.labelMedium)
            }
        }
        PsFocusRing(focused, if (rect) FILTER_CORNER + 3.dp else 40.dp, inset = 3.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GenreChip(label: String, iconRes: Int?, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(3.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(FILTER_CORNER)),
            colors = fadeSurfaceColors(focused,
                containerColor = if (selected) Palette.Text else Color(0x00000000),
                contentColor = if (selected) Color.Black else Palette.Text,
                focusedContainerColor = if (selected) Palette.Text else Color(0x1FFFFFFF),
                focusedContentColor = if (selected) Color.Black else Palette.Text
            ),
            border = ClickableSurfaceDefaults.border(
                border = Border(BorderStroke(1.dp, Color(0x4DFFFFFF)), shape = RoundedCornerShape(FILTER_CORNER)),
                focusedBorder = Border(BorderStroke(1.dp, Color(0x00FFFFFF)), shape = RoundedCornerShape(FILTER_CORNER))
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                if (iconRes != null) Icon(painterResource(iconRes), null, Modifier.size(14.dp), tint = LocalContentColor.current)
                Text(label, fontSize = 13.sp)
            }
        }
        PsFocusRing(focused, FILTER_CORNER + 3.dp, inset = 3.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SearchField(value: String, active: Boolean, cursor: Int = value.length, modifier: Modifier = Modifier, onOpen: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.Center) {
    Surface(
        onClick = onOpen,
        // as wide as the keyboard that drops down under it
        modifier = modifier.padding(5.dp).width(KEYBOARD_WIDTH).height(44.dp).tap(onOpen).onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = fadeSurfaceColors(focused,
            containerColor = Color(0x14FFFFFF), focusedContainerColor = Color(0x22FFFFFF)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f)
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(painterResource(Ic.search), null, Modifier.size(18.dp), tint = Palette.Muted)
            Box(Modifier.weight(1f)) {
                // typed through OnScreenKeyboard (a BasicTextField here was unreachable with the D-pad). The cursor is a
                // drawn 1.5 dp line right against the letters: a "|" glyph brought its own side spacing (a gap after the text)
                if (!active) Text(value.ifEmpty { "Search streamable games" }, color = if (value.isEmpty()) Palette.Muted else Palette.Text,
                    fontSize = 15.sp, maxLines = 1)
                else {
                    val c = cursor.coerceIn(0, value.length)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (c > 0) Text(value.substring(0, c), color = Palette.Text, fontSize = 15.sp, maxLines = 1, softWrap = false)
                        Box(Modifier.padding(horizontal = 0.5.dp).width(1.5.dp).height(18.dp).background(Palette.Text))
                        if (c < value.length) Text(value.substring(c), color = Palette.Text, fontSize = 15.sp, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
    PsFocusRing(focused, 27.dp, inset = 5.dp)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun LibTile(g: LibGame) {
    var focused by remember { mutableStateOf(false) }
    Box(Modifier.aspectRatio(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = {},
            modifier = Modifier.padding(5.dp).fillMaxSize().onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            colors = ClickableSurfaceDefaults.colors(containerColor = BlurBackdrop.card, focusedContainerColor = BlurBackdrop.card),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent))),
            glow = ClickableSurfaceDefaults.glow()
        ) {
            Box(Modifier.fillMaxSize()) {
                if (g.artKey != null) {
                    val part = if (g.artKey == "goose") "cover" else "icon"
                    AsyncImage(artUri(g.artKey, part), g.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(g.hue), Palette.Page))))
                }
                Box(
                    Modifier.padding(7.dp).clip(RoundedCornerShape(7.dp)).background(Color(0x6B000000)).padding(5.dp)
                ) {
                    Icon(painterResource(Ic.platform(g.gen)), g.gen, Modifier.size(16.dp), tint = Palette.Text)
                }
            }
        }
        PsFocusRing(focused, 13.dp)
    }
}

/** library tile for a scraped cloud game (real square master art) */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CloudLibTile(g: PlayableCloudGame, platforms: List<String>, remotePlay: Boolean,
                         /** claimed with PS Plus: its tag beside the platforms */
                         plus: Boolean, modifier: Modifier = Modifier,
                         onClick: () -> Unit) {
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    // warm the launch scene once focus rests here, as Home's row does: a PS Now game's concept lookup, the store art
    // and its layers were otherwise all fetched after the press, behind the black launch screen
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        runCatching {
            preloadLaunchAssets(context, LaunchTarget(
                title = g.name, mode = "cloud", kind = "cloud", artKey = null, hue = 0xFF2A6BFF,
                meta = "", steps = emptyList(), conceptId = g.conceptId.toLongOrNull(), productId = g.productId
            ))
        }
    }
    Box(Modifier.aspectRatio(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.padding(5.dp).fillMaxSize().tap(onClick).launchOrigin().onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            colors = ClickableSurfaceDefaults.colors(containerColor = BlurBackdrop.card, focusedContainerColor = BlurBackdrop.card),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent))),
            glow = ClickableSurfaceDefaults.glow()
        ) {
            Box(Modifier.fillMaxSize()) {
                val model = remember(g.imageUrl, g.conceptId, g.productId) {
                    stableImageRequest(context, g.imageUrl, "cloud:${g.conceptId.ifBlank { g.productId }}:square")
                }
                AsyncImage(
                    model,
                    g.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop
                )
                // both versions in one tile: the name without its platform suffix
                // no cloud icon: every game in the Cloud library streams from the cloud
                TileFocusTag(focused, platforms, remotePlay, cloud = false, title = if (platforms.size > 1) versionlessName(g.name) else g.name, plus = plus)
            }
        }
        PsFocusRing(focused, 13.dp)
    }
}

/**
 * A tile's platforms in one two-tone tag, icons only, split by a slash through the middle (both halves the same width).
 * PS5 is dark on light, the older console white on near-black, whichever comes first; without a PS5 the first is light. One platform: the same size, no split, its own
 * colour across (PS5 light, PS4 / PS3 dark), the icon in the left half and the name in the right.
 */
@Composable
internal fun SplitPlatformTag(platforms: List<String>,
                              /** the size against the library tile's tag (Home's smaller tiles: 0.8) */
                              scale: Float = 1f) {
    val two = platforms.size > 1
    val light = Color.White   // plain white (an off-white read grey next to the white text)
    val dark = Color(0xFF0B0B0D)
    // PS5 is the light colour, older consoles the dark one
    val soloLight = platforms.firstOrNull().orEmpty() == "PS5"
    val firstLight = !two || platforms[1] != "PS5"
    // one platform is a little shorter: its name had a wide empty margin either side at the split tag's width
    Box(Modifier.height(24.dp * scale).width((if (two) 74.dp else 60.dp) * scale).clip(RoundedCornerShape(6.dp * scale)).drawBehind {
        if (!two) { drawRect(if (soloLight) light else dark); return@drawBehind }
        val mid = size.width / 2f
        val lean = 3.5.dp.toPx() * scale
        // each half only its own colour, the second just a pixel under the first along the slash: one colour under the
        // whole tag showed through the other's smoothed edges and corners (a grey rim round a dark left half)
        drawPath(androidx.compose.ui.graphics.Path().apply {
            moveTo(mid + lean - 1f, 0f); lineTo(size.width, 0f); lineTo(size.width, size.height); lineTo(mid - lean - 1f, size.height); close()
        }, if (firstLight) dark else light)
        drawPath(androidx.compose.ui.graphics.Path().apply {
            moveTo(0f, 0f); lineTo(mid + lean, 0f); lineTo(mid - lean, size.height); lineTo(0f, size.height); close()
        }, if (firstLight) light else dark)
    }) {
        val first = platforms.firstOrNull().orEmpty()
        if (two) Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight().padding(end = 3.dp * scale), contentAlignment = Alignment.Center) {
                Icon(painterResource(Ic.platform(first)), first, Modifier.size(18.dp * scale), tint = if (firstLight) dark else Color.White)
            }
            Box(Modifier.weight(1f).fillMaxHeight().padding(start = 3.dp * scale), contentAlignment = Alignment.Center) {
                Icon(painterResource(Ic.platform(platforms[1])), platforms[1], Modifier.size(18.dp * scale), tint = if (firstLight) Color.White else dark)
            }
        } else Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            // one platform: no split, its colour across the tag. The icon where a split tag's first icon is (centred in
            // the left half: 8 dp in), the name centred in what's left between it and the right edge
            val soloInk = if (soloLight) dark else Color.White
            Spacer(Modifier.width(8.dp * scale))
            Icon(painterResource(Ic.platform(first)), null, Modifier.size(18.dp * scale), tint = soloInk)
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                Text(first, color = soloInk, fontSize = 11.sp * scale, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** A game's licence over its versions: bought on either console is bought. */
internal fun licenseOf(versions: List<PlayableCloudGame>): GameLicense =
    versions.fold(GameLicense.NONE) { l, g -> l.orStronger(g.license) }

/** Claimed with PS Plus: a square beside the platform tag, its height, in the play tags' black and faint outline. */
@Composable
internal fun PlusTag(scale: Float = 1f) {
    val shape = RoundedCornerShape(6.dp * scale)
    Box(Modifier.size(24.dp * scale).clip(shape).background(Color(0xFF0B0B0D)).border(1.dp, Color(0x2EFFFFFF), shape),
        contentAlignment = Alignment.Center) {
        Icon(painterResource(Ic.plus), "PS Plus", Modifier.size(15.dp * scale), tint = Color.White)
    }
}

/** How a game streams, beside its platform tag: Remote Play when it's on one of your consoles, and the cloud when it's
 *  there (locked without PS Plus Premium). */
@Composable
internal fun StreamIcons(remotePlay: Boolean, cloud: Boolean = true, size: androidx.compose.ui.unit.Dp = 19.dp) {
    if (remotePlay) Icon(painterResource(Ic.remotePlay), "Remote Play", Modifier.size(size), tint = Color.White)
    // the tag's own cloud: the Remote Play controller's line weight and height (the plain one looked thicker and higher)
    val locked = com.metallic.chiaki.cloudpadui.data.PremiumAccess.blocked
    // after the controller: in by the cloud's own empty margin (cloud 2.1 / 24, lock 1.6 / 24), so the gap reads as the
    // tag-to-controller one (the controller's margin, 8.4 / 64, is the empty space both gaps then share)
    val pull = if (remotePlay) size * ((if (locked) 1.6f else 2.1f) / 24f) else 0.dp
    if (cloud) Icon(painterResource(if (locked) Ic.cloudLock else com.pylux.stream.R.drawable.cp_ic_cloud_tag),
        "Cloud streaming", Modifier.offset(x = -pull).size(size), tint = Color.White)
}

/**
 * A game tile's tag, on the selected tile only (the Cloud library's and Home's recently played row): a shadow up from
 * the bottom edge over the art, and on it, bottom left, the platform tag and how the game streams. Read while drawing,
 * so the fade recomposes no tile.
 */
@Composable
internal fun androidx.compose.foundation.layout.BoxScope.TileFocusTag(focused: Boolean, platforms: List<String>,
                                                                     remotePlay: Boolean, cloud: Boolean = true,
                                                                     /** the game's name, over the tag */
                                                                     title: String? = null,
                                                                     /** Home's 130 dp tiles: everything at DebugFlags.homeTileTagSize, %
                                                                      *  (90 %; at 100 % two platforms and both icons didn't fit) */
                                                                     compact: Boolean = false,
                                                                     /** claimed with PS Plus */
                                                                     plus: Boolean = false) {
    if (platforms.isEmpty()) return
    val tagAlpha = androidx.compose.animation.core.animateFloatAsState(if (focused) 1f else 0f, tween(180), label = "tileTag")
    val tagLive by remember(tagAlpha) { derivedStateOf { tagAlpha.value > 0f } }
    if (!focused && !tagLive) return
    // 70 % of the tile: up behind the name, with room around the icons; dark at the edge so the tag reads on bright art
    // Home's tiles a little darker and taller (55 % / 92 % black over 75 %, was 45 % / 88 % over 70 %): their name and tag
    // sit on whatever the art has there, and bright art made some names hard to read
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if (compact) 0.75f else 0.7f)
        .graphicsLayer { alpha = tagAlpha.value }
        .background(if (compact) Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color(0x8C000000), 1f to Color(0xEB000000))
            else Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color(0x73000000), 1f to Color(0xE0000000))))
    val k = if (compact) com.metallic.chiaki.cloudpadui.data.DebugFlags.homeTileTagSize / 100f else 1f
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp * k).graphicsLayer { alpha = tagAlpha.value },
        verticalArrangement = Arrangement.spacedBy(9.dp * k)) {
        // the name grows with the tag: 12 at 80 % (and under), 13 at full size
        if (title != null) TileTitle(title, if (compact) (12f + ((k - 0.8f) / 0.2f).coerceIn(0f, 1f)).sp else 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp * k)) {
            SplitPlatformTag(platforms, scale = k)
            if (plus) PlusTag(k)
            StreamIcons(remotePlay, cloud, size = 19.dp * k)
        }
    }
}

/**
 * The selected tile's name, one line. Too long for the tile: after 2 s on its start it scrolls left at 20 dp/s, its
 * next copy following 28 dp behind, and rests 2 s again each time the start comes back round. The right edge fades
 * (the name runs on past it); the left one only while it's moving, easing in as it leaves and out as the start
 * arrives back, so the first letters are never faded while it rests. A name that fits stays still, unfaded.
 * (Compose's basicMarquee scrolled too fast to read and faded the first letters from the start.)
 */
@Composable
private fun TileTitle(title: String, fontSize: androidx.compose.ui.unit.TextUnit = 13.sp) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    var textW by remember(title) { mutableIntStateOf(0) }
    var boxW by remember { mutableIntStateOf(0) }
    val long = textW > 0 && boxW > 0 && textW > boxW
    val gapPx = with(density) { 28.dp.toPx() }
    val fadePx = with(density) { 10.dp.toPx() }
    val travel = textW + gapPx
    val offset = remember(title) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(long, travel) {
        offset.snapTo(0f)
        if (!long) return@LaunchedEffect
        val pxPerSec = with(density) { 20.dp.toPx() }
        while (true) {
            kotlinx.coroutines.delay(2000)
            offset.animateTo(travel, tween((travel / pxPerSec * 1000f).toInt(), easing = androidx.compose.animation.core.LinearEasing))
            offset.snapTo(0f)   // the copy behind is exactly where the first one started: no jump
        }
    }
    val style = TextStyle(color = Color.White, fontSize = fontSize, fontWeight = FontWeight.SemiBold)
    Box(Modifier.fillMaxWidth().onSizeChanged { boxW = it.width }.clipToBounds()
        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            if (!long) return@drawWithContent
            val o = offset.value
            val left = (minOf(o, travel - o) / fadePx).coerceIn(0f, 1f)
            val f = (fadePx / size.width.coerceAtLeast(1f)).coerceAtMost(0.3f)
            drawRect(Brush.horizontalGradient(0f to Color.Black.copy(alpha = 1f - left), f to Color.Black,
                1f - f to Color.Black, 1f to Color.Transparent), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
        }) {
        Row(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).graphicsLayer { translationX = -offset.value }) {
            Text(title, style = style, maxLines = 1, softWrap = false, modifier = Modifier.onSizeChanged { textW = it.width })
            if (long) {
                Spacer(Modifier.width(28.dp))
                Text(title, style = style, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** The games on your consoles, as keys a cloud game is matched against: concept ids, and names without their platform. */
internal fun remotePlayKeys(consoleGames: Map<String, List<com.metallic.chiaki.cloudpadui.data.Game>>): Set<String> =
    consoleGames.values.flatten().flatMap { g -> listOfNotNull(g.conceptId?.toString(), versionKey(g.name)) }
        .filter { it.isNotBlank() }.toSet()

internal fun isRemotePlayable(g: PlayableCloudGame, keys: Set<String>): Boolean =
    (g.conceptId.isNotBlank() && g.conceptId in keys) || versionKey(g.name) in keys

/** "Game™ (PS4)" / "Game PS5" / "Game" -> "game": the same game's versions share this key */
private val versionSuffix = Regex("""\s*[|\-–]?\s*[(\[]?\s*(ps[345]|playstation\s*[345])(\s*(&|and|/)\s*(ps[345]))?(\s*(edition|version))?\s*[)\]]?\s*$""", RegexOption.IGNORE_CASE)
/** A game's name without its platform suffix ("Grand Theft Auto V (PlayStation 5)" -> "Grand Theft Auto V"), for an
 *  entry holding both versions: the version is asked for after, so the name mustn't already pick one. */
internal fun versionlessName(name: String): String = name.replace(plusTag, " ").replace(versionSuffix, "").trim().ifBlank { name }
/** Sony's "(PlayStation Plus)" on a subscription copy, in front on one console and at the end on the other: "(PlayStation
 *  Plus) Ghost of Tsushima DIRECTOR'S CUT" (PS4), "Ghost of Tsushima DIRECTOR'S CUT (PlayStation Plus)" (PS5) */
private val plusTag = Regex("""\s*[(\[]\s*playstation\s*plus\s*[)\]]\s*""", RegexOption.IGNORE_CASE)
/** "Watch Dogs: Legion - Standard Edition" (PS4) is "Watch Dogs: Legion" (PS5) */
private val standardEdition = Regex("""\s*[:\-–]?\s*\bstandard\s+edition\s*$""", RegexOption.IGNORE_CASE)

internal fun versionKey(name: String): String = versionKeyMemo.getOrPut(name) { versionKeyOf(name) }

/** Each name's key once: Home's recently played row, its Cloud row and the library all ask for every catalog name. */
private val versionKeyMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

private fun versionKeyOf(name: String): String =
    name.replace(trademarks, "").replace(plusTag, " ").replace(versionSuffix, "").replace(standardEdition, "")
        // a PS5 remaster is the PS4 game's PS5 version: "Marvel's Spider-Man Remastered" (PS5) / "Marvel's Spider-Man"
        .replace(remasteredSuffix, "")
        // a VR word anywhere doesn't make it another game: "Five Nights at Freddy's VR: Help Wanted" (PS5) is the
        // PS4's "Five Nights at Freddy's: Help Wanted"
        .replace(vrWord, " ")
        .replace(spaces, " ").replace(spaceBeforePunct, "$1").trim().lowercase()
        .let { otherNames[it] ?: it }
        // every Ghost of Tsushima is one game, whatever follows the name (DIRECTOR'S CUT, Legends, on either console)
        .let { if ("ghost of tsushima" in it) "ghost of tsushima" else it }

/** Games whose versions are named differently on each console, as the one key they share. By full name, so nothing else
 *  matches (Part II stays its own game). */
private val otherNames = mapOf(
    // a PS5 remake under a new name: PS4's "The Last of Us Remastered"
    "the last of us part i" to "the last of us", "the last of us part 1" to "the last of us",
    // "FAR CRY®6" on PS5 (the mark stands in for the space), "FARCRY 6" on PS4. Ignoring spaces for every game would
    // make one of the PS5's "Farlands" and "Far Lands"
    "far cry6" to "far cry 6", "farcry 6" to "far cry 6",
    // PS4 sells only this edition; the PS5 one is "Horizon Zero Dawn Remastered". Not cut off every name: some games have
    // both a plain and a complete edition on one console
    "horizon zero dawn: complete edition" to "horizon zero dawn", "horizon zero dawn complete edition" to "horizon zero dawn",
    "horizon zero dawn - complete edition" to "horizon zero dawn"
)

// compiled once: these run for every game name each time Home rebuilds its lists (six new Regex objects per name were a
// good part of a ~0.4 s stall on the TV as a closed stream's dissolve played)
internal val trademarks = Regex("[™®©]")
private val spaces = Regex("""\s+""")
private val spaceBeforePunct = Regex("""\s+([:\-–])""")

private val remasteredSuffix = Regex("""\s*[:\-–]?\s*\bremastered\s*$""", RegexOption.IGNORE_CASE)
private val vrWord = Regex("""\b(playstation\s*vr2?|ps\s*vr2?|vr2?)\b""", RegexOption.IGNORE_CASE)

/** The PS4 title id ("CUSA24103") among a game's cloud versions, if any. */
internal fun ps4TitleId(versions: List<PlayableCloudGame>): String? =
    versions.firstNotNullOfOrNull { v -> listOf(v.productId, v.storeProductId).firstNotNullOfOrNull { id ->
        com.metallic.chiaki.cloudpadui.data.GameIcons.titleIdOf(id)?.takeIf { it.startsWith("CUSA") } } }

/**
 * Library entries: a game's PS5 and PS4 versions become one entry, PS5 first; everything else (another platform's
 * release, extra editions, a second copy) stays one entry each. Keeps the list's order. The pair is picked by exact
 * name first: an older platform's "Everybody's Golf®" shares the key (the mark is ignored) and made a group of
 * three, which used to leave all of them apart.
 */
internal fun groupVersions(games: List<PlayableCloudGame>): List<List<PlayableCloudGame>> {
    val byKey = LinkedHashMap<String, MutableList<PlayableCloudGame>>()
    games.forEach { g -> byKey.getOrPut(versionKey(g.name).ifBlank { g.productId }) { mutableListOf() }.add(g) }
    // the same name but for its apostrophe ("Marvel’s Spider-Man" on PS4, "Marvel's" on PS5): one game when one is only on
    // PS5 and the other only on PS4. Not in the key itself: PS4 has both "Everybody’s Golf" (2017) and "Everybody's Golf"
    // (the PS1 classic), two games
    fun on(list: List<PlayableCloudGame>, plat: String) = list.any { it.platform.equals(plat, ignoreCase = true) }
    byKey.keys.filter { '’' in it }.forEach { curly ->
        val a = byKey[curly] ?: return@forEach
        val plain = curly.replace('’', '\'')
        val b = byKey[plain] ?: return@forEach
        val aPs5 = on(a, "ps5"); val aPs4 = on(a, "ps4"); val bPs5 = on(b, "ps5"); val bPs4 = on(b, "ps4")
        if (aPs5 && !aPs4 && bPs4 && !bPs5) { a += b; byKey.remove(plain) }
        else if (aPs4 && !aPs5 && bPs5 && !bPs4) { b += a; byKey.remove(curly) }
    }
    return byKey.values.flatMap { group ->
        val ps5 = group.filter { it.platform.equals("ps5", ignoreCase = true) }
        val ps4 = group.filter { it.platform.equals("ps4", ignoreCase = true) }
        if (ps5.isEmpty() || ps4.isEmpty()) return@flatMap group.map { listOf(it) }
        fun bare(g: PlayableCloudGame) = versionlessName(g.name).lowercase()
        val (a, b) = ps5.firstNotNullOfOrNull { five -> ps4.firstOrNull { bare(it) == bare(five) }?.let { five to it } }
            ?: (ps5.first() to ps4.first())
        listOf(listOf(a, b)) + group.filter { it !== a && it !== b }.map { listOf(it) }
    }
}
