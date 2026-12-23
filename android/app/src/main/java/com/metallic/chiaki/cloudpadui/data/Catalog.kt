package com.metallic.chiaki.cloudpadui.data

/** art keys map to bundled assets under assets/art/<key>/{cover,icon,logo,bg,char}.webp */
data class Game(
    val name: String,
    val plat: String,          // "PS5" / "PS4" / "PS3"
    val genre: String = "action",
    val hue: Long = 0xFF2E4A6B,
    val artKey: String? = null, // "astro","cyber","fnaf","goose" when real art is bundled
    val imageUrl: String? = null,
    val titleId: String? = null,
    val conceptId: Long? = null,
    val lastPlayedMs: Long = 0L,
    val consoleDuid: String? = null
)

data class Console(
    val id: String,
    val kind: String,          // "ps5" / "ps4"
    val status: String,        // "ready" / "standby" / "off"
    val label: String,
    val type: String,
    val name: String,
    val go: String,
    val amb: Long,             // ambient backdrop accent (from the mockup data-art radial)
    val nowPlaying: String? = null,
    /** linked on this device (registered): its menu can remove it */
    val linked: Boolean = false
)

data class CloudTitle(
    val name: String,
    val l1: String,            // logo line 1 (when no logo image)
    val l2: String,            // logo line 2 (may be blank)
    val plat: String,
    val sub: String,           // e.g. "14 h played" / "Not played yet"
    val rim: Long,             // lc: subject-glow / logo rim colour
    val bgTop: Long,           // bright radial colour for the layered background
    val artKey: String? = null
)

object Catalog {
    val consoles = listOf(
        Console("c1", "ps5", "ready", "Ready", "PS5", "PS5-110", "Connect", amb = 0xFF2A6BFF, nowPlaying = "Astro Bot"),
        Console("c2", "ps5", "standby", "Rest mode", "PS5", "Living Room", "Wake and connect", amb = 0xFFC2561C),
        Console("c3", "ps4", "standby", "Rest mode", "PS4 Pro", "Bedroom PS4", "Wake and connect", amb = 0xFF2F6BB0)
    )

    val installed: Map<String, List<Game>> = mapOf(
        "c1" to listOf(
            Game("Astro Bot", "PS5", "platformer", 0xFF2E566B, "astro"),
            Game("Cyberpunk 2077", "PS5", "rpg", 0xFF6B641E, "cyber"),
            Game("FNAF: Security Breach", "PS5", "action", 0xFF6B2E2E, "fnaf"),
            Game("Untitled Goose Game", "PS4", "misc", 0xFF3A6B8A, "goose"),
            Game("Elden Ring", "PS5", "rpg", 0xFF6B5A2E),
            Game("Helldivers 2", "PS5", "shooter", 0xFF6B5A1E),
            Game("Gran Turismo 7", "PS5", "racing", 0xFF2E4A6B),
            Game("God of War Ragnarök", "PS5", "action", 0xFF6B2E3A),
            Game("Hades II", "PS5", "action", 0xFF5A2E6B),
            Game("Stardew Valley", "PS5", "misc", 0xFF2E6B57)
        ),
        "c2" to listOf(
            Game("Spider-Man 2", "PS5", "action", 0xFF6B2E3A),
            Game("Ratchet & Clank", "PS5", "platformer", 0xFF5A2E6B),
            Game("It Takes Two", "PS5", "misc", 0xFF2E566B),
            Game("EA FC 26", "PS5", "sports", 0xFF2E6B57)
        ),
        "c3" to listOf(
            Game("Bloodborne", "PS4", "action", 0xFF3A2E5A),
            Game("The Last of Us II", "PS4", "action", 0xFF2E4A3A),
            Game("Ghost of Tsushima", "PS4", "action", 0xFF6B5A2E)
        )
    )

    val cloud = listOf(
        CloudTitle("Astro Bot", "Astro Bot", "", "PS5", "14 h played", 0xFF9FD8FF, 0xFF2A6FD0, "astro"),
        CloudTitle("Cyberpunk 2077", "Cyberpunk", "2077", "PS5", "38 h played", 0xFFF5E23A, 0xFF1E8FA6, "cyber"),
        CloudTitle("FNAF: Security Breach", "Five Nights at", "Freddy's SB", "PS5", "9 h played", 0xFFFF6A3D, 0xFFB0342A, "fnaf"),
        CloudTitle("Untitled Goose Game", "Untitled Goose", "Game", "PS4", "4 h played", 0xFFEFE7D4, 0xFF4A86C0, "goose"),
        CloudTitle("Returnal", "Returnal", "", "PS5", "12 h played", 0xFFCFE6FF, 0xFF3A7AA0),
        CloudTitle("God of War Ragnarök", "God of War", "Ragnarök", "PS5", "61 h played", 0xFFE8D6B0, 0xFFA8502E),
        CloudTitle("The Last of Us", "The Last", "of Us", "PS4", "24 h played", 0xFFE6E2C8, 0xFF5A7A4A),
        CloudTitle("Bloodborne", "Bloodborne", "", "PS4", "90 h played", 0xFFE4D4C0, 0xFF5A4A7A),
        CloudTitle("Jak II", "Jak II", "", "PS2", "6 h played", 0xFFFFD24A, 0xFFA07A2A),
        CloudTitle("Ape Escape", "Ape Escape", "", "PS1", "Not played yet", 0xFFFFE56A, 0xFF3AA07A)
    )
}

data class LibGame(
    val name: String,
    val gen: String,       // PS5 / PS4 / PS3
    val genre: String,
    val plus: Boolean,     // true = PS Plus catalog, false = owned
    val hue: Long,
    val artKey: String? = null
)

object Library {
    val genres = listOf(
        "all" to "All genres", "action" to "Action", "shooter" to "Shooter", "rpg" to "Role-playing games",
        "racing" to "Racing", "sports" to "Sports", "fighting" to "Fighting",
        "platformer" to "Platformer", "strategy" to "Strategy"
    )
    private val hues = longArrayOf(
        0xFF3A2E6B, 0xFF6B2E3A, 0xFF2E6B57, 0xFF2E4A6B, 0xFF6B5A2E,
        0xFF5A2E6B, 0xFF2E566B, 0xFF6B3E2E, 0xFF3E6B2E, 0xFF2E3E6B
    )
    private val raw = listOf(
        // name, gen, genre, plus
        T("Astro Bot", "PS5", "platformer", false, "astro"),
        T("Returnal", "PS5", "shooter", false), T("God of War Ragnarök", "PS5", "action", false),
        T("Gran Turismo 7", "PS5", "racing", false), T("Horizon Forbidden West", "PS5", "action", false),
        T("Marvel's Spider-Man 2", "PS5", "action", false), T("Demon's Souls", "PS5", "rpg", false),
        T("Tekken 8", "PS5", "fighting", false), T("EA FC 26", "PS5", "sports", false),
        T("Baldur's Gate 3", "PS5", "rpg", false), T("Hades II", "PS5", "action", false),
        T("Mortal Kombat 1", "PS5", "fighting", false),
        T("Cyberpunk 2077", "PS5", "rpg", true, "cyber"), T("Elden Ring", "PS5", "rpg", true),
        T("Helldivers 2", "PS5", "shooter", true), T("Final Fantasy XVI", "PS5", "rpg", true),
        T("Ratchet & Clank", "PS5", "platformer", true), T("Stray", "PS5", "misc", true),
        T("Street Fighter 6", "PS5", "fighting", true), T("Alan Wake 2", "PS5", "action", true),
        T("Sackboy", "PS5", "platformer", true),
        T("FNAF: Security Breach", "PS5", "action", true, "fnaf"),
        T("Ghost of Tsushima", "PS4", "action", false), T("The Last of Us Part II", "PS4", "action", false),
        T("The Witcher 3", "PS4", "rpg", false), T("Resident Evil 4", "PS4", "shooter", false),
        T("Death Stranding", "PS4", "action", false), T("Gran Turismo Sport", "PS4", "racing", false),
        T("Untitled Goose Game", "PS4", "misc", false, "goose"),
        T("Bloodborne", "PS4", "action", true), T("God of War", "PS4", "action", true),
        T("Red Dead Redemption 2", "PS4", "action", true), T("Persona 5 Royal", "PS4", "rpg", true),
        T("Uncharted 4", "PS4", "action", true), T("Sekiro", "PS4", "action", true),
        T("The Last of Us", "PS3", "action", true), T("Heavy Rain", "PS3", "misc", true),
        T("inFAMOUS 2", "PS3", "action", true), T("Uncharted 3", "PS3", "action", true),
        T("Gran Turismo 6", "PS3", "racing", true)
    )
    val all: List<LibGame> = raw.mapIndexed { i, t ->
        LibGame(t.n, t.gen, t.genre, t.plus, hues[i % hues.size], t.art)
    }

    private data class T(val n: String, val gen: String, val genre: String, val plus: Boolean, val art: String? = null)
}

fun artUri(key: String, part: String): String = "file:///android_asset/art/$key/$part.webp"

fun canonicalGenre(value: String): String {
    val key = value.trim().lowercase().replace('-', '_').replace(' ', '_')
    return when (key) {
        "role_playing_game", "role_playing_games", "roleplaying", "roleplaying_games", "rpg" -> "rpg"
        // Sony's store spells some genres differently from our keys
        "sport" -> "sports"
        "music/rhythm", "music_rhythm", "music/_rhythm", "rhythm" -> "music"
        "simulator" -> "simulation"
        "shooters" -> "shooter"
        "platform", "platformers" -> "platformer"
        else -> key
    }
}

fun genreLabel(value: String): String = when (canonicalGenre(value)) {
    "rpg" -> "Role-playing games"
    "music" -> "Music / rhythm"
    "brain_training" -> "Brain training"
    else -> value.trim().replace('_', ' ').replace('-', ' ').lowercase()
        .replaceFirstChar(Char::uppercase)
}
