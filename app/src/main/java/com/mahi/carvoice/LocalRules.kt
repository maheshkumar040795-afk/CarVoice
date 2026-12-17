package com.mahi.carvoice

import org.json.JSONObject

/** What the assistant decided to do for one spoken request. */
data class Plan(val actions: List<JSONObject>, val reply: String)

/**
 * Fast, offline handling.
 *  - quick(): short commands (next / pause / volume ...) answered instantly, no internet.
 *  - offline(): rough "play X on Spotify/YouTube" when there is no internet or no API key.
 */
object LocalRules {

    private fun has(t: String, vararg w: String) = w.any { t.contains(it) }

    fun media(cmd: String) = JSONObject().put("type", "media").put("cmd", cmd)
    fun volume(dir: String, steps: Int = 3) =
        JSONObject().put("type", "volume").put("dir", dir).put("steps", steps)
    fun global(cmd: String) = JSONObject().put("type", "global").put("cmd", cmd)
    fun play(app: String, query: String) =
        JSONObject().put("type", "play_music").put("app", app).put("query", query)

    fun quick(raw: String): Plan? {
        val t = raw.lowercase().trim()
        if (t.isEmpty() || t.split(Regex("\\s+")).size > 4) return null
        val a = when {
            has(t, "volume up", "சத்தம் கூட்டு", "சவுண்ட் கூட்டு", "சவுண்ட் ஏத்து", "வால்யூம் அப்", "வால்யூம் கூட்டு") -> volume("up")
            has(t, "volume down", "சத்தம் குறை", "சவுண்ட் குறை", "வால்யூம் டவுன்", "வால்யூம் குறை") -> volume("down")
            has(t, "unmute", "அன்மியூட்") -> volume("unmute")
            has(t, "mute", "மியூட்") -> volume("mute")
            has(t, "next", "அடுத்த", "நெக்ஸ்ட்") -> media("next")
            has(t, "previous", "முந்தைய", "ப்ரீவியஸ்") -> media("previous")
            has(t, "pause", "stop", "நிறுத்து", "ஸ்டாப்", "பாஸ் பண்ணு") -> media("pause")
            has(t, "resume", "continue", "தொடர்", "ரெஸ்யூம்") -> media("play")
            t == "back" || has(t, "பின்னாடி போ", "பேக் போ") -> global("back")
            t == "home" || has(t, "ஹோம்") -> global("home")
            else -> null
        } ?: return null
        return Plan(listOf(a), "")
    }

    private val appWords = mapOf(
        "spotify" to listOf("spotify", "ஸ்பாட்டிஃபை", "ஸ்பாட்டிபை", "ஸ்பாட்டிஃபைல"),
        "youtube_music" to listOf("youtube music", "யூடியூப் மியூசிக்"),
        "youtube" to listOf("youtube", "யூடியூப்")
    )
    private val fillerWords = setOf(
        "play", "search", "open", "on", "in",
        "போடு", "போடுங்க", "ப்ளே", "பண்ணு", "பண்ணுங்க", "சர்ச்", "தேடு", "ஓட்டு", "மியூசிக்"
    )

    fun offline(raw: String, defaultApp: String): Plan {
        quick(raw)?.let { return it }
        val t = raw.lowercase().trim()
        val app = when {
            appWords.getValue("youtube_music").any { t.contains(it) } -> "youtube_music"
            appWords.getValue("spotify").any { t.contains(it) } -> "spotify"
            appWords.getValue("youtube").any { t.contains(it) } -> "youtube"
            else -> defaultApp
        }
        val allAppPrefixes = appWords.values.flatten()
        val query = t.split(Regex("\\s+"))
            .filter { w -> allAppPrefixes.none { w.startsWith(it) } && w !in fillerWords }
            .joinToString(" ")
            .trim()
        if (query.isEmpty()) return Plan(emptyList(), "புரியலை, மறுபடி சொல்லுங்க")
        return Plan(listOf(play(app, query)), "")
    }
}
