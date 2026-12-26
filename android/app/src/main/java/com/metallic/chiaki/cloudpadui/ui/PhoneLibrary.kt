package com.metallic.chiaki.cloudpadui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.data.PremiumAccess
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.cloudplay.model.GameLicense
import com.metallic.chiaki.cloudplay.model.CloudGame as PlayableCloudGame

/** What the library is showing, and how to change it (the state lives in LibraryScreen, shared with the TV's). */
internal class LibraryState(
    val src: String, val setSrc: (String) -> Unit, val gen: String, val setGen: (String) -> Unit,
    val genre: String, val setGenre: (String) -> Unit, val genres: List<Pair<String, String>>,
    val query: String, val setQuery: (String) -> Unit, val search: Boolean, val setSearch: (Boolean) -> Unit,
    val entries: List<List<PlayableCloudGame>>, val remote: (List<PlayableCloudGame>) -> Boolean, val play: (List<PlayableCloudGame>) -> Unit
)

private val SOURCES = listOf("all", "owned", "plus")

/** The Cloud library on a phone: search with the phone's own keyboard, the filters, a genre menu, two games to a row (four sideways). */
@OptIn(ExperimentalTvMaterial3Api::class, androidx.compose.animation.ExperimentalAnimationApi::class)
@Composable
internal fun PhoneLibrary(s: LibraryState, onBack: () -> Unit) {
    val size = LocalPhone.current ?: return
    val wide = size.wide
    var genreOpen by remember { mutableStateOf(false) }
    var genreBottom by remember { mutableFloatStateOf(0f) }
    val grid = rememberLazyGridState()
    val first = remember { FocusRequester() }
    LaunchedEffect(s.src, s.gen, s.genre, s.query) { grid.scrollToItem(0) }
    LaunchedEffect(PhoneUi.touching, s.entries.isEmpty()) {
        if (PhoneUi.touching) return@LaunchedEffect
        repeat(10) { withFrameNanos { }; if (runCatching { first.requestFocus() }.isSuccess && it > 2) return@LaunchedEffect }
    }
    // a controller's selected row goes to the middle, one movement that follows the selector for as long as it moves: a scroll per
    // press started again from a standstill each time, fell behind a held direction and left the rows off the middle
    val centring = androidx.compose.runtime.rememberCoroutineScope()
    val follow = rememberRowFollow(grid, top = 20.dp, bottom = if (wide) 54.dp else 60.dp)
    fun centre(i: Int) { if (!PhoneUi.touching) follow.to(i, centring) }
    androidx.activity.compose.BackHandler(enabled = genreOpen) { genreOpen = false }
    val searching = s.search || s.query.isNotBlank()
    // a new filter fades its games in (not each letter typed)
    val fade = remember(s.src, s.gen, s.genre) { Animatable(0f) }
    LaunchedEffect(fade) { fade.animateTo(1f, tween(240)) }

    val segments: @Composable (Modifier) -> Unit = { m ->
        if (PremiumAccess.blocked) Row(m.height(40.dp).clip(CircleShape).background(Color(0x14FFFFFF)).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(painterResource(Ic.cloudLock), null, Modifier.size(18.dp), tint = Color.White)
            Text("PS Plus Premium Required", style = phoneText(13.5f, 18f, 500))
        } else PhoneSegments(listOf("All" to null, "Owned" to null, "PS Plus" to Ic.plus), SOURCES.indexOf(s.src).coerceAtLeast(0), m) { s.setSrc(SOURCES[it]) }
    }
    val platforms: @Composable (Modifier) -> Unit = { m ->
        Row(m, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (g in listOf("all", "PS5", "PS4", "PS3")) {
                val on = s.gen == g
                PhoneTap({ s.setGen(g) }, (if (wide) Modifier.width(if (g == "all") 44.dp else 62.dp) else Modifier.weight(if (g == "all") .72f else 1f)).height(36.dp), corner = 8.dp, label = g, align = Alignment.Center) {
                    val shape = RoundedCornerShape(8.dp)
                    val ink by androidx.compose.animation.animateColorAsState(if (on) Color(0xFF0C0D0E) else Color(0xFFE2E4E8), tween(200), label = "gen")
                    val fill by androidx.compose.animation.animateColorAsState(if (on) Color.White else Color(0x0AFFFFFF), tween(200), label = "genFill")
                    Box(Modifier.fillMaxSize().clip(shape).background(fill).border(1.dp, if (on) Color.Transparent else Color(0x3DFFFFFF), shape))
                    if (g == "all") Text("All", style = phoneText(13f, 17f, 500, ink))
                    else Icon(painterResource(Ic.platform(g)), g, Modifier.width(34.dp).height(15.dp), tint = ink)
                }
            }
        }
    }
    val genreButton: @Composable () -> Unit = {
        val set = s.genre != "all"
        val turn = animateFloatAsState(if (genreOpen) 180f else 0f, tween(200), label = "genreTurn")
        val ink = if (set) Color(0xFF0C0D0E) else Color.White
        PhoneTap({ genreOpen = !genreOpen }, Modifier.onGloballyPositioned { genreBottom = it.boundsInRoot().bottom }.height(36.dp), corner = 18.dp, label = "Genre", align = Alignment.Center) {
            Box(Modifier.matchParentSize().clip(CircleShape).background(if (set) Color.White else Color(0x1AFFFFFF)).border(1.dp, if (set) Color.Transparent else Color(0x29FFFFFF), CircleShape))
            Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (set) Icon(painterResource(Ic.genre(s.genre)), null, Modifier.size(15.dp), tint = ink)
                Text(s.genres.firstOrNull { it.first == s.genre }?.second ?: "All genres", style = phoneText(13f, 17f, 500, ink), maxLines = 1)
                Icon(painterResource(Ic.chevronDown), null, Modifier.size(11.dp).graphicsLayer { rotationZ = turn.value }, tint = ink)
            }
        }
    }
    val n = s.entries.size
    val focus = LocalFocusManager.current
    // out of the search field: the selector goes to the first game found
    fun leaveSearch() {
        focus.clearFocus()
        if (!PhoneUi.touching && runCatching { first.requestFocus() }.isFailure) focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
    }

    Box(Modifier.fillMaxSize()) {
        RoomBackdrop()
        Column(Modifier.fillMaxSize().padding(start = if (wide) 34.dp + size.moreStart else 0.dp, end = if (wide) 34.dp + maxOf(0.dp, size.right - 46.dp) else 0.dp, top = if (wide) size.pageTop - 5.dp else size.pageTop)) {
            Row(Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                PhoneRound(Ic.chevronLeft, "Back", iconSize = 15.dp, onClick = onBack)
                Text("Cloud library", Modifier.weight(1f), style = phoneText(20f, 26f, 500), maxLines = 1)
                if (wide) PhoneSearch(s, Modifier.width(300.dp), ::leaveSearch)
            }
            if (!wide) {
                Spacer(Modifier.height(14.dp))
                PhoneSearch(s, Modifier.padding(horizontal = 20.dp).fillMaxWidth(), ::leaveSearch)
                Spacer(Modifier.height(12.dp))
                segments(Modifier.padding(horizontal = 20.dp).fillMaxWidth())
                platforms(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp).fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("$n streamable ${if (n == 1) "game" else "games"}", Modifier.weight(1f), style = phoneText(12.5f, 17f, 400, Palette.Text2))
                    genreButton()
                }
            } else Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                segments(Modifier.width(290.dp))
                platforms(Modifier)
                Spacer(Modifier.weight(1f))
                genreButton()
            }
            val rows = searching && !wide
            LazyVerticalGrid(GridCells.Fixed(if (rows) 1 else if (wide) 4 else 2),
                Modifier.fillMaxSize().imePadding().graphicsLayer { alpha = fade.value }
                    .phoneFade(top = if (wide) 14.dp else 20.dp, bottom = if (wide) 42.dp else 60.dp),
                state = grid, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 70.dp + size.bottom),
                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(if (rows) 0.dp else 17.dp)) {
                val keys = uniqueKeys(s.entries) { e -> e.first().let { it.conceptId.ifBlank { it.productId }.ifBlank { it.name } } }
                itemsIndexed(s.entries, key = { i, _ -> keys[i] }, contentType = { _, _ -> if (rows) "row" else "tile" }) { i, e ->
                    val t = remember(e, s.src) {
                        val g = e.first()
                        RecentGame("library:" + g.productId, if (e.size > 1) versionlessName(g.name) else g.name, 0L, e.toMutableList(), mutableListOf(), g.imageUrl.takeIf { it.isNotBlank() }, null,
                            "cloud:${g.conceptId.ifBlank { g.productId }}:square").phoneTile(remote = s.remote(e)).masterArt(e).copy(cloud = false, plus = s.src == "owned" && licenseOf(e) == GameLicense.PLUS)
                    }
                    val m = if (i == 0) Modifier.focusRequester(first) else Modifier
                    if (!rows) PhoneGridTile(t, m, onFocus = { centre(i) }) { s.play(e) }
                    else PhoneTap({ s.play(e) }, m.fillMaxWidth().height(68.dp), corner = 12.dp, onFocus = { centre(i) }, label = t.name, align = Alignment.CenterStart) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            PhoneArtSquare(t, Modifier.size(52.dp), corner = 8.dp)
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(t.name, style = phoneText(14.5f, 19f, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                PhoneTileTags(t)
                            }
                        }
                    }
                }
                if (s.entries.isEmpty()) items(1) {
                    Text(if (s.query.isNotBlank()) "No games match \"${s.query}\"" else "No games here", Modifier.padding(top = 20.dp), style = phoneText(14f, 20f, 400, Palette.Text2))
                }
            }
        }
        // the genre menu, under its button
        AnimatedVisibility(genreOpen, enter = fadeIn(tween(200)), exit = fadeOut(tween(160))) {
            Box(Modifier.fillMaxSize().background(Color(0x73000000)).tap { genreOpen = false }) {
                Column(Modifier.align(Alignment.TopEnd)
                    .padding(top = with(androidx.compose.ui.platform.LocalDensity.current) { genreBottom.toDp() } + 8.dp, end = if (wide) 54.dp + maxOf(0.dp, size.right - 46.dp) else 20.dp, bottom = 14.dp + size.bottom)
                    .animateEnterExit(enter = scaleIn(tween(200, easing = PhoneEase), .96f, TransformOrigin(1f, 0f)) + slideInVertically(tween(200, easing = PhoneEase)) { -it / 40 }, exit = scaleOut(tween(160), .97f, TransformOrigin(1f, 0f)))
                    .width(if (wide) 390.dp else 226.dp).phoneLift(14.dp, 20.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF232429)).phoneEdge(14.dp).tap { }
                    .verticalScroll(rememberScrollState())) {
                    s.genres.chunked(if (wide) 2 else 1).forEachIndexed { r, row ->
                        if (r > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF35363C)))
                        Row(Modifier.fillMaxWidth().height(52.dp)) {
                            for ((key, label) in row) PhoneTap({ s.setGenre(key); genreOpen = false }, Modifier.weight(1f).fillMaxHeight(), corner = 10.dp, pressTo = 1f, label = label, align = Alignment.CenterStart) { down ->
                                Box(Modifier.fillMaxSize().background(if (down) Color(0x14FFFFFF) else Color.Transparent))
                                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    if (key != "all") Icon(painterResource(Ic.genre(key)), null, Modifier.size(17.dp), tint = Color.White) else Spacer(Modifier.size(17.dp))
                                    Text(label, Modifier.weight(1f), style = phoneText(14f, 19f, 400), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (s.genre == key) Icon(painterResource(Ic.checkCircle), null, Modifier.size(16.dp), tint = Color.White)
                                }
                            }
                            if (row.size == 1 && wide) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** The search field: the phone's keyboard, opened at once when the library was opened to search. */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PhoneSearch(s: LibraryState, modifier: Modifier, onLeave: () -> Unit) {
    val req = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // Back with the keyboard up only puts the keyboard away. (The phone's own back does that by itself; a controller's comes
    // straight to the app, and closed the whole library)
    androidx.activity.compose.BackHandler(enabled = WindowInsets.isImeVisible) { keyboard?.hide(); onLeave() }
    var wanted by remember { mutableStateOf(s.search) }
    LaunchedEffect(Unit) { if (s.search) { kotlinx.coroutines.delay(260); runCatching { req.requestFocus() }; keyboard?.show() } }
    Row(modifier.height(42.dp).clip(CircleShape).background(Color(0x1AFFFFFF)).border(1.dp, Color(0x14FFFFFF), CircleShape).padding(start = 15.dp, end = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource(Ic.search), null, Modifier.size(17.dp), tint = Color(0xFFC9CCD2))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (s.query.isEmpty()) Text("Search your cloud games", style = phoneText(14.5f, 19f, 400, Palette.Muted), maxLines = 1)
            // only a finger on it (or a controller moving to it) opens the keyboard: with nothing else to focus on a touched
            // screen, the page handed it the focus as it opened
            BasicTextField(s.query, { s.setQuery(it) }, Modifier.fillMaxWidth()
                .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); wanted = true } }
                .focusProperties { canFocus = wanted || !PhoneUi.touching }
                .focusRequester(req).onFocusChanged { s.setSearch(it.isFocused) },
                singleLine = true, textStyle = phoneText(14.5f, 19f), cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrect = false), keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); onLeave() }))
        }
        if (s.query.isNotEmpty()) PhoneTap({ s.setQuery("") }, Modifier.size(32.dp), corner = 16.dp, label = "Clear", align = Alignment.Center) {
            Icon(painterResource(com.pylux.stream.R.drawable.ic_close_white), null, Modifier.size(15.dp), tint = Color(0xFFC9CCD2))
        }
    }
}
