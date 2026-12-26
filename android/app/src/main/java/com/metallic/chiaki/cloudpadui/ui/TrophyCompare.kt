package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.SharedGameComparison
import com.metallic.chiaki.trophy.model.TrophyAccountSummary
import com.metallic.chiaki.trophy.model.TrophyType
import kotlinx.coroutines.launch

/**
 * Your trophies against a friend's, for every game you both have (the friend profile card's Compare trophies): both
 * levels on top, then a row per game, most played together first, with each of your progress and gold / silver /
 * bronze side by side. A row opens that game's trophy list with both of you in it. All white, as the Trophies screen.
 */
object TrophyCompare {
    class Data(
        val friendAccountId: String, val friendName: String, val friendAvatar: String,
        val mine: TrophyAccountSummary?, val theirs: TrophyAccountSummary?,
        val myAvatar: String, val myName: String,
        val games: List<SharedGameComparison>
    )

    fun show(activity: Activity, prefs: Preferences, data: Data) {
        val d = com.metallic.chiaki.cloudpadui.data.ConfirmKeyDialog(activity)
        d.setContentView(ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) { TrophyCompareScreen(activity, prefs, data) }
                } }
            }
        })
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
        BlurBackdrop.capture(activity)
        CoverHome.attach(activity, d)
        d.show()
    }
}

@Composable
private fun TrophyCompareScreen(activity: Activity, prefs: Preferences, data: TrophyCompare.Data) {
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    // The first game takes the focus (and its selector) once this screen's window has the focus and the list has laid it
    // out. Asked for on the first frames, before the window was focused, it didn't take and nothing was selected. Once
    // only: coming back from a game's trophies keeps where you were
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    var placedFocus by remember { mutableStateOf(false) }
    LaunchedEffect(windowFocused) {
        if (placedFocus || !windowFocused || data.games.isEmpty()) return@LaunchedEffect
        repeat(10) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { first.requestFocus() }.isSuccess) { placedFocus = true; return@LaunchedEffect }
        }
    }
    val youAhead = data.games.count { it.myProgressPercent > it.theirProgressPercent }
    val theyAhead = data.games.count { it.theirProgressPercent > it.myProgressPercent }

    Box(Modifier.fillMaxSize()) {
        RoomBackdrop()
        // no bottom padding: the list runs under the bottom fade to the screen's edge (see TrophyListScreen)
        Column(Modifier.fillMaxSize().riseIn().then(trophyPad())) {
            if (LocalPhone.current != null) {
                Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) { PhoneBack(); Text("Compare trophies", style = phoneText(20f, 26f, 500)) }
                Row(Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    CompareWho(data.myAvatar, "You", data.mine?.level); CompareWho(data.friendAvatar, data.friendName, data.theirs?.level)
                }
            } else
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Compare trophies", fontSize = 30.sp, fontWeight = FontWeight.W400, color = Palette.Text, modifier = Modifier.weight(1f))
                CompareWho(data.myAvatar, "You", data.mine?.level)
                Spacer(Modifier.width(40.dp))
                CompareWho(data.friendAvatar, data.friendName, data.theirs?.level)
            }
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${data.games.size} ${if (data.games.size == 1) "game" else "games"} you both have", fontSize = 15.sp,
                    color = Palette.Text2, modifier = Modifier.weight(1f))
                if (data.games.isNotEmpty() && LocalPhone.current == null)
                    Text("You're ahead in $youAhead  ·  ${data.friendName} in $theyAhead", fontSize = 15.sp, color = Palette.Text2)
            }
            Spacer(Modifier.height(12.dp))
            if (data.games.isEmpty()) Text("No games in common yet", fontSize = 16.sp, color = Palette.Text2)
            else {
                val listState = androidx.tv.foundation.lazy.list.rememberTvLazyListState()
                // the top edge fades once scrolled, as the trophy lists' do (rows were cut off under the header)
                Box(Modifier.fillMaxSize()) {
                PsListScope(listState, horizontal = false) { psMod ->
                    TvLazyColumn(psMod.fillMaxSize().listEdgeFade(listState), state = listState, verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 96.dp)) {
                        items(data.games, key = { it.mine?.npCommunicationId ?: it.gameName }, contentType = { "game" }) { g ->
                            CompareGameRow(g, data.friendName, if (g === data.games.first()) Modifier.focusRequester(first) else Modifier) {
                                val mine = g.mine ?: return@CompareGameRow
                                scope.launch {
                                    TrophyGames.openGame(activity, prefs, mine, TrophyCompareTarget(
                                        data.friendAccountId, data.friendName, g.theirProgressPercent, g.theirEarned.total))
                                }
                            }
                        }
                    }
                }
                }
            }
        }
    }
}

/** One player in the header: picture, name, level badge and level. */
@Composable
private fun CompareWho(avatar: String, name: String, level: Int?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(50)).background(Color(0xFF34436A)), contentAlignment = Alignment.Center) {
            if (avatar.isNotBlank()) AsyncImage(avatar, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(name.take(1).uppercase(), fontSize = 18.sp, fontWeight = FontWeight.W600, color = Palette.Text)
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(name, fontSize = 13.sp, color = Palette.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                LevelBadge(24.dp)
                Spacer(Modifier.width(6.dp))
                Text(level?.toString() ?: "–", fontSize = 20.sp, color = Palette.Text)
            }
        }
    }
}

@Composable
private fun CompareGameRow(g: SharedGameComparison, friendName: String, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val icon = remember(g.gameIconUrl) { coil.request.ImageRequest.Builder(context).data(g.gameIconUrl).size(192).crossfade(false).build() }
    Box(Modifier.psListItem(), contentAlignment = Alignment.Center) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth().padding(4.dp).tap(onClick).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(14.dp)),
            // see-through (20 % of the card colour) like the per-game list's over its art: the room shows in the cards too
            colors = ClickableSurfaceDefaults.colors(containerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f),
                focusedContainerColor = BlurBackdrop.card.copy(alpha = BlurBackdrop.card.alpha * 0.2f)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(0.dp, Color.Transparent)))
        ) {
            if (LocalPhone.current != null) Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(50.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                        AsyncImage(icon, g.gameName, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(com.metallic.chiaki.trophy.TrophyMatcher.displayTitle(g.gameName), style = phoneText(14.5f, 20f, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        PlatformTag(g.platform)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    CompareSide("You", g.myProgressPercent, g.myEarned, ahead = g.myProgressPercent > g.theirProgressPercent, modifier = Modifier.weight(1f))
                    CompareSide(friendName, g.theirProgressPercent, g.theirEarned, ahead = g.theirProgressPercent > g.myProgressPercent, modifier = Modifier.weight(1f))
                }
            } else
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF26282C)), contentAlignment = Alignment.Center) {
                    AsyncImage(icon, g.gameName, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(com.metallic.chiaki.trophy.TrophyMatcher.displayTitle(g.gameName), fontSize = 19.sp, color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    PlatformTag(g.platform)
                }
                CompareSide("You", g.myProgressPercent, g.myEarned, ahead = g.myProgressPercent > g.theirProgressPercent)
                Spacer(Modifier.width(28.dp))
                CompareSide(friendName, g.theirProgressPercent, g.theirEarned, ahead = g.theirProgressPercent > g.myProgressPercent)
            }
        }
        PsFocusRing(focused, 18.dp, inset = 4.dp)
    }
}

/** One player's side of a game row: name, percent, a white bar, gold / silver / bronze. */
@Composable
private fun CompareSide(name: String, percent: Int, earned: com.metallic.chiaki.trophy.model.TrophyCounts, ahead: Boolean, modifier: Modifier = Modifier.width(200.dp)) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            // no "Ahead" tag (removed on request): the percentages side by side already say who leads
            Text(name, fontSize = 13.sp, color = Palette.Text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = byPhone(150.dp, 84.dp)))
            Spacer(Modifier.weight(1f))
            Text("$percent%", fontSize = byPhone(22.sp, 16.sp), color = Palette.Text)
        }
        Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
            Box(Modifier.fillMaxWidth((percent / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(Palette.Text))
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            listOf(TrophyType.GOLD, TrophyType.SILVER, TrophyType.BRONZE).forEach { type ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TierCup(type, 18.dp)
                    Spacer(Modifier.width(4.dp))
                    Text("${earned.of(type)}", fontSize = 14.sp, color = Palette.Text)
                }
            }
        }
    }
}
