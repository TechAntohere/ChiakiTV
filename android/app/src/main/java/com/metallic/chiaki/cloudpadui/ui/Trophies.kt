package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.foundation.lazy.list.TvLazyColumn
import androidx.tv.foundation.lazy.list.items
import androidx.tv.material3.*
import coil.compose.AsyncImage
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.trophy.model.Trophy
import com.metallic.chiaki.trophy.model.TrophyCounts
import com.metallic.chiaki.trophy.model.TrophyTitleDetail
import com.metallic.chiaki.trophy.model.TrophyTitleSummary
import com.metallic.chiaki.trophy.model.TrophyType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The streamed cloud game's trophies for the stream menu: the activity loads [detail] in the background (the same
 * TrophyRepository match the unlock watcher uses); the card shows the summary, [onOpen] opens [TrophyList].
 */
class StreamTrophies(val gameTitle: String, artUrl: String?) {
    var artUrl by mutableStateOf(artUrl)
    /** the game's 16:9 art behind the list, dimmed (looked up when the list opens: GameBackdrops) */
    var backdropUrl by mutableStateOf<String?>(null)
    var detail by mutableStateOf<TrophyTitleDetail?>(null)
    /** loaded and no trophy list matched (or the request failed): the card hides */
    var unavailable by mutableStateOf(false)
    var onOpen: () -> Unit = {}
    /** Comparing with a friend (their name): the list shows both of you. Their progress from the compare list, which of
     *  this game's trophies they have (trophy id -> when) once loaded */
    var compareName: String? = null
    var theirPercent = 0
    var theirEarnedTotal = 0
    var theirEarned by mutableStateOf<Map<Int, Long>?>(null)
}

internal fun tierColor(type: TrophyType): Color = when (type) {
    TrophyType.PLATINUM -> Color(0xFF9FC4FF)
    TrophyType.GOLD -> Color(0xFFE7B84A)
    TrophyType.SILVER -> Color(0xFFC9CCD3)
    TrophyType.BRONZE -> Color(0xFFC9875A)
}

internal fun tierName(type: TrophyType): String = when (type) {
    TrophyType.PLATINUM -> "Platinum"
    TrophyType.GOLD -> "Gold"
    TrophyType.SILVER -> "Silver"
    TrophyType.BRONZE -> "Bronze"
}

/** PSN trophyRare: 0 ultra rare, 1 very rare, 2 rare, 3 common */
private fun rarityName(rarity: Int?): String? = when (rarity) {
    0 -> "Ultra rare"
    1 -> "Very rare"
    2 -> "Rare"
    3 -> "Common"
    else -> null
}

internal fun TrophyCounts.of(type: TrophyType): Int = when (type) {
    TrophyType.PLATINUM -> platinum
    TrophyType.GOLD -> gold
    TrophyType.SILVER -> silver
    TrophyType.BRONZE -> bronze
}

/** The tier's cup, the PlayStation App's own art (bronze: its silver cup recoloured - the app ships no bronze file). */
@Composable
internal fun TierCup(type: TrophyType, size: Dp) {
    val art = when (type) {
        TrophyType.PLATINUM -> com.pylux.stream.R.drawable.trophy_platinum
        TrophyType.GOLD -> com.pylux.stream.R.drawable.trophy_gold
        TrophyType.SILVER -> com.pylux.stream.R.drawable.trophy_silver
        TrophyType.BRONZE -> com.pylux.stream.R.drawable.trophy_bronze
    }
    Image(painterResource(art), tierName(type), Modifier.size(size))
}

/** White progress ring with the percentage in the middle, drawn like the controller card's battery ring; the label
 *  grows with [size]. Null = still loading
 *  (the empty track only). */
@Composable
internal fun TrophyRing(percent: Int?, size: Dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = 2.4.dp.toPx()   // the controller card's battery ring
            val arc = Size(this.size.width - sw, this.size.height - sw)
            val tl = Offset(sw / 2, sw / 2)
            drawArc(Color(0x1FFFFFFF), -90f, 360f, false, style = Stroke(sw), topLeft = tl, size = arc)
            if (percent != null && percent > 0)
                drawArc(Color.White, -90f, 360f * percent.coerceIn(0, 100) / 100f, false,
                    style = Stroke(sw, cap = StrokeCap.Round), topLeft = tl, size = arc)
        }
        if (percent != null)
            Text("$percent%", fontSize = (size.value * 0.22f).sp, fontWeight = FontWeight.Normal, color = Palette.Text)
    }
}

/** Full-screen trophy list over the stream (cloud games): PS5 layout, hidden trophies masked until triangle. */
object TrophyList {
    /** [summary]: open at once from a game's summary (name, progress, counts) while [t]'s trophies are still loading;
     *  they appear when [StreamTrophies.detail] is set ([StreamTrophies.unavailable] = they couldn't be loaded). */
    fun show(activity: Activity, t: StreamTrophies, summary: TrophyTitleSummary? = null) {
        if (t.detail == null && summary == null) return
        val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
        val view = ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                        TrophyListScreen(t, summary)
                    }
                } }
            }
        }
        d.setContentView(view)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setDimAmount(0f)
            setWindowAnimations(com.pylux.stream.R.style.PopupFade)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowInsetsControllerCompat(this, decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            PhoneUi.bars(this)
        }
        d.setCancelable(true)
        if (BlurBackdrop.image == null || activity !is com.metallic.chiaki.cloudpadui.CloudPadHomeActivity) BlurBackdrop.capture(activity)
        CoverHome.attach(activity, d)
        d.show()
    }
}

@Composable
private fun TrophyListScreen(t: StreamTrophies, fallback: TrophyTitleSummary?) {
    var reveal by remember { mutableStateOf(false) }
    val detail = t.detail
    val trophies = remember(detail) { detail?.trophies?.sortedBy { it.trophyId }.orEmpty() }
    val hasHidden = remember(trophies) { trophies.any { it.hidden && !it.earned } }
    val first = remember { FocusRequester() }
    // the first trophy takes the focus once the list is there (the screen can open before it loads)
    LaunchedEffect(trophies.isNotEmpty()) { if (trophies.isNotEmpty()) runCatching { first.requestFocus() } }
    // until the trophies arrive the header shows the game's summary from the games list
    val s = detail?.summary ?: fallback ?: return
    val earned = s.earnedTrophies.total
    val defined = s.definedTrophies.total

    Box(
        Modifier.fillMaxSize().onPreviewKeyEvent { e ->
            // triangle: show / hide every hidden trophy's name and description
            if (hasHidden && e.type == KeyEventType.KeyDown && e.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_Y) {
                reveal = !reveal; true
            } else false
        }
    ) {
        BackdropFill()
        GameBackdrop(t)
        // no bottom padding: the list runs to the screen's edge, under the fade (cut 36 dp above it, the rows ended
        // in a hard edge where the fade was only partly in)
        Column(Modifier.fillMaxSize().riseIn().then(trophyPad())) {
            if (LocalPhone.current != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PhoneBack()
                    Text(t.gameTitle, Modifier.weight(1f), style = phoneText(17f, 22f, 500), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TrophyRing(s.progressPercent, 44.dp)
                }
                Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 12.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    val name = t.compareName
                    if (name != null) {
                        Text("You  $earned/$defined", style = phoneText(14f, 19f, 500))
                        Text("$name  ${t.theirEarnedTotal}/$defined", style = phoneText(14f, 19f, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text("$earned/$defined", style = phoneText(14f, 19f, 400, Palette.Text2))
                        listOf(TrophyType.PLATINUM, TrophyType.GOLD, TrophyType.SILVER, TrophyType.BRONZE).forEach { type ->
                            if (s.definedTrophies.of(type) > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TierCup(type, 20.dp); Text("${s.earnedTrophies.of(type)}/${s.definedTrophies.of(type)}", style = phoneText(13f, 18f, 500)) }
                        }
                    }
                }
            }
            // header: game, then progress / earned / tiers (PS5 trophy list)
            else Row(verticalAlignment = Alignment.CenterVertically) {
                // the whole picture in a square tile, as in the games list: PS4 icons are 16:9 and were cropped to fill it
                if (t.artUrl != null) Box(Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    AsyncImage(t.artUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                Spacer(Modifier.width(14.dp))
                Text(t.gameTitle, fontSize = 26.sp, fontWeight = FontWeight.W500, color = Palette.Text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TrophyRing(s.progressPercent, 52.dp)
                Spacer(Modifier.width(22.dp))
                Column {
                    Text(if (t.compareName != null) "You" else "Earned", fontSize = 13.sp, color = Palette.Text2)
                    Text("$earned/$defined", fontSize = 20.sp, color = Palette.Text)
                }
                // comparing: their ring and count beside yours, the tier counts left out (two sets read as clutter)
                t.compareName?.let { name ->
                    Spacer(Modifier.width(30.dp))
                    TrophyRing(t.theirPercent, 52.dp)
                    Spacer(Modifier.width(22.dp))
                    Column {
                        Text(name, fontSize = 13.sp, color = Palette.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 160.dp))
                        Text("${t.theirEarnedTotal}/$defined", fontSize = 20.sp, color = Palette.Text)
                    }
                }
                if (t.compareName == null) listOf(TrophyType.PLATINUM, TrophyType.GOLD, TrophyType.SILVER, TrophyType.BRONZE).forEach { type ->
                    if (s.definedTrophies.of(type) == 0) return@forEach
                    Spacer(Modifier.width(22.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TierCup(type, 26.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("${s.earnedTrophies.of(type)}/${s.definedTrophies.of(type)}", fontSize = 18.sp, color = Palette.Text)
                    }
                }
            }
            Spacer(Modifier.height(byPhone(18.dp, 10.dp)))
            Text(when {
                detail != null -> "All trophies: ${trophies.size}"
                t.unavailable -> "Couldn't load the trophies. Press Back and try again"
                else -> "Loading trophies…"
            }, fontSize = byPhone(15.sp, 12.5.sp), color = Palette.Text2, modifier = if (LocalPhone.current != null) Modifier.padding(start = 4.dp) else Modifier)
            if (t.compareName != null && LocalPhone.current == null) Row(Modifier.fillMaxWidth().padding(end = 24.dp)) {
                Spacer(Modifier.weight(1f))
                Text("You", fontSize = 13.sp, color = Palette.Text2, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(COMPARE_COL))
                Text(t.compareName ?: "", fontSize = 13.sp, color = Palette.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(COMPARE_COL))
            }
            Spacer(Modifier.height(byPhone(12.dp, 8.dp)))
            // PS5 list scrolling (only near the edges): the TV list's own rule re-centred it on every press, so it was
            // always scrolling and loading rows - the lag
            val listState = androidx.tv.foundation.lazy.list.rememberTvLazyListState()
            // The list fades out at its edges itself (a mask on the rows), so the game's art shows through: the dark
            // bands drawn over it before (the other lists' look) sat on the art as ugly shadows. The top edge fades
            // once it has scrolled, the bottom one always (the list runs to the screen's edge)
            val scrolled by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 } }
            val topFade by androidx.compose.animation.core.animateFloatAsState(if (scrolled) 1f else 0f,
                androidx.compose.animation.core.tween(220), label = "trophyTopFade")
            Box(Modifier.fillMaxSize()
                .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    val h = size.height.coerceAtLeast(1f)
                    val top = (48.dp.toPx() / h).coerceAtMost(0.4f)
                    val bottom = 1f - (110.dp.toPx() / h).coerceAtMost(0.4f)
                    drawRect(Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 1f - topFade), top to Color.Black, bottom to Color.Black, 1f to Color.Transparent),
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                }) {
            PsListScope(listState, horizontal = false) { psMod ->
            TvLazyColumn(
                psMod.fillMaxSize(),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 96.dp)   // the last rows scroll clear of the fade / hint
            ) {
                items(trophies, key = { it.groupId + ":" + it.trophyId }, contentType = { "trophy" }) { tr ->
                    TrophyRow(tr, reveal, if (tr === trophies.first()) Modifier.focusRequester(first) else Modifier,
                        compare = t.compareName != null, theirs = t.theirEarned?.let { m -> m[tr.trophyId] ?: -1L })
                }
            }
            }
            }
        }
        if (hasHidden && LocalPhone.current != null) {
            PhoneTap({ reveal = !reveal }, Modifier.align(Alignment.BottomCenter).padding(bottom = maxOf(22.dp, (LocalPhone.current?.bottom ?: 0.dp) + 8.dp)).height(42.dp), corner = 21.dp, align = Alignment.Center) {
                Box(Modifier.matchParentSize().phoneLift(21.dp, 12.dp).clip(RoundedCornerShape(21.dp)).background(Color(0xF0191A1E)).phoneEdge(21.dp, 1.4f))
                Text(if (reveal) "Hide hidden trophies" else "Show hidden trophies", Modifier.padding(horizontal = 18.dp), style = phoneText(13.5f, 18f, 500))
            }
        } else if (hasHidden) {
            Row(
                Modifier.align(Alignment.BottomEnd).padding(end = 40.dp, bottom = 28.dp)
                    .clip(RoundedCornerShape(10.dp)).background(Color.Black).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Press ", fontSize = 15.sp, color = Palette.Text)
                // the PS5 button glyph (white disc, triangle cut out), as the console shows it in its own prompts
                Image(painterResource(com.pylux.stream.R.drawable.ic_shortcut_triangle_white), "Triangle", Modifier.padding(horizontal = 4.dp).size(22.dp))
                Text(if (reveal) " to hide hidden trophies" else " to reveal hidden trophies", fontSize = 15.sp, color = Palette.Text)
            }
        }
    }
}

private val dateFormat = SimpleDateFormat("d/M/yyyy H:mm", Locale.getDefault())
private val shortDate = SimpleDateFormat("d/M/yyyy", Locale.getDefault())
private val COMPARE_COL = 110.dp

/** One player's column in the comparison: a check circle and the date when earned (white), "Locked" (dim), "…" still loading. */
@Composable
private fun CompareStatus(earnedAt: Long?) {
    Box(Modifier.width(COMPARE_COL), contentAlignment = Alignment.Center) {
        when {
            earnedAt == null -> Text("…", fontSize = 14.sp, color = Palette.Muted)
            earnedAt < 0 -> Text("Locked", fontSize = 13.sp, color = Palette.Muted)
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(Ic.checkCircle), null, Modifier.size(14.dp), tint = Palette.Text)
                Text(if (earnedAt > 0) shortDate.format(Date(earnedAt)) else "Earned", fontSize = 13.sp, color = Palette.Text,
                    modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun TrophyRow(tr: Trophy, reveal: Boolean, modifier: Modifier,
                      /** comparing: a You and a Them column instead of the date; [theirs] = when they earned it, -1 not
                       *  earned, null still loading */
                      compare: Boolean = false, theirs: Long? = null) {
    var focused by remember { mutableStateOf(false) }
    val masked = tr.hidden && !tr.earned && !reveal
    val context = androidx.compose.ui.platform.LocalContext.current
    // the icon decoded at the tile's size (it was the full image, per row, while scrolling)
    val icon = remember(tr.iconUrl) { coil.request.ImageRequest.Builder(context).data(tr.iconUrl).size(160).crossfade(false).build() }   // no fade: rows coming in while scrolling drew two layers }
    Box(Modifier.psListItem(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = {},
            modifier = modifier.fillMaxWidth().padding(4.dp).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
            // see-through (20 % of the card colour), so the game's art behind the list shows in the cards too
            colors = ClickableSurfaceDefaults.colors(containerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f),
                focusedContainerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(androidx.compose.foundation.BorderStroke(0.dp, Color.Transparent)))
        ) {
            if (LocalPhone.current != null) Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(50.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    if (masked) TierCup(tr.type, 26.dp)
                    else AsyncImage(icon, tr.name, Modifier.fillMaxSize().alpha(if (tr.earned) 1f else 0.45f), contentScale = ContentScale.Crop)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(if (masked) "Hidden trophy" else tr.name, style = phoneText(14.5f, 20f, 700, if (tr.earned) Palette.Text else Palette.Text2), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (masked) "Its name and description are hidden" else tr.detail, style = phoneText(12.5f, 17f, 400, Color(0xFFD2D5DC)), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TierCup(tr.type, 14.dp)
                        fun at(ms: Long?) = when { ms == null -> "…"; ms < 0 -> "Locked"; ms > 0 -> shortDate.format(Date(ms)); else -> "Earned" }
                        val mine = at(if (tr.earned) tr.earnedDateTimeMs ?: 0L else -1L)
                        Text(if (compare) "You: $mine  ·  Them: ${at(theirs)}" else listOfNotNull(tr.earnedRate?.let { "${"%.1f".format(it)}% of players" }, mine).joinToString("  ·  "),
                            style = phoneText(11.5f, 16f, 400, Color(0xFFA9AFBD)), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                // icon: the trophy's own art; locked ones dimmed, masked hidden ones a plain tier cup
                Box(Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    if (masked) TierCup(tr.type, 30.dp)
                    else AsyncImage(icon, tr.name, Modifier.fillMaxSize().alpha(if (tr.earned) 1f else 0.45f), contentScale = ContentScale.Crop)
                }
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (masked) "Hidden trophy" else tr.name, fontSize = 18.sp, fontWeight = FontWeight.W600,
                        color = if (tr.earned) Palette.Text else Palette.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    Text(if (masked) "Its name and description are hidden" else tr.detail, fontSize = 14.sp, color = Palette.Text2,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TierCup(tr.type, 15.dp)
                        Spacer(Modifier.width(6.dp))
                        val rare = listOfNotNull(rarityName(tr.rarity), tr.earnedRate?.let { "${"%.1f".format(it)}% of players earned" })
                        Text((listOf(tierName(tr.type)) + rare).joinToString("  |  "), fontSize = 13.sp, color = Palette.Muted)
                    }
                }
                Spacer(Modifier.width(18.dp))
                if (compare) {
                    CompareStatus(if (tr.earned) tr.earnedDateTimeMs ?: 0L else -1L)
                    CompareStatus(theirs)
                } else
                Text(tr.earnedDateTimeMs?.takeIf { tr.earned }?.let { dateFormat.format(Date(it)) } ?: "Locked",
                    fontSize = 14.sp, color = if (tr.earned) Palette.Text2 else Palette.Muted)
            }
        }
        PsFocusRing(focused, 18.dp, inset = 4.dp)
    }
}

/**
 * The game's 16:9 art filling the screen behind the trophy list, dimmed so the rows stay readable: a little darker behind
 * the header, evenly below (no band into the page colour: the list fades itself out). Fades in once it has loaded;
 * nothing when the game has none (the plain backdrop stays).
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.GameBackdrop(t: StreamTrophies) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(t.gameTitle) {
        if (t.backdropUrl == null) com.metallic.chiaki.cloudpadui.data.GameBackdrops.find(ctx, t.gameTitle)?.let { t.backdropUrl = it }
    }
    val url = t.backdropUrl ?: return
    var loaded by remember(url) { mutableStateOf(false) }
    val shown by androidx.compose.animation.core.animateFloatAsState(if (loaded) 1f else 0f,
        androidx.compose.animation.core.tween(420), label = "trophyBackdrop")
    // a phone held upright sees a narrow part of it: the one right of the middle, where these pictures have their characters (as on Home)
    AsyncImage(url, null, Modifier.fillMaxSize().graphicsLayer { alpha = shown }, contentScale = ContentScale.Crop,
        alignment = if (LocalPhone.current?.wide == false) androidx.compose.ui.BiasAlignment(.32f, 0f) else Alignment.Center,
        onSuccess = { loaded = true })
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = shown }.background(Brush.verticalGradient(
        0f to Color(0xD9060709), 0.35f to Color(0xBF060709), 1f to Color(0xC7060709))))
}

/** A list's ends fade out into what's behind it (the room): the top one once it has scrolled, the bottom always. The
 *  shades used to be near-black over the black page; over the room they read as dark bars. */
internal fun Modifier.listEdgeFade(state: androidx.tv.foundation.lazy.list.TvLazyListState, bottom: androidx.compose.ui.unit.Dp = 110.dp): Modifier = composed {
    val scrolled by remember(state) { androidx.compose.runtime.derivedStateOf { state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0 } }
    val topFade by androidx.compose.animation.core.animateFloatAsState(if (scrolled) 1f else 0f,
        androidx.compose.animation.core.tween(220), label = "listEdgeTop")
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val h = size.height.coerceAtLeast(1f)
        val t = (48.dp.toPx() / h).coerceAtMost(0.4f)
        val b = 1f - (bottom.toPx() / h).coerceAtMost(0.4f)
        drawRect(Brush.verticalGradient(0f to Color.Black.copy(alpha = 1f - topFade), t to Color.Black, b to Color.Black, 1f to Color.Transparent),
            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }
}

/** The list's top edge once it has scrolled: rows fade under the header instead of being cut off, as the Cloud
 *  library's grid does (same 48 dp, same colours as the bottom fade, drawn without an offscreen layer). */
@Composable
internal fun androidx.compose.foundation.layout.BoxScope.ListTopFade(state: androidx.tv.foundation.lazy.list.TvLazyListState) {
    val scrolled by remember(state) { androidx.compose.runtime.derivedStateOf { state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0 } }
    val shown by androidx.compose.animation.core.animateFloatAsState(if (scrolled) 1f else 0f,
        androidx.compose.animation.core.tween(220), label = "listTopFade")
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(48.dp).drawWithContent {
        drawRect(Brush.verticalGradient(listOf(if (BlurBackdrop.active) Color(0xCC060709) else Palette.Page, Color.Transparent)), alpha = shown)
    })
}
