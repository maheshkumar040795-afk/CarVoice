package com.mahi.carvoice

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Runs the actions decided by CommandBrain. Call from the main thread (coroutine). */
class ActionExecutor(private val ctx: Context) {

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val acc get() = AssistantAccessibilityService.instance

    /** label (lowercase) -> package, for every app on the launcher */
    private val launcherApps: Map<String, String> by lazy {
        val pm = ctx.packageManager
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(i, PackageManager.MATCH_ALL).associate {
            it.loadLabel(pm).toString() to it.activityInfo.packageName
        }
    }

    fun installedAppNames(): List<String> = launcherApps.keys.sorted()

    suspend fun run(actions: List<JSONObject>) {
        for (a in actions) {
            try {
                runOne(a)
            } catch (e: Exception) {
                Log.w(TAG, "Action failed: $a", e)
            }
        }
    }

    private suspend fun runOne(a: JSONObject) {
        when (a.optString("type")) {
            "play_music" -> playMusic(a.optString("app", Prefs.musicApp(ctx)), a.optString("query"))
            "media" -> media(a.optString("cmd"))
            "volume" -> volume(a.optString("dir"), a.optInt("steps", 3))
            "open_app" -> openApp(a.optString("name"))
            "navigate" -> navigate(a.optString("destination"))
            "click" -> clickWithRetry(a.optString("text"))
            "global" -> acc?.doGlobal(a.optString("cmd"))
            "wait" -> delay(a.optLong("ms", 1000).coerceIn(100, 5000))
        }
    }

    // ---------- music ----------

    private suspend fun playMusic(app: String, query: String) {
        if (query.isBlank()) { media("play"); return }
        if (app == "youtube") { playYouTube(query); return }

        val pkg = if (app == "youtube_music") YT_MUSIC else SPOTIFY
        // Same intent Google Assistant uses: "play X" → app searches and starts playing.
        val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(pkg)
            .putExtra(SearchManager.QUERY, query)
        if (!launch(playIntent)) {
            val uri = if (pkg == SPOTIFY) "spotify:search:${Uri.encode(query)}"
            else "https://music.youtube.com/search?q=${Uri.encode(query)}"
            if (!launch(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg))) return
        }
        // If the app only opened search results, nudge it into playing.
        delay(4000)
        if (!audio.isMusicActive) mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        delay(1500)
        if (!audio.isMusicActive) acc?.clickFirstPlayable()
    }

    private suspend fun playYouTube(query: String) {
        val search = Intent(Intent.ACTION_SEARCH).setPackage(YOUTUBE).putExtra("query", query)
        if (!launch(search)) {
            val web = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            if (!launch(Intent(Intent.ACTION_VIEW, web).setPackage(YOUTUBE))) return
        }
        // Wait for results, then tap the first video.
        repeat(10) {
            delay(700)
            if (acc?.clickYouTubeFirstResult() == true) return
        }
    }

    // ---------- media keys & volume ----------

    private fun media(cmd: String) {
        val code = when (cmd) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return
        }
        mediaKey(code)
    }

    private fun mediaKey(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun volume(dir: String, steps: Int) {
        val flag = AudioManager.FLAG_SHOW_UI
        when (dir) {
            "up" -> repeat(steps.coerceIn(1, 10)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, flag)
            }
            "down" -> repeat(steps.coerceIn(1, 10)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, flag)
            }
            "mute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, flag)
            "unmute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, flag)
        }
    }

    // ---------- apps, maps, screen ----------

    private fun openApp(name: String) {
        val n = name.lowercase().trim()
        if (n.isEmpty()) return
        val apps = launcherApps.entries
        val match = apps.firstOrNull { it.key.lowercase() == n }
            ?: apps.firstOrNull { it.key.lowercase().startsWith(n) }
            ?: apps.firstOrNull { it.key.lowercase().contains(n) }
            ?: apps.firstOrNull { n.contains(it.key.lowercase()) }
            ?: return
        ctx.packageManager.getLaunchIntentForPackage(match.value)?.let { launch(it) }
    }

    private fun navigate(dest: String) {
        if (dest.isBlank()) return
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(dest)}"))
            .setPackage(MAPS)
        if (!launch(nav)) launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}")))
    }

    private suspend fun clickWithRetry(text: String) {
        if (text.isBlank()) return
        repeat(4) {
            if (acc?.clickText(text) == true) return
            delay(600)
        }
    }

    private fun launch(i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Not allowed to start $i", e)
        false
    }

    companion object {
        private const val TAG = "ActionExecutor"
        const val SPOTIFY = "com.spotify.music"
        const val YOUTUBE = "com.google.android.youtube"
        const val YT_MUSIC = "com.google.android.apps.youtube.music"
        const val MAPS = "com.google.android.apps.maps"
    }
}
