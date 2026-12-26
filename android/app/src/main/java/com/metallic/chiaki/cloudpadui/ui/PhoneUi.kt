package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metallic.chiaki.cloudpadui.data.DebugFlags
import com.metallic.chiaki.cloudpadui.data.Device
import com.metallic.chiaki.cloudpadui.ui.theme.Palette

/** A window in the phone layout: its size on the phone canvas (the short side is 390 dp) and which way it's held. */
internal data class PhoneSize(val w: Dp, val h: Dp,
                              /** what the status bar, the navigation bar and the camera take of each side */
                              val top: Dp = 0.dp, val bottom: Dp = 0.dp, val left: Dp = 0.dp, val right: Dp = 0.dp,
                              /** turned clockwise: the phone's own bottom end, and so the bar, is at the left */
                              val barLeft: Boolean = false) {
    /** where a page's first line starts: clear of the status bar */
    val pageTop: Dp get() = if (wide) maxOf(27.dp, top + 6.dp) else maxOf(46.dp, top + 18.dp)
    /** how far the floating bar sits from the bottom edge, and how much that is over its usual 20 */
    val barUp: Dp get() = maxOf(20.dp, bottom + 6.dp)
    val moreUp: Dp get() = barUp - 20.dp
    /** sideways: the last row's distance from the bottom edge */
    val rowUp: Dp get() = maxOf(13.dp, bottom + 3.dp)
    /** sideways: what a camera or navigation buttons on that side add to the usual margins */
    val moreStart: Dp get() = maxOf(0.dp, left - 44.dp)
    /** sideways: the bar's distance from its side, and a page's margins (the bar is on one side, the camera on the other) */
    val barSide: Dp get() = 20.dp + maxOf(0.dp, (if (barLeft) left else right) - 12.dp)
    val pageStart: Dp get() = if (barLeft) barSide + PhoneBarThick + 8.dp else 34.dp + moreStart
    val pageEnd: Dp get() = if (barLeft) 34.dp + maxOf(0.dp, right - 44.dp) else barSide + PhoneBarThick + 8.dp
    /** held sideways */
    val wide: Boolean get() = w > h
}

/** The phone canvas of the window around this, set by [DesignScale]; null on a TV and a tablet (their layout is unchanged). */
internal val LocalPhone = staticCompositionLocalOf<PhoneSize?> { null }

/** The phone layout: phones only (the system's own short side under 600 dp), or Debug "Phone layout" on a tablet. */
object PhoneUi {
    /** The short side of a phone, in the design's dp (the preview's 390 px) */
    const val SHORT_DP = 390f
    /** A squarer screen (a tablet trying the layout) is scaled by its long side instead, so it isn't giant */
    private const val LONG_DP = 900f

    fun on(ctx: Context): Boolean = !Device.isTv(ctx) &&
        (DebugFlags.phoneLayout || Resources.getSystem().configuration.smallestScreenWidthDp < 600)

    /** px per design dp for a window this big */
    fun density(wPx: Float, hPx: Float): Float = maxOf(minOf(wPx, hPx) / SHORT_DP, maxOf(wPx, hPx) / LONG_DP)

    /** The last thing used was a finger (not a controller): no selector on screen, and nothing drawn as selected. */
    var touching by mutableStateOf(true)
        internal set
    /** whether this process shows the phone layout (set by the activities) */
    var active by mutableStateOf(false)
        internal set
    val quiet: Boolean get() = active && touching
    /** Home and its pop-ups are in front (not a stream): a phone keeps its status and navigation bars there */
    @Volatile var homeFront = true
        internal set

    /** Every window of Home's: on a phone held upright the phone's own bars stay, see-through over the page; hidden sideways
     *  and elsewhere as before. Follows the phone as it's turned. */
    fun bars(window: android.view.Window) {
        applyBars(window)
        val decor = window.decorView
        if (!active || decor.getTag(com.pylux.stream.R.id.mainStreamLayout) != null) return
        decor.setTag(com.pylux.stream.R.id.mainStreamLayout, true)
        decor.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if ((r - l > b - t) != (or - ol > ob - ot)) v.post { applyBars(window) }
        }
    }

    private fun applyBars(window: android.view.Window) {
        val c = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
        val all = androidx.core.view.WindowInsetsCompat.Type.systemBars()
        val sideways = window.context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (!active || !homeFront || sideways) { c.hide(all); return }
        if (android.os.Build.VERSION.SDK_INT >= 30) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION") run {
            window.statusBarColor = android.graphics.Color.TRANSPARENT; window.navigationBarColor = android.graphics.Color.TRANSPARENT }
        if (android.os.Build.VERSION.SDK_INT >= 29) { window.isNavigationBarContrastEnforced = false; window.isStatusBarContrastEnforced = false }
        c.isAppearanceLightStatusBars = false; c.isAppearanceLightNavigationBars = false
        c.show(all)
    }

    fun usedController() { if (touching) touching = false }

    /** Android's own touch mode ends with a controller's press. The app makes its D-pad presses itself (PadNavigator) and
     *  hands them straight to the window, so Android never saw one: it stayed in touch mode, where a phone's buttons and
     *  tiles can't take the selector at all. */
    fun leaveTouchMode(window: android.view.Window?, event: android.view.KeyEvent) {
        if (!active || touching || event.action != android.view.KeyEvent.ACTION_DOWN) return
        val decor = window?.decorView ?: return
        if (!decor.isInTouchMode) return
        val v = window.currentFocus ?: decor.findViewById<android.view.ViewGroup>(android.R.id.content)?.getChildAt(0) ?: return
        v.requestFocusFromTouch()
        android.util.Log.i("PhoneSelector", "controller used: touch mode ${if (decor.isInTouchMode) "still on" else "off"}")
    }

    fun init(ctx: Context) { active = on(ctx) }

    fun upright(ctx: Context): Boolean =
        active && ctx.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    /** Home turns with the phone; a TV and a tablet stay sideways. */
    fun orient(activity: Activity) {
        activity.requestedOrientation =
            if (active) ActivityInfo.SCREEN_ORIENTATION_FULL_USER else ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
    }

    /** A screen made for a controller (the tips, the button test) is shown sideways, then the phone turns freely again. */
    fun holdSideways(activity: Activity, hold: Boolean) {
        if (!active || activity !is com.metallic.chiaki.cloudpadui.CloudPadHomeActivity) return
        if (hold) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE else orient(activity)
    }
}

/** The wave and the close animation on a phone held sideways: at the size they have on a TV, against the screen (the phone's
 *  own bigger scale made their strands thick and the picture's particles few). */
@Composable
internal fun PhoneWaveScale(content: @Composable () -> Unit) {
    val p = LocalPhone.current
    val d = androidx.compose.ui.platform.LocalDensity.current
    if (p == null || !p.wide) content()
    else androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
        androidx.compose.ui.unit.Density(p.w.value * d.density / 1280f, d.fontScale)) { content() }
}

/** Sees every finger that goes down in this window, before anything takes it (nothing is consumed). */
internal fun Modifier.watchTouch(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        PhoneUi.touching = true
    }
}

/** A whole pop-up card: on a TV as wide as [tv] on the pop-ups' grey with its own padding, as before; on a phone the rounded
 *  card, which scrolls when the screen is lower than it (held sideways over a stream). */
@Composable
internal fun Modifier.popupCard(tv: Dp, h: Dp = 40.dp, v: Dp = 36.dp, phoneMax: Dp = 430.dp,
                                /** false: the card scrolls its own middle, its buttons staying in view */ scroll: Boolean = true): Modifier {
    LocalPhone.current ?: return width(tv).background(Palette.Bg).padding(horizontal = h, vertical = v)
    val p = LocalPhone.current!!
    return imePadding().padding(start = maxOf(20.dp, p.left + 8.dp), end = maxOf(20.dp, p.right + 8.dp), top = maxOf(14.dp, p.top + 6.dp), bottom = maxOf(14.dp, p.bottom + 6.dp)).widthIn(max = phoneMax).fillMaxWidth()
        .phoneLift(22.dp, 24.dp).clip(RoundedCornerShape(22.dp)).background(popupColour()).phoneEdge(22.dp, 1.2f)
        .then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(20.dp)
}

/** The card's own colour: the pop-ups' grey, a touch darker on a phone (as in the preview). */
@Composable
internal fun popupColour() = if (LocalPhone.current != null) androidx.compose.ui.graphics.Color(0xFF15161A) else Palette.Bg

/** [tv] on a TV / tablet, [phone] on a phone. */
@Composable
internal fun <T> byPhone(tv: T, phone: T): T = if (LocalPhone.current != null) phone else tv

