package com.mahi.carvoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.util.Locale

/**
 * Always-on listener.
 *
 *  1. Wake listener (Vosk, offline): "hey buddy" alone → step 2.
 *     "hey buddy next song" / "hey buddy connect to iphone" → runs at once, no beep.
 *  2. After the beep:
 *       online  → Google speech-to-text (any sentence) → local rules / screen tap / Gemini
 *       offline → Vosk with a grammar of known commands + buttons on screen
 *     If Google misses ("no match"), Vosk gets a second chance instead of giving up.
 *  3. Follow-up: after screen/settings commands it keeps listening ~6 s without the
 *     wake word, so "open settings" → "sound" → "media volume" flows naturally.
 */
class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceService"
        private const val CHANNEL = "voice"
        private const val NOTIF_ID = 7
        private const val FOLLOW_UP_MS = 6000
        private const val OFFLINE_LISTEN_MS = 6000
        const val ACTION_LISTEN_NOW = "com.mahi.carvoice.LISTEN_NOW"

        fun start(ctx: Context, action: String? = null) {
            val i = Intent(ctx, VoiceService::class.java)
            if (action != null) i.action = action
            ContextCompat.startForegroundService(ctx, i)
        }

        /** Actions after which the driver usually says another screen command. */
        private val FOLLOW_UP_TYPES = setOf(
            "open_settings", "click", "global", "open_app", "wifi_power", "bluetooth_power", "directions"
        )
    }

    private val main = Handler(Looper.getMainLooper())
    // A failure while handling one command must never kill the whole app (that also turns
    // Accessibility to "Not working"). Show it in the notification instead.
    private val errorHandler = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "Command failed", e)
        updateNotif("Error: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
        finishCycle(keepNotif = true)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + errorHandler)
    private var tone: ToneGenerator? = null

    private lateinit var audio: AudioManager
    private lateinit var brain: CommandBrain
    private lateinit var executor: ActionExecutor
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private var model: Model? = null
    private var modelLoading = false
    private var wakeService: SpeechService? = null
    private var wakeRecognizer: Recognizer? = null
    private var wakeKey = ""
    private var localService: SpeechService? = null
    private var recognizer: SpeechRecognizer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var busy = false
    private var keepResultInNotif = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AudioManager::class.java)
        brain = CommandBrain(this)
        executor = ActionExecutor(this)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts.setLanguage(Locale("en", "IN"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.ENGLISH
                }
                tts.setAudioAttributes(assistantAttrs())
                ttsReady = true
            }
        }
        VoiceServiceState.running = true
        goForeground("Starting…")
        // Warm up slow things now, not on the first command.
        scope.launch(Dispatchers.IO) { executor.installedAppNames() }
        startWakeWord()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (busy) "Listening…" else wakeHint())
        if (intent?.action == ACTION_LISTEN_NOW) main.post { onWake() }
        return START_STICKY
    }

    override fun onDestroy() {
        VoiceServiceState.running = false
        stopLocal()
        stopWakeWord()
        wakeRecognizer?.close()
        model?.close()
        model = null
        recognizer?.destroy()
        abandonFocus()
        tts.shutdown()
        tone?.release()
        scope.cancel()
        super.onDestroy()
    }

    // =====================================================================
    // Wake word
    // =====================================================================

    private fun startWakeWord() {
        val m = model
        if (m == null) { loadModel(); return }
        if (busy) return
        try {
            stopLocal()
            stopWakeWord()
            // Re-use the compiled wake grammar; rebuild only when wake words / hotspot names change.
            val key = Prefs.wakeWordsRaw(this) + "|" + Prefs.wifiNamesRaw(this)
            val rec = wakeRecognizer?.takeIf { wakeKey == key }?.also { it.reset() }
                ?: Recognizer(m, 16000.0f, wakeGrammar()).also {
                    wakeRecognizer?.close()
                    wakeRecognizer = it
                    wakeKey = key
                }
            wakeService = SpeechService(rec, 16000.0f).also { it.startListening(wakeListener) }
            if (keepResultInNotif) keepResultInNotif = false else updateNotif(wakeHint())
        } catch (e: Exception) {
            Log.e(TAG, "Wake word failed", e)
            updateNotif("Wake word error: ${e.message}")
            main.postDelayed({ startWakeWord() }, 3000)
        }
    }

    /** Wake words alone, and wake word + every known command ("hey buddy wifi on"). */
    private fun wakeGrammar(): String {
        val arr = JSONArray()
        val phrases = LocalRules.grammarPhrases(Prefs.wifiNames(this))
        for (w in Prefs.wakeWords(this)) {
            arr.put(w)
            for (c in phrases) arr.put("$w $c")
        }
        arr.put("[unk]")
        return arr.toString()
    }

    /** Copies the bundled model from assets to storage once, then loads it. */
    private fun loadModel() {
        if (modelLoading) return
        modelLoading = true
        updateNotif("Preparing offline voice engine…")
        StorageService.unpack(this, "model-en-in", "model",
            { m ->
                model = m
                modelLoading = false
                startWakeWord()
            },
            { e ->
                modelLoading = false
                Log.e(TAG, "Model unpack failed", e)
                updateNotif("Voice model error: ${e.message}")
            })
    }

    private fun stopWakeWord() {
        wakeService?.let { try { it.stop(); it.shutdown() } catch (_: Exception) {} }
        wakeService = null
    }

    private fun wakeHint() = "Say \"${Prefs.wakeWords(this).first()}\""

    private fun cleanVosk(raw: String) = raw.replace("[unk]", " ").trim().replace(Regex("\\s+"), " ")

    /** Splits "hey buddy next song" into ("hey buddy", "next song"); null if no wake word. */
    private fun splitWake(heard: String): Pair<String, String>? {
        val wake = Prefs.wakeWords(this)
            .sortedByDescending { it.length }
            .firstOrNull { heard.startsWith(it) || heard.contains(" $it") } ?: return null
        return wake to heard.substringAfter(wake).trim()
    }

    private val wakeListener = object : org.vosk.android.RecognitionListener {
        private var firedEarly = false
        private var lastPartial = ""

        // Act as soon as a complete, unambiguous command is heard (stable for 2 partials).
        override fun onPartialResult(hypothesis: String?) {
            if (hypothesis == null || busy || firedEarly) return
            val raw = try { JSONObject(hypothesis).optString("partial") } catch (_: Exception) { return }
            val (_, rest) = splitWake(cleanVosk(raw)) ?: return
            if (rest.isEmpty() || !LocalRules.isUnambiguous(rest)) { lastPartial = ""; return }
            if (rest != lastPartial) { lastPartial = rest; return }
            val plan = LocalRules.quick(rest) ?: return
            firedEarly = true
            lastPartial = ""
            main.post { runCommand(rest, plan, "instant") }
        }
        override fun onResult(hypothesis: String?) = final(hypothesis)
        override fun onFinalResult(hypothesis: String?) = final(hypothesis)
        override fun onError(exception: Exception?) {
            Log.w(TAG, "Wake listener error", exception)
            main.postDelayed({ startWakeWord() }, 1000)
        }
        override fun onTimeout() { main.post { startWakeWord() } }

        private fun final(json: String?) {
            lastPartial = ""
            if (firedEarly) { firedEarly = false; return }
            if (json == null || busy) return
            val raw = try { JSONObject(json).optString("text") } catch (_: Exception) { return }
            val heard = cleanVosk(raw)
            if (heard.isBlank()) return
            val (_, rest) = splitWake(heard) ?: return
            val plan = if (rest.isNotEmpty()) LocalRules.quick(rest) else null
            main.post { if (plan != null) runCommand(rest, plan, "instant") else onWake() }
        }
    }

    // =====================================================================
    // After the beep
    // =====================================================================

    private fun onWake() {
        if (busy) return
        busy = true
        stopWakeWord()
        stopLocal()
        requestFocus() // pauses music so the mic hears you
        beep()
        if (isOnline()) {
            updateNotif("Listening…")
            main.postDelayed({ startGoogle() }, 200)
        } else {
            updateNotif("Listening (offline)…")
            main.postDelayed({ startLocal(LocalMode.OFFLINE) }, 200)
        }
    }

    private fun beep() {
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        } catch (_: Exception) {}
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ---------- Google speech-to-text (online) ----------

    private var handledPartial = false
    private var googleRetry = 0

    private val googleListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            if (handledPartial) return
            val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            // Prefer an alternative we can act on locally ("next song" over "next son")
            val text = all.firstOrNull { resolveLocal(it) != null } ?: all.firstOrNull()
            googleRetry = 0
            handleText(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (handledPartial) return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.lowercase()?.trim() ?: return
            if (!LocalRules.isUnambiguous(text)) return
            handledPartial = true
            try { recognizer?.cancel() } catch (_: Exception) {}
            handleText(text)
        }

        override fun onError(error: Int) {
            if (handledPartial) return
            Log.w(TAG, "Speech error $error")
            // Mic still being released by the wake listener: retry once quickly.
            val micBusy = error == SpeechRecognizer.ERROR_AUDIO ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT
            if (micBusy && googleRetry == 0) {
                googleRetry = 1
                if (error == SpeechRecognizer.ERROR_CLIENT) { recognizer?.destroy(); recognizer = null }
                main.postDelayed({ startGoogle() }, 300)
                return
            }
            googleRetry = 0
            // Didn't understand / no internet: don't give up — listen again with the offline engine.
            updateNotif("Didn't catch that (${speechError(error)}) — say it again…")
            beep()
            main.postDelayed({ startLocal(LocalMode.OFFLINE) }, 200)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private val googleIntent by lazy {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
        }
    }

    private fun startGoogle() {
        handledPartial = false
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { startLocal(LocalMode.OFFLINE); return }
        // Re-use one recognizer instead of creating a new one every time (faster).
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(googleListener)
            recognizer = it
        }
        googleIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language(this))
        try {
            r.startListening(googleIntent)
        } catch (e: Exception) {
            Log.w(TAG, "startListening failed", e)
            recognizer?.destroy(); recognizer = null
            startLocal(LocalMode.OFFLINE)
        }
    }

    // ---------- Offline listening (no internet, second chance, follow-up) ----------

    private enum class LocalMode { OFFLINE, FOLLOW_UP }
    private var localMode = LocalMode.OFFLINE

    /** Known commands + the buttons on screen right now (+ wake words in follow-up mode). */
    private fun localGrammar(): String {
        val set = LinkedHashSet<String>(LocalRules.grammarPhrases(Prefs.wifiNames(this)))
        val labels = ScreenMatch.grammarLabels(AssistantAccessibilityService.instance?.clickableLabels().orEmpty())
        for (l in labels) { set += l; set += "tap $l"; set += "open $l" }
        set += Prefs.wakeWords(this)
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        arr.put("[unk]")
        return arr.toString()
    }

    private fun startLocal(mode: LocalMode) {
        val m = model
        if (m == null) { updateNotif("Offline engine not ready"); finishCycle(keepNotif = true); return }
        busy = true
        localMode = mode
        try {
            stopLocal()
            val rec = Recognizer(m, 16000.0f, localGrammar())
            localService = SpeechService(rec, 16000.0f).also {
                it.startListening(localListener, if (mode == LocalMode.FOLLOW_UP) FOLLOW_UP_MS else OFFLINE_LISTEN_MS)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Local listening failed", e)
            updateNotif("Offline listening error: ${e.message}")
            finishCycle(keepNotif = true)
        }
    }

    private fun stopLocal() {
        localService?.let { try { it.stop(); it.shutdown() } catch (_: Exception) {} }
        localService = null
    }

    private val localListener = object : org.vosk.android.RecognitionListener {
        private var lastPartial = ""

        override fun onPartialResult(hypothesis: String?) {
            val raw = try { JSONObject(hypothesis ?: return).optString("partial") } catch (_: Exception) { return }
            val heard = cleanVosk(raw)
            if (heard.isEmpty() || !LocalRules.isUnambiguous(heard)) { lastPartial = ""; return }
            if (heard != lastPartial) { lastPartial = heard; return }
            lastPartial = ""
            main.post { onLocalHeard(heard) }
        }
        override fun onResult(hypothesis: String?) = final(hypothesis)
        override fun onFinalResult(hypothesis: String?) = final(hypothesis)
        override fun onError(exception: Exception?) { main.post { onLocalTimeout() } }
        override fun onTimeout() { main.post { onLocalTimeout() } }

        private fun final(json: String?) {
            lastPartial = ""
            val raw = try { JSONObject(json ?: return).optString("text") } catch (_: Exception) { return }
            val heard = cleanVosk(raw)
            if (heard.isNotEmpty()) main.post { onLocalHeard(heard) }
        }
    }

    private fun onLocalHeard(heard: String) {
        if (localService == null) return
        // Wake word during follow-up → normal listening
        splitWake(heard)?.let { (_, rest) ->
            stopLocal()
            busy = false
            val plan = if (rest.isNotEmpty()) resolveLocal(rest) else null
            if (plan != null) runCommand(rest, plan, "offline") else onWake()
            return
        }
        val plan = resolveLocal(heard) ?: return // not a command: keep listening until timeout
        stopLocal()
        runCommand(heard, plan, if (localMode == LocalMode.FOLLOW_UP) "follow-up" else "offline")
    }

    private fun onLocalTimeout() {
        if (localService == null) return
        stopLocal()
        if (localMode == LocalMode.OFFLINE) {
            updateNotif("Didn't catch that. Try \"next song\", \"open settings\", \"connect to iphone\".")
            finishCycle(keepNotif = true)
        } else {
            finishCycle(keepNotif = true) // follow-up window over: back to the wake word
        }
    }

    // =====================================================================
    // Understanding & running commands
    // =====================================================================

    /** Offline understanding: fixed commands first, then a button on the screen. */
    private fun resolveLocal(text: String): Plan? {
        LocalRules.quick(text)?.let { return it }
        val labels = AssistantAccessibilityService.instance?.clickableLabels().orEmpty()
        val target = ScreenMatch.match(text, labels) ?: return null
        return Plan(listOf(JSONObject().put("type", "click").put("text", target)), "", "screen")
    }

    private fun handleText(text: String?) {
        if (text.isNullOrBlank()) { finishCycle(); return }
        updateNotif("Heard: $text")
        resolveLocal(text)?.let { runCommand(text, it, it.source); return }
        scope.launch {
            val plan = withContext(Dispatchers.IO) {
                brain.understand(
                    text,
                    AssistantAccessibilityService.instance?.visibleTexts().orEmpty(),
                    executor.installedAppNames()
                )
            }
            runCommand(text, plan, plan.source)
        }
    }

    /** Runs a plan, shows the result, then either keeps listening (follow-up) or returns to the wake word. */
    private fun runCommand(spoken: String, plan: Plan, source: String) {
        busy = true
        stopWakeWord()
        scope.launch {
            // Let the music app get audio focus back first, otherwise "pause" is undone by its resume.
            if (focusRequest != null) { abandonFocus(); delay(350) }
            val result = executor.run(plan.actions)
            updateNotif("\"$spoken\" → $result [$source]")
            if (plan.reply.isNotBlank() && Prefs.spokenReplies(this@VoiceService)) speak(plan.reply)
            val followUp = plan.actions.any { it.optString("type") in FOLLOW_UP_TYPES }
            if (followUp && AssistantAccessibilityService.instance != null) {
                delay(700) // let the new screen appear so its buttons are in the grammar
                startLocal(LocalMode.FOLLOW_UP)
            } else {
                finishCycle(keepNotif = true)
            }
        }
    }

    private fun speechError(code: Int) = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech heard"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "no internet"
        SpeechRecognizer.ERROR_AUDIO -> "mic busy"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "mic permission"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        SpeechRecognizer.ERROR_CLIENT -> "client error"
        SpeechRecognizer.ERROR_SERVER -> "Google server error"
        else -> "error $code"
    }

    private fun finishCycle(keepNotif: Boolean = false) {
        keepResultInNotif = keepNotif
        try { recognizer?.cancel() } catch (_: Exception) {}
        stopLocal()
        abandonFocus()
        busy = false
        main.postDelayed({ startWakeWord() }, 150)
    }

    // =====================================================================
    // Audio / notification helpers
    // =====================================================================

    private fun assistantAttrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun requestFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(assistantAttrs())
            .build()
        audio.requestAudioFocus(req)
        focusRequest = req
    }

    private fun abandonFocus() {
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun speak(text: String) {
        if (ttsReady) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
    }

    private fun buildNotif(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Voice assistant", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val listen = PendingIntent.getService(
            this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_LISTEN_NOW),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Car Voice")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Listen", listen).build())
            .build()
    }

    private fun goForeground(text: String) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotif(text), type)
    }

    private fun updateNotif(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(text))
    }
}
