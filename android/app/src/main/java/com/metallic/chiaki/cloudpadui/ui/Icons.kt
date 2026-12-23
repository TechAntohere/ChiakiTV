package com.metallic.chiaki.cloudpadui.ui

import androidx.annotation.DrawableRes
import com.pylux.stream.R

/** maps data keys to the bundled PlayStation vector drawables */
object Ic {
    @DrawableRes
    fun console(kind: String): Int = when (kind) {
        "ps4" -> R.drawable.ic_console_ps4
        "ps3" -> R.drawable.ic_console_ps3
        else -> R.drawable.cp_ic_console_ps5
    }

    @DrawableRes
    fun platform(plat: String): Int = when (plat) {
        "PS4" -> R.drawable.ic_console_ps4
        "PS3" -> R.drawable.ic_console_ps3
        else -> R.drawable.cp_ic_console_ps5
    }

    @DrawableRes
    fun genre(g: String): Int = when (g) {
        "action" -> R.drawable.ic_genre_action
        "shooter" -> R.drawable.ic_genre_shooter
        "rpg" -> R.drawable.ic_genre_rpg
        "racing" -> R.drawable.ic_genre_racing
        "sports" -> R.drawable.ic_genre_sports
        "fighting" -> R.drawable.ic_genre_fighting
        "strategy" -> R.drawable.ic_genre_strategy
        "platformer" -> R.drawable.ic_genre_platformer
        "adventure" -> R.drawable.ic_genre_adventure
        "arcade" -> R.drawable.ic_genre_arcade
        "casual" -> R.drawable.ic_genre_casual
        "family" -> R.drawable.ic_genre_family
        "horror" -> R.drawable.ic_genre_horror
        "music" -> R.drawable.ic_genre_music
        "party" -> R.drawable.ic_genre_party
        "puzzle" -> R.drawable.ic_genre_puzzle
        "simulation" -> R.drawable.ic_genre_simulation
        "unique" -> R.drawable.ic_genre_unique
        "brain_training", "educational", "quiz" -> R.drawable.ic_genre_brain
        "fitness" -> R.drawable.ic_genre_fitness
        else -> R.drawable.ic_genre_misc
    }

    @DrawableRes
    fun setIcon(ic: String): Int = when (ic) {
        "rp" -> R.drawable.ic_remote_play
        "pic" -> R.drawable.ic_set_pic
        "cloud" -> R.drawable.ic_set_cloud
        "grid" -> R.drawable.ic_set_grid
        "globe" -> R.drawable.ic_set_globe
        "touch" -> R.drawable.ic_set_touch
        "pad" -> R.drawable.ic_dualsense
        "aud" -> R.drawable.ic_set_aud
        "ovl" -> R.drawable.ic_set_ovl
        "acc" -> R.drawable.ic_set_acc
        "a11y" -> R.drawable.ic_set_a11y
        "app" -> R.drawable.ic_set_app
        "bak" -> R.drawable.ic_set_bak
        "dbg" -> R.drawable.ic_set_dbg
        "home" -> R.drawable.cp_ic_home
        else -> R.drawable.ic_set_abt
    }

    val remotePlay = R.drawable.ic_remote_play
    val cloud = R.drawable.ic_set_cloud
    val search = R.drawable.cp_ic_search
    val home = R.drawable.cp_ic_home
    val friends = R.drawable.cp_ic_friends
    val trophy = R.drawable.cp_ic_trophy
    val gamepad = R.drawable.cp_ic_gamepad
    val clock = R.drawable.cp_ic_clock
    /** a cloud with a lock: cloud streaming needs PS Plus Premium */
    val cloudLock = R.drawable.cp_ic_cloud_lock
    val heart = R.drawable.cp_ic_heart
    /** checked / earned: solid circle, checkmark cut out */
    val checkCircle = R.drawable.cp_ic_check_circle
    val plus = R.drawable.ic_ps_plus
    val dualsense = R.drawable.ic_dualsense
    val dualsenseEdge = R.drawable.ic_dualsense_edge
    // PlayStation face-button prompts
    val psCross = R.drawable.ic_ps_cross
    val psCircle = R.drawable.ic_ps_circle
    val psSquare = R.drawable.ic_ps_square
    val psTriangle = R.drawable.ic_ps_triangle
    val chevronRight = R.drawable.ic_chevron_right
    // controller card rows (line style, own drawings)
    val ctlVibration = R.drawable.ic_ctl_vibration
    val ctlTrigger = R.drawable.ic_ctl_trigger
    val ctlLightbar = R.drawable.ic_ctl_lightbar
    val ctlBrightness = R.drawable.ic_ctl_brightness
    val ctlSpeaker = R.drawable.ic_ctl_speaker
    val ctlHeadphones = R.drawable.ic_ctl_headphones
    val ctlRemap = R.drawable.ic_ctl_remap
    val chevronLeft = R.drawable.ic_chevron_left
    val chevronDown = R.drawable.ic_chevron_down
    val filter = R.drawable.cp_ic_filter
    val circle = R.drawable.cp_ic_circle
}
