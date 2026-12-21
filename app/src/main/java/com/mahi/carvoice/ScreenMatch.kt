package com.mahi.carvoice

/**
 * Finds which on-screen button the driver meant: "sound" → "Sound & vibration",
 * "tap wi-fi" → "Wi-Fi". Lets every screen of every app be used by voice.
 */
object ScreenMatch {
    private val prefixes = listOf(
        "tap on ", "tap ", "click on ", "click ", "press ", "select ", "choose ",
        "open ", "go to ", "go into ", "show "
    )

    fun clean(s: String) = s.lowercase()
        .replace("wi-fi", "wifi").replace("wi fi", "wifi")
        .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        .replace(Regex("\\s+"), " ").trim()

    /** Clean, short labels suitable for the offline grammar. */
    fun grammarLabels(labels: List<String>): List<String> = labels
        .map { clean(it) }
        .filter { it.length in 2..40 && it.split(" ").size <= 5 && it.any { c -> c.isLetter() } }
        .distinct()

    fun match(spoken: String, labels: List<String>): String? {
        var t = clean(spoken)
        for (p in prefixes) if (t.startsWith(p)) { t = t.removePrefix(p).trim(); break }
        if (t.length < 2) return null
        val cl = labels.map { it to clean(it) }.filter { it.second.isNotEmpty() && it.second.length <= 60 }
        cl.firstOrNull { it.second == t }?.let { return it.first }
        if (t.length >= 3) {
            cl.firstOrNull { it.second.startsWith("$t ") }?.let { return it.first }
            cl.firstOrNull { " ${it.second} ".contains(" $t ") }?.let { return it.first }
        }
        // Small mis-hearings: "blue tooth" ~ "bluetooth", "displey" ~ "display"
        val best = cl.map { it to similarity(t.replace(" ", ""), it.second.replace(" ", "")) }
            .maxByOrNull { it.second } ?: return null
        return if (best.second >= 0.8) best.first.first else null
    }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val c = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + c)
        }
        return 1.0 - d[a.length][b.length].toDouble() / maxOf(a.length, b.length)
    }
}
