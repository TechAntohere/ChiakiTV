package com.metallic.chiaki.cloudpadui.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.showPsnLogoutConfirmation

/** One settings row. kind: tg | choice | range | info | go | keys */
class SItem(
    val title: String,
    val kind: String,
    options: List<String> = emptyList(),
    val min: Int = 0,
    max: Int = 100,
    val unit: String = "",
    sub: String? = null,
    val tag: String? = null,       // "quick menu" | "no ui yet" | "main screen" | "planned"
    value: String = "",            // info/go right-hand text
    val glyph: String? = null,     // keys prompt: cross/circle/square/triangle/options/create
    initial: Int = 0,
    /** range: how far one press moves it (0 = a twentieth of the range) */
    val step: Int = 0,
    /** range: what the lowest value reads as ("Auto"), instead of the number */
    val minText: String? = null
) {
    var v by mutableIntStateOf(initial)
    var max by mutableIntStateOf(max)               // mutable: the Remote Play bitrate goes higher on a phone or tablet
    var value by mutableStateOf(value)
    var options by mutableStateOf(options)
    var sub by mutableStateOf(sub)                  // mutable: debug tests write their results here          // mutable: datacenters come from the last ping scan
    var action: (() -> Unit)? = null                // "go" rows: what tapping does
    @androidx.annotation.DrawableRes
    var icon: Int? = null                           // stream-menu action cards: the icon in their ring
    var onChanged: ((Int) -> Unit)? = null
    /** Set while another setting decides this one: the value it uses, shown greyed out and not changeable */
    var locked by mutableStateOf<String?>(null)

    val valueText: String
        get() = locked ?: when (kind) {
            "choice" -> options.getOrElse(v) { "" }
            "range" -> if (v == min && minText != null) minText else "$v$unit"
            else -> value
        }

    /** range: the value nearest to [to] that a press could land on (a finger on the slider) */
    fun snapped(to: Float): Int {
        val by = if (step > 0) step else 1
        return if (to >= max) max else (min + Math.round((to - min) / by) * by).coerceIn(min, max)
    }

    /** choice: this option, straight away (a phone's list) */
    fun pick(i: Int) {
        if (locked != null || i !in options.indices || i == v) return
        v = i
        onChanged?.invoke(v)
    }

    fun cycle(d: Int) {
        if (locked != null) return
        when (kind) {
            "choice" -> if (options.isNotEmpty()) v = ((v + d) % options.size + options.size) % options.size
            "range" -> {
                val by = if (step > 0) step else maxOf(1, Math.round((max - min) / 20f))
                // a set step: each press lands on its grid (a value saved off it moves onto it, not along beside it)
                v = if (step > 0) (min + (if (d > 0) (v - min) / by + d else (v - min + by - 1) / by + d) * by).coerceIn(min, max)
                    else (v + d * by).coerceIn(min, max)
            }
            "tg" -> v = if (v == 0) 1 else 0
        }
        onChanged?.invoke(v)
    }
}

class SCat(
    val id: String,
    val title: String,
    val icon: String,
    val note: String? = null,
    val sumIdx: List<Int> = emptyList(),
    sub: String? = null,
    /** console tags shown before the summary in the side menu (PS5 cloud streaming vs the older PS4 / PS3 catalog) */
    val tags: List<String> = emptyList(),
    val items: List<SItem>
) {
    var sub by mutableStateOf(sub)
    fun summary(): String =
        if (sumIdx.isNotEmpty()) sumIdx.joinToString(" · ") { items[it].valueText } else (sub ?: "")
}

object Settings {
    private const val MIC_TEST = "Controller mic: hear yourself"
    private const val MIC_TEST_SUB = "Plays the microphone of a DualSense on USB live, on this device or in headphones plugged into the controller. " +
        "Without headphones, hold the controller away from this device's speakers or it squeals"
    private const val FRAME_GEN_SUB = "Adds a Frame generation switch to the stream menu, under Picture quality. The graphics chip predicts " +
        "frames between the game's, so 60 fps shows as 120. Needs a 120 Hz screen, not with HDR. Next stream"

    private val DCS = listOf("Auto (best ping)")   // replaced in bind() with the last ping scan

    val cats: List<SCat> = listOf(
        SCat("rp", "Remote Play", "rp", sumIdx = listOf(0, 1, 3),
            note = "Changes apply the next time a stream starts. 3D Audio also switches live in the stream menu.",
            items = listOf(
                SItem("Resolution", "choice", options = listOf("360p", "540p", "720p", "1080p", "1440p", "4K"), initial = 2),
                SItem("Frame rate", "choice", options = listOf("30 fps", "60 fps"), initial = 1),
                // a slider like the cloud ones: Auto at the far left, then 5 Mbps up in 5s (Preferences.bitrateMaxKbps sets the end)
                SItem("Bitrate", "range", min = 0, max = 50, step = 5, unit = " Mbps", minText = "Auto", initial = 0, sub = "Auto follows the resolution"),
                SItem("Codec", "choice", options = listOf("H.264", "H.265"), initial = 1, sub = "H.265 needs a PS5"),
                SItem("HDR", "tg", initial = 1, sub = "Needs H.265 and an HDR screen"),
                // a toggle on the same stored value: 0 = stereo, 1 = 3D (Preferences.STREAM_AUDIO_*)
                SItem("3D Audio", "tg", initial = 0, sub = "PS5 only"),
                // shown first on the page and in the stream menu. Low latency locks the five picture rows (lockRemotePlay)
                SItem("Mode", "choice", options = listOf("Standard", "Low latency"), initial = 0,
                    sub = "Low latency picks the picture settings for the least delay. The picture is softer")
            )),
        SCat("pic", "Picture", "pic", sumIdx = listOf(0),
            // CAS sharpening removed (2026-10-15). FSR is back for phones and tablets; the TV's direct video path can't apply it
            items = listOf(
                SItem("Adaptive frame pacing", "tg", initial = 0, sub = "Smoother on unstable networks, adds a little latency"),
                SItem("Upscaling (FSR)", "tg", initial = 0,
                    sub = "Phones and tablets, 1080p and lower. Next stream"),
                SItem("Reset picture settings", "go")
            )),
        SCat("lib", "Cloud · Game Library", "cloud", sumIdx = listOf(0, 1), tags = listOf("PS5"),
            note = "Games you own, and PS Plus games in your library.",
            items = listOf(
                SItem("Resolution", "choice", options = listOf("720p", "1080p", "1440p", "4K"), initial = 0),
                SItem("Datacenter", "choice", options = DCS, initial = 0, sub = "Measured when you start a cloud stream"),
                SItem("Bitrate", "range", min = 2, max = 200, initial = 20, unit = " Mbps"),
                SItem("Prefer HEVC", "tg", initial = 0),
                SItem("HDR", "tg", initial = 0),
                SItem("3D Audio", "tg", initial = 0, sub = "Also switches live in the stream menu")
            )),
        SCat("cat", "Cloud · Game Catalog", "grid", sumIdx = listOf(0, 1), tags = listOf("PS4", "PS3"),
            note = "PS Plus Premium catalog and classics.",
            items = listOf(
                SItem("Resolution", "choice", options = listOf("720p", "1080p"), initial = 0),
                SItem("Datacenter", "choice", options = DCS, initial = 0, sub = "Measured when you start a cloud stream"),
                SItem("Bitrate", "range", min = 2, max = 200, initial = 20, unit = " Mbps")
            )),
        // the Home tab, after the streaming pages
        SCat("home", "Home", "home", sub = "Background options and widget order",
            note = "To move a widget on Home: hold OK on it, move it, then press OK.",
            items = listOf(
                SItem("Background", "choice", options = HomeLayout.backgrounds, initial = 0),
            ) + HomeLayout.names.map { name ->
                SItem(name, "choice", options = listOf("1st", "2nd", "3rd", "4th", "5th", "6th").take(HomeLayout.ids.size),
                    sub = "Position on Home")
            } + listOf(
                SItem("Reset widget order", "go", sub = "Back to the automatic order"),
                // last, so the widget rows above keep their indexes
                SItem("Open on", "choice", options = HomeLayout.startTabs, initial = 0, sub = "Next time the app opens"),
                // after "Open on", so every row above keeps its index
                SItem("Floating particles", "tg", initial = 1, sub = "Behind the wave"),
                SItem("Strand glitter", "tg", initial = 0, sub = "Sparkles on the wave"),
                SItem("Clock", "tg", initial = 1),
                // after Clock, so every row above keeps its index
                SItem("Game art behind the wave", "tg", initial = 1,
                    sub = "The selected game's art"),
                SItem("Wave tinted by game art", "tg", initial = 1,
                    sub = "Takes the selected game's colours"),
                SItem("Game art strength", "range", min = 4, max = 60, step = 2, unit = "%", initial = 40),
                SItem("Fade the wave over game art", "tg", initial = 0,
                    sub = "Only the art shows on a selected game"),
                // last, so every row above keeps its index
                SItem("Clock format", "choice", options = listOf("12-hour", "24-hour"), initial = 1),
                SItem("Show AM / PM", "tg", initial = 0, sub = "With the 12-hour format"),
                // last, so every row above keeps its index
                SItem("Game music", "tg", initial = 1, sub = "A game's menu theme while it's selected"),
                // last, so every row above keeps its index
                SItem("Widgets over game art", "range", min = 30, max = 100, step = 5, unit = "%", initial = 30,
                    sub = "How solid the widgets are while a game's art is behind them"),
                // last, so every row above keeps its index
                SItem("Game music volume", "range", min = 0, max = 100, step = 5, unit = "%", initial = 70,
                    sub = "How loud a game's menu theme plays")
            )),
        SCat("reg", "Region and language", "globe", sumIdx = listOf(0),
            items = listOf(
                SItem("Store locale", "choice", options = listOf("en-US"), initial = 0, sub = "For the cloud catalog"),
                SItem("Cached locale", "info", value = "Not set", sub = "From your PSN account")
            )),
        SCat("a11y", "Accessibility", "a11y", sub = "Screen reader, text size, contrast",
            note = "For PS5 cloud games. Changes apply right away.",
            items = listOf(
                SItem("Screen reader", "tg", initial = 0),
                SItem("Speech speed", "range", min = 0, max = 8, initial = 3),
                SItem("Speech volume", "range", min = 0, max = 24, initial = 12),
                SItem("Text size", "choice", options = listOf("Small", "Standard", "Large", "Very large"), initial = 1),
                SItem("Bold text", "tg", initial = 0),
                SItem("Higher contrast", "tg", initial = 0)
            )),
        SCat("ctl", "Controls", "pad", sub = "Remap buttons",
            items = listOf(
                SItem("Remap buttons", "go"),
                SItem("Swap ✕/○ and □/△", "tg", initial = 0, sub = "For Nintendo-style layouts"),
                SItem("Phone gyro", "tg", initial = 1, sub = "Motion controls while no controller is connected"),
                SItem("On-screen controls", "tg", initial = 0, tag = "quick menu"),
                SItem("Touchpad only", "tg", initial = 0, tag = "quick menu", sub = "The whole screen is the touchpad"),
                SItem("Customise on-screen controls", "info", tag = "quick menu", sub = "From the quick menu while streaming"),
                SItem("Touch haptics", "tg", initial = 1, sub = "Vibrate on on-screen presses"),
                SItem("PS button while streaming", "choice", options = listOf("Opens menu", "Console"), initial = 0,
                    sub = "Console: press for the console, double-press for the menu"),
                SItem("Controls layout", "choice", options = listOf("DualSense", "Sticks first"), initial = 0,
                    sub = "Sticks first: they sit right under your thumbs")
            )),
        SCat("aud", "Controller audio", "aud", sub = "Speaker, headphones, mic",
            items = listOf(
                SItem("Speaker volume", "range", min = 0, max = 100, initial = 55, unit = "%", tag = "quick menu"),
                SItem("Headphone volume", "range", min = 0, max = 100, initial = 70, unit = "%", tag = "quick menu"),
                SItem("Microphone", "tg", initial = 0, sub = "Remote Play only")
            )),
        SCat("ovl", "While streaming", "ovl", sub = "Overlay, picture-in-picture",
            items = listOf(
                // one row: Off / Minimal / Detailed (was an on/off switch plus a separate type row)
                SItem("Performance overlay", "choice", options = listOf("Off", "Minimal", "Detailed"), initial = 0, tag = "quick menu"),
                SItem("Overlay opacity", "range", min = 0, max = 100, initial = 50, unit = "%", tag = "quick menu"),
                SItem("Overlay position", "info", tag = "quick menu", sub = "From the quick menu while streaming"),
                SItem("Picture-in-picture", "tg", initial = 1, sub = "Keep playing in a small window")
            )),
        SCat("acc", "Account and consoles", "acc", sub = "Not signed in",
            items = listOf(
                SItem("PSN account", "go", value = "Not signed in"),
                if (com.metallic.chiaki.cloudpadui.ui.PhoneUi.active) SItem("Sign in with PS App", "go", sub = "On this phone, no password")
                else SItem("Sign in with a QR code", "go", sub = "Scan with your phone"),
                SItem("Registered consoles", "go", value = "0"),
                SItem("Find consoles on this network", "tg", initial = 1, tag = "main screen")
            )),
        SCat("bak", "Backup", "bak", sub = "Import and export",
            items = listOf(
                SItem("Export settings", "go", sub = "The file contains your Remote Play keys. Keep it private."),
                SItem("Import settings", "go", sub = "From a JSON file")
            )),
        // (the "Diagnostics" category is gone: its Verbose logging was About > Detailed logging again, and its Session
        // logs opened the old settings UI - About > Report a problem carries those logs now)
        SCat("dbx", "Debug (temporary)", "dbg", sub = "Tests, previews and tuning",
            note = "Things still being tested or tuned. Rows marked stream apply to the next stream unless they say otherwise.",
            // rows are found by title, so they can move freely
            items = listOf(
                // ---- video ----
                SItem("Frame generation", "tg", initial = 0, tag = "stream", sub = FRAME_GEN_SUB),
                SItem("Video: lowest latency", "tg", initial = 0, tag = "stream",
                    sub = "Show each frame as soon as it's decoded (1 frame queued instead of 2-3): ~16-33 ms less delay, may judder on Wi-Fi"),
                SItem("Video: HEVC low-latency mode", "tg", initial = 0, tag = "stream",
                    sub = "1440p / 4K test: low-latency decoding for HEVC too (off: black screen on the Mi TV; on: may turn into a slideshow)"),
                SItem("Video: HEVC without max-size keys", "tg", initial = 0, tag = "stream",
                    sub = "1440p / 4K test: don't send max-width / max-height to the HEVC decoder (changes its buffer count)"),
                // ---- haptics and controller audio ----
                SItem("Haptics: strength", "choice", options = listOf("100%", "75%", "50%"), initial = 0, tag = "stream",
                    sub = "How strong the controller plays the haptics, on top of the console's own setting. Applies at once"),
                SItem("Haptics: reserve", "choice", options = listOf("50 ms (default)", "60 ms", "70 ms", "80 ms", "90 ms", "110 ms"), initial = 0, tag = "stream",
                    sub = "How long haptics wait so a short Wi-Fi stall isn't felt. More = steadier rhythm on weak Wi-Fi, but every effect comes that much later"),
                SItem("Haptics: controller buffer", "choice",
                    options = listOf("0x80 (default)", "0x60", "0x50", "0x40", "0x30", "0x28 (PS5)"), initial = 0,
                    sub = "One controller: how much sound and haptics it holds. Lower = less delay, but too low stutters. Go down one step at a time"),
                SItem("Haptics: fuller right side", "tg", initial = 1, tag = "stream",
                    sub = "On (default): Remote Play effects only the right handle has play at about full strength. Off: as faint ticks, all the PS5 sends of them. Works while streaming"),
                SItem("Phone layout", "tg", initial = 0,
                    sub = "Shows the phone version of the app here (a phone always has it). Try it on a tablet, upright or sideways"),
                SItem("Phone menus: narrower", "tg", initial = 1, tag = "stream",
                    sub = "On (default): the stream menu, and the side menu sideways, a little narrower. Off: as before. Phones only"),
                SItem("Phone Remote Play: particles", "tg", tag = "stream",
                    sub = "The cloud library's particles over the Remote Play tab's background, on a phone"),
                SItem("Stream menu: game colour", "tg", initial = 0, tag = "stream",
                    sub = "On: the stream menu takes a little of the game's colour. Phones only"),
                SItem("Stream menu: game colour on cards", "tg", initial = 0, tag = "stream",
                    sub = "On: its cards and buttons take a little of it too. Phones only"),
                SItem("Controller: mute button", "tg", initial = 1, tag = "stream",
                    sub = "On (default), over Bluetooth, in Remote Play: the DualSense's mute button mutes your microphone and turns it back on, its orange light stays on while muted, and a notice says which. Works while streaming"),
                SItem(MIC_TEST, "tg", initial = 0, sub = MIC_TEST_SUB),
                SItem("Haptics: record 20 s", "go", tag = "stream",
                    sub = "Saves the next 20 s of the console's haptics and the bytes sent to the controller, to " +
                        "Android/data/<app>/files/haptics. Press while streaming, then play"),
                SItem("Speaker: multiplayer controller buffer", "choice",
                    options = listOf("~110 ms (0x80)", "~145 ms (0xA0)", "~180 ms (0xC0)", "~200 ms (0xE0)", "~230 ms (0xFF)"), initial = 3, tag = "stream",
                    sub = "2+ pads: how much audio each controller holds. More = later, but rides out Bluetooth gaps. One pad: ~110 ms"),
                SItem("Audio test: speaker layout sent at start", "choice",
                    options = listOf("7.1 (as the PS5 app)", "Stereo only", "Not sent"), initial = 0, tag = "stream",
                    sub = "The speaker set the console is told about (AUDIOSTATE FULL), to test a game playing the pad's " +
                        "sounds on the TV too. Not sent: some games then play nothing on the pad speaker. Next stream"),
                // ---- looks ----
                SItem("Preview: see-through blur", "choice", options = listOf("Off (clear)", "Light", "Medium", "Strong"), initial = 0,
                    sub = "The see-through menus over a blurred picture instead of a clear one: live over a stream, a still of Home on Home. Applies at once"),
                SItem("Preview: live blur (system)", "tg", initial = 0,
                    sub = "Android's own window blur: full quality and live, over the game too, at the strength above (Medium when Off). Where the device has none (some TVs), the CPU blur is used"),
                SItem("Preview: see-through, wave only", "tg", initial = 0,
                    sub = "Trophies, the Cloud library and the side menu over Home's live background with its buttons and rows hidden, cards see-through. Applies at once"),
                SItem("Preview: launch ripple via OpenGL", "tg", initial = 0,
                    sub = "The game launch transition drawn with OpenGL, as Android 11 and 12 can show it (they get a plain fade otherwise). On a newer device it replaces the usual one, to check it looks the same. Next launch"),
                SItem("Preview: extra PS4 console", "tg", initial = 0,
                    sub = "A PS4 in rest mode after your consoles on the Remote Play tab, to see how one looks. Its menu's Wake from rest mode plays the waking steps. Applies at once"),
                SItem("Screenshots: consoles show online", "tg", initial = 0,
                    sub = "Every console shows as Ready on Home and Remote Play, for screenshots. Nothing is woken or connected. Applies at once"),
                SItem("Release end card", "tg", initial = 0,
                    sub = "After a cloud stream closes, the wave sinks and turns green to blue and the logo with ChiakiTV Release shows instead of Home. Any button brings Home back"),
                SItem("Remote Play card: game art", "range", min = 0, max = 100, step = 5, unit = "%", minText = "Off", initial = 20,
                    sub = "The game you're in, faint behind the console icon on the stream menu's Close stream card. Applies at once"),
                *listOf("Recently Played", "Trophies", "Wishlist", "Online Friends", "Controllers").map { w ->
                    SItem("Widget text: $w", "choice", options = listOf("Bold", "Semibold", "Medium (default)", "Regular"), initial = 2,
                        sub = "How heavy the widget's title and values are. Applies at once")
                }.toTypedArray(),
                // ---- screens and animations, played without a stream ----
                SItem("Play: cloud queue screen", "go",
                    sub = "The cloud waiting scene with a pretend queue: 8 ahead, people going in, you're next, then connecting"),
                SItem("Play: Remote Play connect (PS5)", "go",
                    sub = "The console connect screen: the light bars built from symbols, then the reveal (a still stands in for the stream)"),
                SItem("Play: Remote Play connect (PS4)", "go",
                    sub = "The same for a PS4: the light line"),
                SItem("Play: Remote Play quick launch", "go",
                    sub = "A PS5 quick launch: a game's art dimmed behind the bars, its logo, the console in the line under it"),
                SItem("Play: rest mode wake", "go",
                    sub = "A PS4 in rest mode on the Remote Play tab wakes: the selector on it turns orange, blue, then white"),
                SItem("Play: stream launch animation", "go",
                    sub = "Plays the cloud waiting scene with a cloud game, no PS Plus or stream needed"),
                SItem("Play: cloud close dissolve", "go",
                    sub = "Plays the close transition over Home, using a snapshot of the screen as the stream's last frame"),
                // ---- accounts and servers ----
                SItem("Chiaki TV cloud launch", "info",
                    value = if (com.pylux.stream.BuildConfig.CLOUD_LOCK_URL.isBlank()) "Unconfigured" else "Configured",
                    sub = "The launch server prepares the session. PSN sign-in and streaming run on this device."),
                SItem("PSN: test connection", "go",
                    sub = "Opens the PSN push connection and a session, no console needed: the step \"Failed to create PSN session\" came from"),
                SItem("Party: log current parties", "go",
                    sub = "Writes every party you're in or can see (the PS App's too) to the log, each member's record, no ids"),
                // ---- controller output tests ----
                SItem("Test target", "choice", options = listOf("All controllers"), initial = 0,
                    sub = "All = every DualSense at the same time, each on its own engine")
            ) + com.metallic.chiaki.stream.ControllerTests.Test.values().map { t ->
                SItem("Test: ${t.title}", "go", sub = "Not run yet")
            } + listOf(
                SItem("Stop tests", "go", sub = "Releases the test engines (they also stop 30 s after the last test)")
            )),

        SCat("abt", "About", "abt", sub = "Chiaki TV",
            items = listOf(
                SItem("Version", "info", value = "Chiaki TV"),
                SItem("License agreement", "go"),
                SItem("Tips", "go", sub = "Buttons, the stream menu, controllers and co-op"),
                // the cloud connection test (also the last page of Tips); index 3 - the rows below moved down one
                SItem("Test connection", "go", sub = "Ping the cloud servers near you"),
                // (the old UI's shortcut list - △ refresh, □ playtime / trophies, Options / Create - was removed: the
                // new UI doesn't use them; the shortcuts it has are in Tips. The "Status badges" legend went
                // with the old CloudPad badges.)
                // problem reports (common/DiagnosticsReport): logs + device details in one file to send to the developer
                SItem("Report a problem", "go", sub = "Saves logs and device details to send to the developer"),
                SItem("Detailed logging", "tg", initial = 0, sub = "Records everything until turned off. Turn on, repeat the problem, then report it"),
                SItem("Platform", "info", value = ""),
                SItem("Device type", "choice", options = listOf("Auto", "TV", "Phone or tablet"), initial = 0,
                    sub = "Auto detects it. Sets the video path and effects. Applies the next time the app starts"),
                SItem("Controller button test", "go",
                    sub = "Shows what each button really sends, and can fix a controller whose buttons come through wrong"),
                // last, so the rows found by position above stay where they are
                SItem("Built by", "info", value = "")
            ))
    )

    /** SHA-256 of the certificate Anto's builds are signed with (public: any APK shows it, `apksigner verify --print-certs`) */
    private const val ANTO_CERT = "9fba8d0d00f4bf2f2febc60740d3ac83afbe3d7c49bb2ed4b5a56be39239d22f"

    /** About > Built by: whether this copy is signed with Anto's key. It only says who built it, nothing is locked by it:
     *  the app is open source, and anyone's own build is fine. */
    private fun builtBy(ctx: android.content.Context): String {
        val cert = ByteArray(32) { ANTO_CERT.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val anto = runCatching { ctx.packageManager.hasSigningCertificate(ctx.packageName, cert,
            android.content.pm.PackageManager.CERT_INPUT_SHA256) }.getOrDefault(false)
        return if (anto) "Anto" else "Someone else"
    }

    /** Controller-card toggles (sidebar), global for now — not per physical controller yet. */
    val vibration = SItem("Vibration", "tg", initial = 1)
    val triggerEffects = SItem("Trigger effects", "tg", initial = 1)

    fun item(cat: String, index: Int): SItem = cats.first { it.id == cat }.items[index]

    /** Low latency mode: the rows it decides show what it uses (Preferences.lowLatencyProfile) and can't be changed.
     *  The user's own choices stay saved and come back with Standard. */
    private fun lockRemotePlay(on: Boolean) =
        listOf("720p", "60 fps", "${Preferences.LOW_LATENCY_KBPS / 1000} Mbps", "H.264", "Off")
            .forEachIndexed { i, value -> item("rp", i).locked = value.takeIf { on } }

    /** Datacenter labels/values from the last ping scan JSON (same format the legacy settings read). */
    private fun datacenters(json: String): Pair<List<String>, List<String>> {
        val labels = mutableListOf("Auto (best ping)"); val values = mutableListOf("Auto")
        runCatching {
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val dc = arr.getJSONObject(i)
                val name = dc.optString("dataCenter", ""); val rtt = dc.optInt("rtt", 0)
                if (name.isNotEmpty()) { labels += if (rtt in 1..998) "$name (${rtt} ms)" else name; values += name }
            }
        }
        return labels to values
    }

    /** The rows that open a window of their own, over [activity]: the screen the menu is on. Opened from a stream's menu
     *  over Home (behind the stream), they left the stream black. */
    fun bindPopups(activity: android.app.Activity) {
        // About › Test connection: the test on its own card; the row shows the last result
        val testRow = item("abt", 3)
        testRow.action = { com.metallic.chiaki.cloudpadui.ui.ConnectionTestDialog.show(activity) { ConnectionTest.lastSummary(activity)?.let { testRow.sub = it } } }
        item("abt", 4).action = { com.metallic.chiaki.common.DiagnosticsReport.createAndShow(activity) }
        item("abt", 8).action = { com.metallic.chiaki.cloudpadui.ui.ControllerButtonTest.show(activity) }
        item("abt", 1).action = { com.metallic.chiaki.cloudpadui.ui.showLicenseDialog(activity) }
        item("abt", 2).action = { com.metallic.chiaki.cloudpadui.ui.ControllerTips.show(activity) }
    }

    /** Wires every "go" row to its real screen/action. Needs the activity (launches + export/import). */
    fun bindActions(activity: android.app.Activity, p: Preferences, importSettings: () -> Unit, exportSettings: () -> Unit, onAccountChanged: () -> Unit) {
        item("pic", 2).action = { p.resetImageQuality(); bind(p) }
        // ctl 0 (Remap buttons) and acc 2 (Registered consoles) open sidebar pages: the Sidebar sets those two actions
        item("acc", 0).action = {
            if (p.hasNpssoToken()) com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(activity,
                title = activity.getString(com.pylux.stream.R.string.preferences_psn_logout_title),
                message = activity.getString(com.pylux.stream.R.string.preferences_psn_logout_message),
                primary = com.metallic.chiaki.cloudpadui.ui.DialogAction(activity.getString(com.pylux.stream.R.string.action_cancel)) {},
                secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction(activity.getString(com.pylux.stream.R.string.preferences_psn_logout_confirm)) {
                    p.clearNpssoToken()
                    p.psnAuthToken = ""; p.psnRefreshToken = ""; p.psnAuthTokenExpiry = 0L
                    p.psnAccountId = ""; p.psnAvatarUrl = ""; p.psnOnlineId = ""
                    p.psnTrophyAuthToken = ""; p.psnTrophyRefreshToken = ""; p.psnTrophyAuthTokenExpiry = 0L
                    p.clearAccountLocale(); p.psnLegalCountry = ""   // the next account can be from another country
                    onAccountChanged()
                })
            // signed out: the QR sign-in popup ("Sign in with a QR code"), set by Home
            else item("acc", 1).action?.invoke()
        }
        item("bak", 0).action = exportSettings
        item("bak", 1).action = importSettings
        ConnectionTest.lastSummary(activity)?.let { item("abt", 3).sub = it }
        bindPopups(activity)
        // ---- debug: controller output tests ----
        val tests = com.metallic.chiaki.stream.ControllerTests
        tests.init(activity)
        val dbx = cats.first { it.id == "dbx" }
        dbx.items.first { it.title == "PSN: test connection" }.action = {
            Notices.info("Testing the PSN connection", "One moment", com.pylux.stream.R.drawable.ic_ctl_headphones)
            com.metallic.chiaki.regist.PsnConnectionTest.run(activity) { ok, detail ->
                activity.runOnUiThread {
                    Notices.info(if (ok) "PSN connection works" else "PSN connection failed", detail, com.pylux.stream.R.drawable.ic_ctl_headphones, alert = !ok)
                }
            }
        }
        dbx.items.first { it.title == "Party: log current parties" }.action = {
            Notices.info("Reading your parties", "One moment", com.pylux.stream.R.drawable.ic_ctl_headphones)
            PartyVoice.logCurrentParties(activity) { msg -> Notices.info("Parties logged", msg, com.pylux.stream.R.drawable.ic_ctl_headphones) }
        }
        val target = dbx.items.first { it.title == "Test target" }
        fun refreshTargets(): List<String> {
            val t = tests.targets()
            target.options = listOf("All controllers") + t.mapIndexed { i, a -> "Controller ${i + 1} (…${a.takeLast(5)})" }
            if (target.v >= target.options.size) target.v = 0
            return t
        }
        refreshTargets()
        com.metallic.chiaki.stream.ControllerTests.Test.values().forEach { t ->
            val row = dbx.items.first { it.title == "Test: ${t.title}" }
            row.action = {
                val addresses = refreshTargets()
                val address = if (target.v == 0) null else addresses.getOrNull(target.v - 1)
                tests.run(t, address) { result -> row.sub = result }
            }
        }
        dbx.items.first { it.title == "Stop tests" }.action = {
            tests.stopAll()
            dbx.items.filter { it.title.startsWith("Test: ") }.forEach { it.sub = "Not run yet" }
        }

        val version = com.pylux.stream.BuildConfig.VERSION_NAME
        item("abt", 0).value = "Chiaki TV $version"
        item("abt", 6).value = Device.platformLabel(activity)
        cats.first { it.id == "abt" }.items.first { it.title == "Built by" }.value = builtBy(activity)
        // 7 presses on Version show / hide the Debug settings (hidden from testers)
        var versionPresses = 0
        item("abt", 0).action = {
            if (++versionPresses >= 7) {
                versionPresses = 0
                val show = !DebugFlags.debugMenuVisible
                DebugFlags.set("debugMenuVisible", show)
                if (show) checkFrameGen(p)
                Notices.info(if (show) "Debug settings shown" else "Debug settings hidden", "Settings", com.pylux.stream.R.drawable.ic_set_dbg)
            }
        }
        cats.first { it.id == "abt" }.sub = "Chiaki TV $version"
        if (DebugFlags.debugMenuVisible) checkFrameGen(p)
    }

    /** Debug "Frame generation": asks the graphics driver whether it can do it, off the main thread, and says so in the row.
     *  Where it can't (or on a TV, whose video path doesn't pass through the graphics chip) the switch stays off. */
    private fun checkFrameGen(p: Preferences) {
        val row = cats.first { it.id == "dbx" }.items.first { it.title == "Frame generation" }
        val tv = p.isTvDevice()
        kotlin.concurrent.thread(name = "FrameGenCheck") {
            val can = !tv && com.metallic.chiaki.stream.FrameGenSupport.check()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val gpu = com.metallic.chiaki.stream.FrameGenSupport.gpu.replace("(TM) ", "").ifBlank { "graphics chip" }
                row.sub = when {
                    tv -> "Phones and tablets only"
                    can -> "$FRAME_GEN_SUB. This device's $gpu can do it"
                    else -> "This device's $gpu can't do it. It needs a Snapdragon with Qualcomm's frame extrapolation, about Snapdragon 888 and newer"
                }
                if (!can) { row.v = 0; if (DebugFlags.frameGenOffered) DebugFlags.set("frameGenOffered", false) }
            }
        }
    }

    /** Real account values for the "Account and consoles" page (signed-in PSN name, registered console count). */
    fun setAccount(onlineId: String, registeredConsoles: Int) {
        val acc = cats.first { it.id == "acc" }
        val name = onlineId.ifBlank { "Not signed in" }
        acc.items[0].value = name
        acc.items[2].value = registeredConsoles.toString()
        acc.sub = "$name · $registeredConsoles console" + (if (registeredConsoles == 1) "" else "s")
    }

    /** Populate the Compose rows from CloudPad's real Preferences and write every adjustment back. */
    fun bind(p: Preferences) {
        fun item(cat: String, index: Int) = cats.first { it.id == cat }.items[index]
        fun bind(cat: String, index: Int, value: Int, write: (Int) -> Unit) {
            item(cat, index).apply { v = value; onChanged = write }
        }

        // Home: background, and each widget's position (moving one shifts the others, like moving it on the tab)
        HomeLayout.load(p)
        bind("home", 0, HomeLayout.background) { HomeLayout.setBackground(p, it) }
        fun syncPositions() {
            val order = HomeLayout.currentIds()
            HomeLayout.ids.forEachIndexed { i, id -> item("home", 1 + i).v = order.indexOf(id).coerceAtLeast(0) }
        }
        HomeLayout.ids.forEachIndexed { i, id ->
            item("home", 1 + i).onChanged = { pos ->
                val l = HomeLayout.currentIds().toMutableList()
                l.remove(id); l.add(pos.coerceIn(0, l.size), id)
                HomeLayout.setOrder(p, l)
            }
        }
        item("home", 1 + HomeLayout.ids.size).action = { HomeLayout.setOrder(p, null) }
        bind("home", 2 + HomeLayout.ids.size, HomeLayout.startTab) { HomeLayout.setStartTab(p, it) }
        bind("home", 3 + HomeLayout.ids.size, if (HomeLayout.particles) 1 else 0) { HomeLayout.setParticles(p, it == 1) }
        bind("home", 4 + HomeLayout.ids.size, if (HomeLayout.glitter) 1 else 0) { HomeLayout.setGlitter(p, it == 1) }
        bind("home", 5 + HomeLayout.ids.size, if (HomeLayout.clock) 1 else 0) { HomeLayout.setClock(p, it == 1) }
        bind("home", 6 + HomeLayout.ids.size, if (HomeLayout.gameArt) 1 else 0) { HomeLayout.setGameArt(p, it == 1) }
        bind("home", 7 + HomeLayout.ids.size, if (HomeLayout.waveTint) 1 else 0) { HomeLayout.setWaveTint(p, it == 1) }
        bind("home", 8 + HomeLayout.ids.size, HomeLayout.artStrength) { HomeLayout.setArtStrength(p, it) }
        bind("home", 9 + HomeLayout.ids.size, if (HomeLayout.waveFade) 1 else 0) { HomeLayout.setWaveFade(p, it == 1) }
        bind("home", 10 + HomeLayout.ids.size, if (HomeLayout.clock24h) 1 else 0) { HomeLayout.setClock24h(p, it == 1) }
        bind("home", 11 + HomeLayout.ids.size, if (HomeLayout.clockAmPm) 1 else 0) { HomeLayout.setClockAmPm(p, it == 1) }
        bind("home", 12 + HomeLayout.ids.size, if (p.homeMenuMusic) 1 else 0) { HomeLayout.setMenuMusic(p, it == 1) }
        bind("home", 13 + HomeLayout.ids.size, HomeLayout.widgetOpacity) { HomeLayout.setWidgetOpacity(p, it) }
        bind("home", 14 + HomeLayout.ids.size, HomeLayout.musicVolume) { HomeLayout.setMusicVolume(p, it) }
        HomeLayout.onOrderChanged = { syncPositions() }
        syncPositions()

        val resolutions = Preferences.Resolution.values()
        val fpsValues = Preferences.FPS.values()
        val codecs = Preferences.Codec.values()
        bind("rp", 0, resolutions.indexOf(p.resolution).coerceAtLeast(0)) { resolutions.getOrNull(it)?.let { value -> p.resolution = value } }
        bind("rp", 1, fpsValues.indexOf(p.fps).coerceAtLeast(0)) { fpsValues.getOrNull(it)?.let { value -> p.fps = value } }
        item("rp", 2).apply {
            max = p.bitrateMaxKbps / 1000
            sub = if (max > 100) "Auto follows the resolution. Over 100 needs a PS5 and very good Wi-Fi at home"
                else "Auto follows the resolution. Over 50 needs a PS5 and a good connection"
        }
        // Mbps on the slider, kbps stored; 0 = Auto (no bitrate set). A saved value off the 5s (an old 2 Mbps) is shown
        // as is and moves onto the 5s with the first press
        bind("rp", 2, p.bitrate?.let { (it / 1000).coerceIn(1, p.bitrateMaxKbps / 1000) } ?: 0) { p.bitrate = if (it <= 0) null else it * 1000 }
        bind("rp", 3, codecs.indexOf(p.codec).coerceAtLeast(0)) { codecs.getOrNull(it)?.let { value -> p.codec = value } }
        if (Preferences.amlogicHevc) item("rp", 3).sub = "H.264 is smoother on this device. H.265 needs a PS5"
        bind("rp", 4, if (p.remotePlayHdr) 1 else 0) { p.remotePlayHdr = it == 1 }
        bind("rp", 5, p.streamAudioMode) { p.streamAudioMode = it }
        bind("rp", 6, if (p.remotePlayLowLatency) 1 else 0) {
            p.remotePlayLowLatency = it == 1
            lockRemotePlay(it == 1)
        }
        lockRemotePlay(p.remotePlayLowLatency)
        // PS5 cloud accessibility: each change also reaches a running cloud stream (CloudA11yHooks)
        fun a11y(write: () -> Unit) { write(); CloudA11yHooks.onChanged?.invoke() }
        bind("a11y", 0, if (p.cloudScreenReader) 1 else 0) { a11y { p.cloudScreenReader = it == 1 } }
        bind("a11y", 1, p.cloudScreenReaderSpeed) { a11y { p.cloudScreenReaderSpeed = it } }
        bind("a11y", 2, p.cloudScreenReaderVolume) { a11y { p.cloudScreenReaderVolume = it } }
        bind("a11y", 3, p.cloudTextSize + 1) { a11y { p.cloudTextSize = it - 1 } }
        bind("a11y", 4, if (p.cloudBoldText) 1 else 0) { a11y { p.cloudBoldText = it == 1 } }
        bind("a11y", 5, if (p.cloudHigherContrast) 1 else 0) { a11y { p.cloudHigherContrast = it == 1 } }

        // CAS sharpening has no UI any more: make sure it isn't left on from before
        if (p.imageProcessing == "cas") p.imageProcessing = "off"
        bind("pic", 0, if (p.adaptiveFramePacingEnabled) 1 else 0) { p.adaptiveFramePacingEnabled = it == 1 }
        bind("pic", 1, if (p.fsrEnabled && !p.isTvDevice()) 1 else 0) { on ->
            if (p.isTvDevice()) cats.first { c -> c.id == "pic" }.items[1].v = 0
            else {
                p.imageProcessing = if (on == 1) "fsr" else "off"
                p.fsrUpscalingEnabled = on == 1
            }
        }

        bind("ctl", 1, if (p.swapCrossMoon) 1 else 0) { p.swapCrossMoon = it == 1 }
        bind("ctl", 2, if (p.motionEnabled) 1 else 0) { p.motionEnabled = it == 1 }
        bind("ctl", 3, if (p.onScreenControlsEnabled) 1 else 0) { p.onScreenControlsEnabled = it == 1 }
        bind("ctl", 4, if (p.touchpadOnlyEnabled) 1 else 0) { p.touchpadOnlyEnabled = it == 1 }
        bind("ctl", 6, if (p.buttonHapticEnabled) 1 else 0) { p.buttonHapticEnabled = it == 1 }
        bind("ctl", 7, if (p.psButtonConsoleMode) 1 else 0) { p.psButtonConsoleMode = it == 1 }
        bind("ctl", 8, p.phonePadLayout) { p.phonePadLayout = it }
        // streaming library's verbose log level (also in problem reports)
        bind("abt", 7, p.deviceType) { p.deviceType = it }
        bind("abt", 5, if (p.logVerbose) 1 else 0) {
            p.logVerbose = it == 1
            com.metallic.chiaki.common.Diagnostics.setRecording(it == 1)   // the continuous recorder only while on
        }

        bind("aud", 0, p.controllerSpeakerVolumePercent) { p.controllerSpeakerVolumePercent = it }
        bind("aud", 1, p.controllerHeadphoneVolumePercent) { p.controllerHeadphoneVolumePercent = it }
        bind("aud", 2, if (p.micEnabled) 1 else 0) { p.micEnabled = it == 1; MicPermission.onSwitch?.invoke(it == 1) }
        // Output routing is automatic: speaker by default, the DualSense jack takes over when plugged in.
        // The old manual toggles are gone from the UI, so pin the prefs to that behaviour.
        p.controllerHeadphoneOutput = false
        p.controllerAutoSwitchOutput = true

        // Off / Minimal / Detailed onto the two stored prefs (switch + type), so existing setups carry over
        bind("ovl", 0, if (!p.showPerformanceOverlay) 0 else if (p.performanceOverlayMode == "full") 2 else 1) {
            p.showPerformanceOverlay = it != 0
            if (it != 0) p.performanceOverlayMode = if (it == 2) "full" else "minimal"
        }
        bind("ovl", 1, p.performanceOverlayOpacityPercent) { p.performanceOverlayOpacityPercent = it }
        bind("ovl", 3, if (p.pipEnabled) 1 else 0) { p.pipEnabled = it == 1 }

        // Cloud · Game Library (pscloud) and Game Catalog (psnow): resolution / datacenter / bitrate (kbps <-> Mbps)
        val libRes = listOf(720, 1080, 1440, 2160)
        val catRes = listOf(720, 1080)
        bind("lib", 0, libRes.indexOf(p.getCloudResolutionPscloud()).coerceAtLeast(0)) { libRes.getOrNull(it)?.let(p::setCloudResolutionPscloud) }
        bind("cat", 0, catRes.indexOf(p.getCloudResolutionPsnow()).coerceAtLeast(0)) { catRes.getOrNull(it)?.let(p::setCloudResolutionPsnow) }
        val (libDcL, libDcV) = datacenters(p.getCloudDatacentersJsonPscloud())
        item("lib", 1).options = libDcL
        bind("lib", 1, libDcV.indexOf(p.getCloudDatacenterPscloud()).coerceAtLeast(0)) { libDcV.getOrNull(it)?.let(p::setCloudDatacenterPscloud) }
        val (catDcL, catDcV) = datacenters(p.getCloudDatacentersJsonPsnow())
        item("cat", 1).options = catDcL
        bind("cat", 1, catDcV.indexOf(p.getCloudDatacenterPsnow()).coerceAtLeast(0)) { catDcV.getOrNull(it)?.let(p::setCloudDatacenterPsnow) }
        bind("lib", 2, p.getCloudBitratePscloud() / 1000) { p.setCloudBitratePscloud(it * 1000) }
        bind("lib", 3, if (p.cloudHevcOnly) 1 else 0) { p.cloudHevcOnly = it == 1 }
        bind("lib", 4, if (p.cloudHdr) 1 else 0) { p.cloudHdr = it == 1 }
        bind("lib", 5, if (p.cloudAudio3d) 1 else 0) { p.cloudAudio3d = it == 1 }
        bind("cat", 2, p.getCloudBitratePsnow() / 1000) { p.setCloudBitratePsnow(it * 1000) }

        // Region: store locale (the legacy "locale_display") + the locale cached from the PSN account
        val locales = com.metallic.chiaki.cloudplay.CloudLocale.STORE_LOCALES
        item("reg", 0).options = locales.map { (code, label) -> "$label ($code)" }
        bind("reg", 0, locales.indexOfFirst { it.first == p.getCloudStoreLocale() }.coerceAtLeast(0)) { i ->
            locales.getOrNull(i)?.let { p.setUserSelectedCloudStoreLocale(it.first) }
        }
        item("reg", 1).value = p.getRawStoredLocale() ?: "Not set"

        // controller card
        vibration.apply { v = if (p.controllerVibrationEnabled) 1 else 0; onChanged = { p.controllerVibrationEnabled = it == 1 } }
        triggerEffects.apply { v = if (p.controllerTriggerEffectsEnabled) 1 else 0; onChanged = { p.controllerTriggerEffectsEnabled = it == 1 } }
        bind("acc", 3, if (p.discoveryEnabled) 1 else 0) { p.discoveryEnabled = it == 1 }
        // Debug
        val df = DebugFlags
        val dbxItems = cats.first { it.id == "dbx" }.items
        // (a switch missing from the list above is only missing: it used to stop the app from starting)
        fun debug(title: String, value: Int, write: (Int) -> Unit) {
            val at = dbxItems.indexOfFirst { it.title == title }
            if (at < 0) android.util.Log.e("Settings", "no Debug row called $title") else bind("dbx", at, value, write)
        }
        fun debugSwitch(title: String, on: Boolean, key: String) = debug(title, if (on) 1 else 0) { df.set(key, it == 1) }
        debug("Frame generation", if (df.frameGenOffered) 1 else 0) { on ->
            // only once the driver has said yes (checkFrameGen)
            if (on == 1 && com.metallic.chiaki.stream.FrameGenSupport.supported != true) dbxItems.first { it.title == "Frame generation" }.v = 0
            else df.set("frameGenOffered", on == 1)
        }
        debugSwitch("Video: lowest latency", df.lowestLatencyVideo, "lowestLatencyVideo")
        debugSwitch("Video: HEVC low-latency mode", df.hevcLowLatency, "hevcLowLatency")
        debugSwitch("Video: HEVC without max-size keys", df.hevcNoMaxSize, "hevcNoMaxSize")
        debug("Haptics: strength", df.hapticsStrengthIndex) { df.setInt("hapStrengthV2", it) }
        debug("Haptics: reserve", df.hapticsReserveIndex) { df.setInt("hapReserve", it) }
        debug("Haptics: controller buffer", df.padBufferIndex) { df.setInt("padBuffer", it) }
        debugSwitch("Haptics: fuller right side", df.hapticsJoinRight, "hapticsJoinRight")
        debugSwitch("Phone layout", df.phoneLayout, "phoneLayout")
        debugSwitch("Phone menus: narrower", df.narrowMenus, "narrowMenus")
        debugSwitch("Phone Remote Play: particles", df.remoteSparkles, "remoteSparkles")
        debugSwitch("Stream menu: game colour", df.streamMenuTint, "streamMenuTint")
        debugSwitch("Stream menu: game colour on cards", df.streamCardTint, "streamCardTint")
        debugSwitch("Controller: mute button", df.micButton, "micButton")
        // (never kept: off again when the app starts)
        val hear = dbxItems.first { it.title == MIC_TEST }
        com.metallic.chiaki.stream.WiredMicTest.stop(); hear.sub = MIC_TEST_SUB
        debug(MIC_TEST, 0) { on ->
            if (on == 1) com.metallic.chiaki.stream.WiredMicTest.start({ hear.sub = it }, { hear.v = 0 })
            else { com.metallic.chiaki.stream.WiredMicTest.stop(); hear.sub = MIC_TEST_SUB }
        }
        debug("Speaker: multiplayer controller buffer", df.multiPadLatencyIndex) { df.setInt("multiLatencyV2", it) }
        debug("Audio test: speaker layout sent at start", df.audioFullMode) { df.setInt("audioFullMode", it) }
        debug("Preview: see-through blur", df.seeThroughBlur) { df.setInt("seeThroughBlur", it) }
        debugSwitch("Preview: live blur (system)", df.systemBlur, "systemBlur")
        debugSwitch("Preview: see-through, wave only", df.seeThroughWaveOnly, "seeThroughWaveOnly")
        debugSwitch("Preview: launch ripple via OpenGL", df.glLaunchRipple, "glLaunchRipple")
        debug("Preview: extra PS4 console", if (df.previewPs4Console) 1 else 0) {
            df.set("previewPs4Console", it == 1)
            // off takes away the one "Play: rest mode wake" put up too
            if (it == 0) com.metallic.chiaki.cloudpadui.ui.PreviewConsole.shown = false
        }
        debugSwitch("Screenshots: consoles show online", df.screenshotConsolesOnline, "screenshotConsolesOnline")
        debugSwitch("Release end card", df.releaseEndCard, "releaseEndCard")
        debug("Remote Play card: game art", df.remoteCardArt) { df.setInt("remoteCardArt", it) }
        listOf("Recently Played", "Trophies", "Wishlist", "Online Friends", "Controllers").zip(df.WIDGET_WEIGHT_IDS).forEach { (w, id) ->
            debug("Widget text: $w", df.widgetWeight(id)) { df.setInt("ww_$id", it) }
        }
        dbxItems.firstOrNull { it.title.startsWith("Haptics: record 20 s") }?.action = {
            df.hapticsRecordAt = android.os.SystemClock.elapsedRealtime()
            Notices.info("Recording haptics for 20 s", "Play the effect now", com.pylux.stream.R.drawable.ic_set_dbg)
        }
    }
}

/** Set by the stream menu while a PS5 cloud stream runs: an Accessibility change is sent to the cloud console live. */
object CloudA11yHooks {
    @Volatile var onChanged: (() -> Unit)? = null
}
