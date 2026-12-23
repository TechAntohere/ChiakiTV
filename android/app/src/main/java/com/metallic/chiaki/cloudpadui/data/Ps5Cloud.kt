package com.metallic.chiaki.cloudpadui.data

/**
 * Whether PS5 cloud streaming works at the moment. The one switch for everything that depends on it; back to true once it
 * works again. While false:
 *  - a PS5 game's launch asks no server for anything: its waiting screen plays with the game's art, then a popup says it's
 *    unavailable (StreamViewModel.allocatePendingCloud)
 *  - the Cloud tab lists what can be streamed first (PS4, and games on both), PS5-only games after them
 *  - a game on both offers its PS4 version first
 */
object Ps5Cloud {
    const val AVAILABLE = false

    /** How long the waiting screen plays before the popup */
    const val UNAVAILABLE_AFTER_MS = 7_000L

    fun canStream(platform: String): Boolean = AVAILABLE || !platform.equals("ps5", ignoreCase = true)
}
