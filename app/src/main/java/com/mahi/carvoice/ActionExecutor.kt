package com.mahi.carvoice

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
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

    /** Runs all actions; returns a short summary for the notification. */
    suspend fun run(actions: List<JSONObject>): String {
        if (actions.isEmpty()) return "nothing to do"
        val results = mutableListOf<String>()
        for (a in actions) {
            results += try {
                runOne(a)
            } catch (e: Exception) {
                Log.w(TAG, "Action failed: $a", e)
                "${a.optString("type")} failed: ${e.message?.take(40)}"
            }
        }
        return results.joinToString(", ")
    }

    private suspend fun runOne(a: JSONObject): String {
        return when (val type = a.optString("type")) {
            "play_music" -> {
                val app = a.optString("app", Prefs.musicApp(ctx)); val q = a.optString("query")
                playMusic(app, q); "play \"$q\" on $app"
            }
            "media" -> media(a.optString("cmd"))
            "volume" -> volume(a.optString("dir"), a.optInt("steps", 3))
            "open_app" -> { openApp(a.optString("name")); "open ${a.optString("name")}" }
            "navigate" -> { val d = a.optString("destination"); navigate(d); "navigate to $d" }
            "directions" -> { val d = a.optString("destination"); directions(d); "route to $d (say start)" }
            "maps_start" -> mapsStart()
            "maps_exit" -> mapsExit()
            "click" -> {
                val t = a.optString("text")
                if (clickWithRetry(t)) "tapped \"$t\"" else "couldn't find \"$t\""
            }
            "global" -> {
                val c = a.optString("cmd")
                if (acc == null) "$c: accessibility off" else { acc?.doGlobal(c); c }
            }
            "wait" -> { delay(a.optLong("ms", 1000).coerceIn(100, 5000)); "wait" }
            else -> "unknown action $type"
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
        if (!audio.isMusicActive) media("play")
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
            delay(500)
            if (acc?.clickYouTubeFirstResult() == true) return
        }
    }

    // ---------- media keys & volume ----------

    /** Media apps that are open right now, most recent first. Needs Notification access. */
    private fun mediaControllers(): List<MediaController>? = try {
        ctx.getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(ctx, MediaListenerService::class.java))
    } catch (e: SecurityException) {
        null // Notification access not granted
    }

    private fun appLabel(pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun media(cmd: String): String {
        val controllers = mediaControllers()
        if (!controllers.isNullOrEmpty()) {
            // Pause/next go to whatever is playing; otherwise to the most recent media app.
            val c = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: controllers.first()
            val t = c.transportControls
            when (cmd) {
                "play" -> t.play()
                "pause" -> t.pause()
                "next" -> t.skipToNext()
                "previous" -> t.skipToPrevious()
                else -> return "media: unknown $cmd"
            }
            return "$cmd → ${appLabel(c.packageName)}"
        }
        // Fallback: media key (may be swallowed by some head units)
        val code = when (cmd) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return "media: unknown $cmd"
        }
        mediaKey(code)
        return if (controllers == null) "$cmd via key (turn on Notification access)"
        else "$cmd via key (no music app open)"
    }

    private fun mediaKey(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** Changes media volume. Returns e.g. "volume 10→13/30" so we can see if it really moved. */
    private fun volume(dir: String, steps: Int): String {
        val flag = AudioManager.FLAG_SHOW_UI
        val s = AudioManager.STREAM_MUSIC
        val before = audio.getStreamVolume(s)
        val max = audio.getStreamMaxVolume(s)
        val n = steps.coerceIn(1, 10)
        val direction = when (dir) {
            "up" -> AudioManager.ADJUST_RAISE
            "down" -> AudioManager.ADJUST_LOWER
            "mute" -> AudioManager.ADJUST_MUTE
            "unmute" -> AudioManager.ADJUST_UNMUTE
            else -> return "volume: unknown $dir"
        }
        val times = if (dir == "up" || dir == "down") n else 1
        repeat(times) { audio.adjustStreamVolume(s, direction, flag) }
        var after = audio.getStreamVolume(s)
        if (after == before && (dir == "up" || dir == "down")) {
            // Some head units route volume differently: try the system's "current" stream.
            repeat(times) { audio.adjustVolume(direction, flag) }
            after = audio.getStreamVolume(s)
            if (after == before) {
                // Last resort: set the level directly (~1/10 of the range per step).
                val delta = maxOf(1, max / 10) * n * (if (dir == "up") 1 else -1)
                audio.setStreamVolume(s, (before + delta).coerceIn(0, max), flag)
                after = audio.getStreamVolume(s)
            }
        }
        return "volume $before→$after/$max"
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

    /** Last place asked for, so "start" can still begin navigation if tapping fails. */
    private var lastDestination: String? = null

    /** Shows the route preview (with the Start button) for a place. */
    private fun directions(dest: String) {
        if (dest.isBlank()) return
        lastDestination = dest
        val uri = Uri.parse(
            "https://www.google.com/maps/dir/?api=1&travelmode=driving&destination=${Uri.encode(dest)}"
        )
        if (!launch(Intent(Intent.ACTION_VIEW, uri).setPackage(MAPS))) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}")))
        }
    }

    /** Presses Maps' Start button; if that can't be done, starts navigation to the last place. */
    private suspend fun mapsStart(): String {
        repeat(4) {
            val a = acc
            if (a != null && a.currentPackage() == MAPS &&
                a.clickExact(listOf("Start", "Start navigation", "Resume", "Resume navigation"))
            ) return "pressed Start in Maps"
            delay(500)
        }
        val d = lastDestination ?: return if (acc == null) "start: accessibility off" else "start: no route open"
        navigate(d)
        return "navigation started to $d"
    }

    private suspend fun mapsExit(): String {
        repeat(3) {
            if (acc?.clickExact(listOf("Exit navigation", "Close navigation", "Exit", "Close")) == true)
                return "navigation closed"
            delay(400)
        }
        return if (acc == null) "exit: accessibility off" else "exit: button not found"
    }

    private fun navigate(dest: String) {
        if (dest.isBlank()) return
        lastDestination = dest
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(dest)}"))
            .setPackage(MAPS)
        if (!launch(nav)) launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}")))
    }

    private suspend fun clickWithRetry(text: String): Boolean {
        if (text.isBlank()) return false
        repeat(4) {
            if (acc?.clickText(text) == true) return true
            delay(600)
        }
        return false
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
