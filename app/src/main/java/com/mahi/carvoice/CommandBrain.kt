package com.mahi.carvoice

import android.content.Context
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Turns what the driver said (Tamil / English / Tanglish) into a list of actions.
 * Order: instant local rules → Gemini (free tier) → Claude (if a key is set) → offline rules.
 * Call from a background thread.
 */
class CommandBrain(private val ctx: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json".toMediaType()

    fun understand(text: String, screen: List<String>, apps: List<String>): Plan {
        LocalRules.quick(text)?.let { return it }
        val defaultApp = Prefs.musicApp(ctx)
        val userMsg = buildUserMessage(text, screen, apps, defaultApp)

        var why = "no AI key"
        val gemini = Prefs.geminiKey(ctx)
        if (gemini.isNotBlank()) {
            try {
                return parsePlan(askGemini(gemini, userMsg), "gemini")
            } catch (e: Exception) {
                Log.w(TAG, "Gemini failed", e)
                why = "Gemini: ${e.message?.take(60)}"
            }
        }
        val claude = Prefs.claudeKey(ctx)
        if (claude.isNotBlank()) {
            try {
                return parsePlan(askClaude(claude, userMsg), "claude")
            } catch (e: Exception) {
                Log.w(TAG, "Claude failed", e)
                why = "Claude: ${e.message?.take(60)}"
            }
        }
        return LocalRules.offline(text, defaultApp, why)
    }

    private fun buildUserMessage(
        text: String, screen: List<String>, apps: List<String>, defaultApp: String
    ) = buildString {
        appendLine("Default music app: $defaultApp")
        appendLine("Installed apps: ${apps.joinToString(", ")}")
        appendLine("SCREEN (text visible right now): ${screen.joinToString(" | ")}")
        append("Driver said: \"$text\"")
    }

    // ---------- Gemini (Google AI Studio key) ----------

    private fun askGemini(key: String, userMsg: String): String {
        val override = Prefs.modelOverride(ctx).takeIf { it.startsWith("gemini") }
        // "gemini-flash-latest" always points to Google's current Flash model.
        val models = listOfNotNull(override, "gemini-flash-latest", Prefs.DEFAULT_GEMINI_MODEL).distinct()
        var last: Exception? = null
        for (model in models) {
            try {
                return try {
                    callGemini(key, model, userMsg, noThinking = true)
                } catch (e: IOException) {
                    // Some models reject thinkingConfig; retry once without it.
                    if (e.message?.startsWith("HTTP 400") == true) callGemini(key, model, userMsg, noThinking = false)
                    else throw e
                }
            } catch (e: IOException) {
                last = e
                // Model missing or not allowed on this key → try the next one. Other errors: stop.
                val code = e.message?.substringAfter("HTTP ")?.take(3)
                if (code != "404" && code != "403" && code != "400") throw e
            }
        }
        throw last ?: IOException("No Gemini model worked")
    }

    private fun callGemini(key: String, model: String, userMsg: String, noThinking: Boolean): String {
        val genConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("temperature", 0.2)
            .put("maxOutputTokens", 1024)
        if (noThinking) genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
            .put(
                "contents", JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userMsg)))
                )
            )
            .put("generationConfig", genConfig)

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(jsonType))
            .build()

        http.newCall(req).execute().use { resp ->
            val s = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${s.take(200)}")
            val parts = JSONObject(s).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            // Skip any "thought" parts; join the real text.
            return (0 until parts.length())
                .map { parts.getJSONObject(it) }
                .filter { !it.optBoolean("thought", false) }
                .joinToString("") { it.optString("text") }
        }
    }

    // ---------- Claude (optional backup) ----------

    private fun askClaude(key: String, userMsg: String): String {
        val model = Prefs.modelOverride(ctx).takeIf { it.startsWith("claude") }
            ?: Prefs.DEFAULT_CLAUDE_MODEL
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 400)
            .put("system", SYSTEM_PROMPT)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userMsg)))

        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody(jsonType))
            .build()

        http.newCall(req).execute().use { resp ->
            val s = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${s.take(200)}")
            return JSONObject(s).getJSONArray("content").getJSONObject(0).getString("text")
        }
    }

    // ---------- shared ----------

    private fun parsePlan(raw: String, source: String): Plan {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) throw IOException("No JSON in reply: $raw")
        val json = JSONObject(raw.substring(start, end + 1))
        val arr = json.optJSONArray("actions") ?: JSONArray()
        val actions = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        return Plan(actions, json.optString("reply", ""), source)
    }

    companion object {
        private const val TAG = "CommandBrain"

        private val SYSTEM_PROMPT = """
You are the voice assistant inside an Android car head unit. The driver cannot touch the screen.
The driver speaks Tamil, English or Tanglish (speech-to-text may write English words in Tamil script,
e.g. "ஸ்பாட்டிஃபை" = Spotify, "சாங்ஸ்" = songs).

Reply with ONLY one JSON object, no other text:
{"actions":[ ... ], "reply":"..."}

Allowed actions (run in order):
- {"type":"play_music","app":"spotify|youtube_music|youtube","query":"..."}
    Search and start playing. Write the query in English letters (transliterate Tamil), e.g.
    "tamil romantic songs", "ar rahman night melodies", "magale sai abhyankkar".
    If the driver names no app, use the default music app.
    Use "youtube" when the driver says YouTube or asks for a video.
- {"type":"media","cmd":"play|pause|next|previous"}
- {"type":"volume","dir":"up|down|mute|unmute","steps":1-8}
- {"type":"open_app","name":"<exact label from Installed apps>"}
- {"type":"directions","destination":"..."}        (show the route in Google Maps with a Start button;
                                                     use for "search X", "find X", "show route to X")
- {"type":"navigate","destination":"..."}          (start turn-by-turn navigation right away;
                                                     use for "navigate to X", "take me to X")
- {"type":"open_settings","page":"main|wifi|bluetooth|sound|display|location|apps|date|language|accessibility|battery|storage|notifications|hotspot|network|developer"}
- {"type":"wifi_power","on":true|false}             (turn Wi-Fi on/off)
- {"type":"bluetooth_power","on":true|false}
- {"type":"wifi_connect","name":"..."}              (connect to a Wi-Fi / phone hotspot by its name, e.g. "iphone")
- {"type":"maps_start"}                            ("start" / "start navigation" on an open route)
- {"type":"maps_exit"}                             ("stop / exit navigation")
- {"type":"click","text":"<text exactly as it appears in SCREEN>"}
    Use when the driver refers to something on the screen ("first song", "that Polimer live",
    "Skip ad", "Subscriptions").
- {"type":"global","cmd":"back|home|recents|notifications|scroll_down|scroll_up"}
- {"type":"wait","ms":500-4000}                     (between steps that need the screen to load)

"reply": a very short spoken confirmation in Tamil (max 6 words), or "" when the action is obvious
(e.g. next song). If you cannot understand, return no actions and reply "புரியலை, மறுபடி சொல்லுங்க".
Never ask follow-up questions.
""".trimIndent()
    }
}
