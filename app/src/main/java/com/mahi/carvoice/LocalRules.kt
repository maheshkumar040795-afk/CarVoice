package com.mahi.carvoice

import org.json.JSONObject

/** What the assistant decided to do for one spoken request. [source] is shown in the notification. */
data class Plan(val actions: List<JSONObject>, val reply: String, val source: String = "")

/**
 * Fast, offline handling.
 *  - quick(): short control commands (next / pause / volume ...) answered instantly, no internet.
 *  - offline(): rough "play X on Spotify/YouTube" when Gemini can't be reached.
 */
object LocalRules {

    private fun has(t: String, vararg w: String) = w.any { t.contains(it) }

    fun media(cmd: String) = JSONObject().put("type", "media").put("cmd", cmd)
    fun volume(dir: String, steps: Int = 3) =
        JSONObject().put("type", "volume").put("dir", dir).put("steps", steps)
    fun global(cmd: String) = JSONObject().put("type", "global").put("cmd", cmd)
    fun play(app: String, query: String) =
        JSONObject().put("type", "play_music").put("app", app).put("query", query)

    // Words that mean "volume / sound"
    private val volWords = arrayOf("volume", "sound", "வால்யூம்", "சவுண்ட்", "சத்தம்", "ஒலி", "வாலியூம்")
    private val upWords = arrayOf(
        "up", "increase", "high", "louder", "கூட்டு", "கூட்டுங்க", "ஏத்து", "ஏத்துங்க", "அதிகம்",
        "அதிகமா", "அதிகப்படுத்து", "அப்", "ஜாஸ்தி", "இன்க்ரீஸ்", "ஹை"
    )
    private val downWords = arrayOf(
        "down", "decrease", "low", "reduce", "குறை", "குறைச்சு", "குறைங்க", "கம்மி", "கம்மியா",
        "இறக்கு", "டவுன்", "ரெடியூஸ்", "லோ"
    )

    /**
     * English commands the offline listener knows right after the wake word
     * ("buddy next song"). Every phrase here must also be understood by quick() below.
     */
    val QUICK_PHRASES = listOf(
        "next", "next song", "play next song", "play the next song", "skip", "skip song", "skip this song",
        "previous", "previous song", "play previous song", "play the previous song", "last song",
        "pause", "pause song", "pause the song", "pause music", "pause the music",
        "stop", "stop song", "stop the song", "stop music", "stop the music",
        "play", "resume", "continue", "play music", "play song", "play the song", "resume music",
        "volume up", "increase volume", "increase the volume", "turn up", "turn it up",
        "turn up the volume", "louder", "volume down", "decrease volume", "decrease the volume",
        "reduce volume", "reduce the volume", "turn down", "turn it down", "turn down the volume",
        "lower the volume", "mute", "unmute",
        "go back", "go home", "open maps", "open map", "open spotify", "open youtube",
        "start", "start navigation", "start the navigation", "lets go",
        "stop navigation", "exit navigation", "close navigation", "end navigation",
        "scroll down", "scroll up", "go down", "go up", "back", "home", "recent apps",
        "turn on wifi", "turn off wifi", "wifi on", "wifi off", "switch on wifi", "switch off wifi",
        "turn on bluetooth", "turn off bluetooth", "bluetooth on", "bluetooth off",
        "open settings", "settings", "go to settings"
    )

    // ---------- Settings pages ----------
    val SETTINGS_PAGES: Map<String, List<String>> = linkedMapOf(
        "wifi" to listOf("wifi", "wi-fi", "wi fi", "wireless"),
        "bluetooth" to listOf("bluetooth"),
        "sound" to listOf("sound", "sounds", "volume", "audio"),
        "display" to listOf("display", "brightness", "screen"),
        "location" to listOf("location", "gps"),
        "apps" to listOf("apps", "app", "applications"),
        "date" to listOf("date", "time", "date and time"),
        "language" to listOf("language", "languages", "keyboard"),
        "accessibility" to listOf("accessibility"),
        "battery" to listOf("battery"),
        "storage" to listOf("storage"),
        "notifications" to listOf("notification", "notifications"),
        "hotspot" to listOf("hotspot", "tethering"),
        "network" to listOf("network", "internet", "mobile data"),
        "developer" to listOf("developer", "developer options")
    )
    private val settingsRe = Regex("^(open |go to |show |launch )?(the )?(.*?)\\s*settings?$")

    private fun openSettings(page: String) =
        Plan(listOf(JSONObject().put("type", "open_settings").put("page", page)), "", "local")

    private fun settings(t: String): Plan? {
        if (t in setOf("settings", "setting", "open settings", "open setting", "go to settings"))
            return openSettings("main")
        val m = settingsRe.find(t) ?: return null
        val what = m.groupValues[3].trim()
        if (what.isEmpty()) return openSettings("main")
        val page = SETTINGS_PAGES.entries.firstOrNull { (_, w) -> what in w }?.key ?: return null
        return openSettings(page)
    }

    // ---------- Wi-Fi / Bluetooth ----------
    private val wifiWords = setOf("wifi", "wi-fi", "wi fi", "wireless", "wi")
    private fun normWifi(t: String) = t.replace("wi-fi", "wifi").replace("wi fi", "wifi")

    private fun radios(raw: String): Plan? {
        val t = normWifi(raw)
        fun power(type: String, on: Boolean) =
            Plan(listOf(JSONObject().put("type", type).put("on", on)), "", "local")
        when (t) {
            "turn on wifi", "switch on wifi", "enable wifi", "wifi on", "on wifi" -> return power("wifi_power", true)
            "turn off wifi", "switch off wifi", "disable wifi", "wifi off", "off wifi" -> return power("wifi_power", false)
            "turn on bluetooth", "switch on bluetooth", "enable bluetooth", "bluetooth on" -> return power("bluetooth_power", true)
            "turn off bluetooth", "switch off bluetooth", "disable bluetooth", "bluetooth off" -> return power("bluetooth_power", false)
        }
        if (!(t.startsWith("connect") || t.startsWith("join "))) return null
        // "connect wifi to iphone", "connect to iphone hotspot", "join iphone"
        val lead = setOf("connect", "join", "me", "to", "the", "my", "wifi", "with")
        val tail = setOf("hotspot", "wifi", "network", "please", "now")
        val words = t.split(" ").toMutableList()
        while (words.isNotEmpty() && words.first() in lead) words.removeAt(0)
        while (words.isNotEmpty() && words.last() in tail) words.removeAt(words.size - 1)
        val name = words.joinToString(" ").trim()
        if (name.isEmpty()) return openSettings("wifi")
        if (name == "bluetooth") return openSettings("bluetooth")
        return Plan(listOf(JSONObject().put("type", "wifi_connect").put("name", name)), "", "local")
    }

    /** Every fixed phrase the offline engine should know, for grammars. */
    fun grammarPhrases(wifiNames: List<String>): List<String> {
        val out = LinkedHashSet<String>(QUICK_PHRASES)
        for (words in SETTINGS_PAGES.values) for (w in words) {
            if (w.contains("-")) continue
            out += "open $w settings"; out += "$w settings"
        }
        out += listOf("connect wifi", "open wifi")
        for (n in wifiNames) {
            out += "connect to $n"; out += "connect wifi to $n"; out += "connect $n"
            out += "connect to $n hotspot"; out += "join $n"
        }
        return out.toList()
    }

    private val phraseSet by lazy { QUICK_PHRASES.toSet() }
    private val unambiguous: Set<String> by lazy {
        QUICK_PHRASES.filter { p ->
            val key = quick(p)?.actions?.toString() ?: return@filter false
            // Safe to act early only if every longer phrase starting with it does the same thing
            QUICK_PHRASES.filter { it.startsWith("$p ") }
                .all { quick(it)?.actions?.toString() == key }
        }.toSet()
    }

    /** True when [text] is a complete known command that can't still turn into a different one. */
    fun isUnambiguous(text: String): Boolean {
        val t = text.lowercase().trim().removeSuffix(".").trim()
        return t in phraseSet && t in unambiguous
    }

    private val musicApps = listOf("spotify", "youtube", "song", "songs", "music", "ஸ்பாட்டிஃபை", "யூடியூப்")
    private val navigatePrefix = Regex(
        "^(navigate|navigation|take me|drive|go)( to| 2)?\\s+(.+)$"
    )
    private val directionsPrefix = Regex(
        "^(search for|search|find|show me|show|locate|directions to|direction to|directions for|route to|route for|way to|where is)\\s+(.+)$"
    )

    private fun cleanPlace(p: String) = p
        .replace(Regex("\\b(on|in) (the )?(google )?maps?\\b"), "")
        .replace(Regex("^(the|a)\\s+"), "")
        .trim().trim('.', ',')

    /** Map commands: "search porur", "navigate to vadapalani", "start", "stop navigation". */
    private fun maps(t: String): Plan? {
        if (t in setOf("start", "start navigation", "start the navigation", "lets go", "let's go", "start route"))
            return Plan(listOf(JSONObject().put("type", "maps_start")), "", "local")
        if (t in setOf("stop navigation", "exit navigation", "close navigation", "end navigation", "cancel navigation"))
            return Plan(listOf(JSONObject().put("type", "maps_exit")), "", "local")
        if (musicApps.any { t.contains(it) }) return null
        navigatePrefix.find(t)?.let { m ->
            val place = cleanPlace(m.groupValues[3])
            if (place.isNotEmpty() && place != "back" && place != "home")
                return Plan(listOf(JSONObject().put("type", "navigate").put("destination", place)), "", "local")
        }
        directionsPrefix.find(t)?.let { m ->
            val place = cleanPlace(m.groupValues[2])
            if (place.isNotEmpty())
                return Plan(listOf(JSONObject().put("type", "directions").put("destination", place)), "", "local")
        }
        return null
    }

    fun quick(raw: String): Plan? {
        val t = raw.lowercase().trim().removeSuffix(".").trim()
        if (t.isEmpty()) return null
        settings(t)?.let { return it }
        radios(t)?.let { return it }
        when (t) {
            "scroll down", "go down" -> return Plan(listOf(global("scroll_down")), "", "local")
            "scroll up", "go up" -> return Plan(listOf(global("scroll_up")), "", "local")
            "recent apps", "recents" -> return Plan(listOf(global("recents")), "", "local")
        }
        maps(t)?.let { return it }
        if (t.split(Regex("\\s+")).size > 6) return null
        // "open maps" / "open youtube" (short only; longer ones go to Gemini)
        if (t.startsWith("open ") && t.split(" ").size <= 3) {
            var app = t.removePrefix("open ").removePrefix("the ").trim()
            if (app == "map" || app == "maps" || app == "google maps") app = "Maps"
            return Plan(listOf(JSONObject().put("type", "open_app").put("name", app)), "", "local")
        }
        val a = when {
            has(t, "turn it up", "turn up", "louder") -> volume("up")
            has(t, "turn it down", "turn down", "quieter", "softer") -> volume("down")
            has(t, "unmute", "அன்மியூட்") -> volume("unmute")
            has(t, "mute", "மியூட்") -> volume("mute")
            has(t, *volWords) && has(t, *upWords) -> volume("up")
            has(t, *volWords) && has(t, *downWords) -> volume("down")
            has(t, "louder", "சத்தமா") -> volume("up")
            has(t, "next", "அடுத்த", "நெக்ஸ்ட்", "skip", "ஸ்கிப்") -> media("next")
            has(t, "previous", "last song", "முந்தைய", "ப்ரீவியஸ்", "முன்னாடி பாட்டு", "பழைய பாட்டு") -> media("previous")
            has(t, "pause", "stop", "நிறுத்து", "நிறுத்துங்க", "நிப்பாட்டு", "ஸ்டாப்", "பாஸ்", "பாஸ்") -> media("pause")
            has(t, "resume", "continue", "தொடர்", "ரெஸ்யூம்", "மறுபடி போடு", "திரும்ப போடு") -> media("play")
            // "play" alone (no song name) = resume
            t in setOf(
                "play", "play music", "play song", "play the song", "ப்ளே", "ப்ளே பண்ணு",
                "play பண்ணு", "போடு", "பாட்டு போடு"
            ) -> media("play")
            t == "back" || t == "go back" || has(t, "பின்னாடி போ", "பேக் போ") -> global("back")
            t == "home" || t == "go home" || has(t, "ஹோம்") -> global("home")
            else -> null
        } ?: return null
        return Plan(listOf(a), "", "local")
    }

    private val appWords = mapOf(
        "spotify" to listOf("spotify", "ஸ்பாட்டிஃபை", "ஸ்பாட்டிபை", "ஸ்பாட்டிஃபைல"),
        "youtube_music" to listOf("youtube music", "யூடியூப் மியூசிக்"),
        "youtube" to listOf("youtube", "யூடியூப்")
    )
    private val playVerbs = listOf("play", "போடு", "போடுங்க", "ப்ளே", "ஓட்டு", "பாட்டு", "சாங்", "song")
    private val fillerWords = setOf(
        "play", "search", "open", "on", "in",
        "போடு", "போடுங்க", "ப்ளே", "பண்ணு", "பண்ணுங்க", "சர்ச்", "தேடு", "ஓட்டு", "மியூசிக்"
    )

    fun offline(raw: String, defaultApp: String, why: String): Plan {
        quick(raw)?.let { return it }
        val t = raw.lowercase().trim()
        val named = appWords.entries.firstOrNull { (_, w) -> w.any { t.contains(it) } }?.key
        // Only start music when the driver clearly asked for music; otherwise don't guess.
        if (named == null && playVerbs.none { t.contains(it) }) {
            return Plan(emptyList(), "புரியலை, மறுபடி சொல்லுங்க", "offline ($why)")
        }
        val app = named ?: defaultApp
        val allAppPrefixes = appWords.values.flatten()
        val query = t.split(Regex("\\s+"))
            .filter { w -> allAppPrefixes.none { w.startsWith(it) } && w !in fillerWords }
            .joinToString(" ")
            .trim()
        if (query.isEmpty()) return Plan(listOf(media("play")), "", "offline ($why)")
        return Plan(listOf(play(app, query)), "", "offline ($why)")
    }
}
