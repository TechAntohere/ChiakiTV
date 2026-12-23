package com.metallic.chiaki.cloudpadui.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metallic.chiaki.common.Preferences

/**
 * The Home tab's look, shared by Settings > Home and the tab itself, so a change on either side shows on the other at
 * once: the background and the widgets' order (null = the automatic order).
 */
object HomeLayout {
    /** Widget ids in the default order (the Home tab's HomeWidget ids). */
    val ids = listOf("consoles", "friends", "trophies", "recent", "controllers", "wishlist")
    val names = listOf("Consoles", "Online Friends", "Trophies", "Recently Played", "Controllers", "Wishlist")

    /** 0 New Gen Wave (strands), 1 Classic Wave (the soft ribbon), 2 PS5 Light. */
    val backgrounds = listOf("New Gen Wave", "Classic Wave", "PS5 Light")

    var order by mutableStateOf<String?>(null)
        private set
    var background by mutableIntStateOf(0)
        private set
    /** The tab the app opens on: 0 Home, 1 Remote Play, 2 Cloud. */
    var startTab by mutableIntStateOf(0)
        private set
    val startTabs = listOf("Home", "Remote Play", "Cloud")

    /** Settings > Home toggles, live: the New Gen Wave's floating particles and strand glitter, the top-bar clock */
    var particles by mutableStateOf(true)
        private set
    var glitter by mutableStateOf(false)
        private set
    var clock by mutableStateOf(true)
        private set
    /** Settings > Home: the focused Recently played game's art behind the wave, the wave tinted by its colours, and how
     *  strong the art shows (percent) */
    var gameArt by mutableStateOf(true)
        private set
    var waveTint by mutableStateOf(true)
        private set
    var artStrength by mutableIntStateOf(40)
        private set
    /** the widgets' opacity (%) while a recently played game's art is behind Home */
    var widgetOpacity by mutableIntStateOf(30)
        private set
    /** Settings > Home: the wave fades back while a game's art shows, so the art reads */
    var waveFade by mutableStateOf(false)
        private set

    fun setParticles(p: Preferences, on: Boolean) { p.homeParticles = on; particles = on }
    fun setGlitter(p: Preferences, on: Boolean) { p.homeGlitter = on; glitter = on }
    fun setClock(p: Preferences, on: Boolean) { p.topBarClock = on; clock = on }

    /** Settings > Home: 24-hour time, and AM / PM after the 12-hour time */
    var clock24h by mutableStateOf(false)
        private set
    var clockAmPm by mutableStateOf(false)
        private set
    fun setClock24h(p: Preferences, on: Boolean) { p.clock24h = on; clock24h = on }
    fun setClockAmPm(p: Preferences, on: Boolean) { p.clockAmPm = on; clockAmPm = on }

    /** Settings > Home: a game's menu music while its tile is selected (MenuMusic) */
    fun setMenuMusic(p: Preferences, on: Boolean) {
        p.homeMenuMusic = on
        MenuMusic.enabled = on
        if (!on) MenuMusic.stop()
    }
    /** Settings > Home: the menu music's volume (%) */
    var musicVolume by mutableIntStateOf(70)
        private set
    fun setMusicVolume(p: Preferences, pct: Int) {
        val v = pct.coerceIn(0, 100); p.homeMenuMusicVolume = v; musicVolume = v; MenuMusic.setVolume(v / 100f)
    }

    /** The time as the top bar and the side menu show it, in the format picked in Settings > Home. */
    fun clockText(ms: Long): String {
        val pattern = when { clock24h -> "HH:mm"; clockAmPm -> "h:mm a"; else -> "h:mm" }
        return java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(ms))
    }
    fun setGameArt(p: Preferences, on: Boolean) { p.homeGameArt = on; gameArt = on }
    fun setWaveTint(p: Preferences, on: Boolean) { p.homeWaveTint = on; waveTint = on }
    fun setWaveFade(p: Preferences, on: Boolean) { p.homeWaveFade = on; waveFade = on }
    fun setArtStrength(p: Preferences, pct: Int) { val v = pct.coerceIn(4, 60); p.homeArtStrength = v; artStrength = v }
    fun setWidgetOpacity(p: Preferences, pct: Int) { val v = pct.coerceIn(30, 100); p.homeWidgetOpacity = v; widgetOpacity = v }

    fun setStartTab(p: Preferences, index: Int) {
        p.homeStartTab = index
        startTab = index
    }

    /** Settings > Home refreshes its position rows through this when the order changes on the Home tab. */
    var onOrderChanged: (() -> Unit)? = null

    fun load(p: Preferences) {
        order = p.homeWidgetOrder
        background = p.homeBackground.coerceIn(0, backgrounds.size - 1)
        startTab = p.homeStartTab.coerceIn(0, startTabs.size - 1)
        particles = p.homeParticles
        glitter = p.homeGlitter
        clock = p.topBarClock
        clock24h = p.clock24h
        clockAmPm = p.clockAmPm
        gameArt = p.homeGameArt
        waveTint = p.homeWaveTint
        artStrength = p.homeArtStrength.coerceIn(4, 60)
        widgetOpacity = p.homeWidgetOpacity.coerceIn(30, 100)
        waveFade = p.homeWaveFade
        MenuMusic.enabled = p.homeMenuMusic
        musicVolume = p.homeMenuMusicVolume.coerceIn(0, 100)
        MenuMusic.setVolume(musicVolume / 100f)
    }

    fun setOrder(p: Preferences, ids: List<String>?) {
        val value = ids?.joinToString(",")
        p.homeWidgetOrder = value
        order = value
        onOrderChanged?.invoke()
    }

    fun setBackground(p: Preferences, index: Int) {
        p.homeBackground = index
        background = index
    }

    /** The order as ids: the saved one (ids it doesn't know yet go last), else the default. */
    fun currentIds(): List<String> {
        val parsed = order?.split(',')?.filter { it in ids }?.distinct().orEmpty()
        return if (parsed.isEmpty()) ids else parsed + ids.filter { it !in parsed }
    }
}
