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
 * Always-on listener:
 *   wake word (Vosk, offline & free) → beep → speech-to-text → CommandBrain → ActionExecutor → back to wake word
 */
class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceService"
        private const val CHANNEL = "voice"
        private const val NOTIF_ID = 7
        const val ACTION_LISTEN_NOW = "com.mahi.carvoice.LISTEN_NOW"

        fun start(ctx: Context, action: String? = null) {
            val i = Intent(ctx, VoiceService::class.java)
            if (action != null) i.action = action
            ContextCompat.startForegroundService(ctx, i)
        }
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
                val r = tts.setLanguage(Locale("ta", "IN"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale("en", "IN")
                }
                tts.setAudioAttributes(assistantAttrs())
                ttsReady = true
            }
        }
        VoiceServiceState.running = true
        goForeground("Starting…")
        startWakeWord()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (busy) "Listening…" else wakeHint())
        if (intent?.action == ACTION_LISTEN_NOW) main.post { onWake() }
        return START_STICKY
    }

    override fun onDestroy() {
        VoiceServiceState.running = false
        stopOfflineCommand()
        stopWakeWord()
        model?.close()
        model = null
        recognizer?.destroy()
        abandonFocus()
        tts.shutdown()
        tone?.release()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- wake word ----------

    private fun startWakeWord() {
        val m = model
        if (m == null) { loadModel(); return }
        if (busy) return
        try {
            stopWakeWord()
            val rec = Recognizer(m, 16000.0f, buildGrammar())
            wakeService = SpeechService(rec, 16000.0f).also { it.startListening(wakeListener) }
            // Keep the last command's result visible (useful when testing); otherwise show the hint.
            if (keepResultInNotif) keepResultInNotif = false else updateNotif(wakeHint())
        } catch (e: Exception) {
            Log.e(TAG, "Wake word failed", e)
            updateNotif("Wake word error: ${e.message}")
            main.postDelayed({ startWakeWord() }, 3000)
        }
    }

    /**
     * The offline listener only listens for these phrases: each wake word alone, and each
     * wake word followed by a common command ("buddy next song"). Those run instantly,
     * without a beep and without internet.
     */
    private fun buildGrammar(): String {
        val arr = JSONArray()
        for (w in Prefs.wakeWords(this)) {
            arr.put(w)
            for (c in LocalRules.QUICK_PHRASES) arr.put("$w $c")
        }
        arr.put("[unk]")
        return arr.toString()
    }

    /** Copies the bundled model from assets to storage once, then loads it. */
    private fun loadModel() {
        if (modelLoading) return
        modelLoading = true
        updateNotif("Preparing wake word…")
        StorageService.unpack(this, "model-en-in", "model",
            { m ->
                model = m
                modelLoading = false
                startWakeWord()
            },
            { e ->
                modelLoading = false
                Log.e(TAG, "Model unpack failed", e)
                updateNotif("Wake word model error: ${e.message}")
            })
    }

    private fun stopWakeWord() {
        wakeService?.let {
            try { it.stop(); it.shutdown() } catch (_: Exception) {}
        }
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
        /** True once this utterance was already handled from a partial result. */
        private var firedEarly = false
        /** Last partial command seen; we act when the same one shows up twice in a row (~0.1 s). */
        private var lastPartial = ""

        // Fire as soon as the partial text is a complete, unambiguous command
        // ("hey buddy volume up" → acts on "up", no waiting for silence).
        override fun onPartialResult(hypothesis: String?) {
            if (hypothesis == null || busy || firedEarly) return
            val raw = try { JSONObject(hypothesis).optString("partial") } catch (_: Exception) { return }
            val (_, rest) = splitWake(cleanVosk(raw)) ?: return
            if (rest.isEmpty() || !LocalRules.isUnambiguous(rest)) { lastPartial = ""; return }
            if (rest != lastPartial) { lastPartial = rest; return } // wait for it to be stable
            val plan = LocalRules.quick(rest) ?: return
            firedEarly = true
            lastPartial = ""
            main.post { runInstant(rest, plan) }
        }
        override fun onResult(hypothesis: String?) = final(hypothesis)
        override fun onFinalResult(hypothesis: String?) = final(hypothesis)
        override fun onError(exception: Exception?) {
            Log.w(TAG, "Wake listener error", exception)
            main.postDelayed({ startWakeWord() }, 1000)
        }
        override fun onTimeout() { main.post { startWakeWord() } }

        // End of an utterance: wake word alone → beep and listen; wake + command → run it.
        private fun final(json: String?) {
            lastPartial = ""
            if (firedEarly) { firedEarly = false; return }
            if (json == null || busy) return
            val raw = try { JSONObject(json).optString("text") } catch (_: Exception) { return }
            val heard = cleanVosk(raw)
            if (heard.isBlank()) return
            val (_, rest) = splitWake(heard) ?: return
            val quick = if (rest.isNotEmpty()) LocalRules.quick(rest) else null
            main.post {
                if (quick != null) runInstant(rest, quick) else onWake()
            }
        }
    }

    /** "buddy next song" etc.: no beep, no internet, no mic hand-over. */
    private fun runInstant(spoken: String, plan: Plan) {
        if (busy) return
        busy = true
        scope.launch {
            val result = executor.run(plan.actions)
            updateNotif("\"$spoken\" → $result [instant]")
            busy = false
        }
    }

    // ---------- one request cycle ----------

    private fun onWake() {
        if (busy) return
        busy = true
        stopWakeWord() // frees the mic for Google speech-to-text
        requestFocus() // pauses music so the mic hears you
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        } catch (_: Exception) {}
        if (isOnline()) {
            updateNotif("Listening…")
            main.postDelayed({ startRecognizer() }, 220)
        } else {
            updateNotif("Listening (offline)…")
            main.postDelayed({ startOfflineCommand() }, 220)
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

    // ---------- offline command (no internet): Vosk listens for the known commands ----------

    private var commandService: SpeechService? = null

    private fun startOfflineCommand() {
        val m = model
        if (m == null) { updateNotif("Offline engine not ready"); finishCycle(keepNotif = true); return }
        try {
            val grammar = JSONArray().apply {
                LocalRules.QUICK_PHRASES.forEach { put(it) }
                put("[unk]")
            }.toString()
            val rec = Recognizer(m, 16000.0f, grammar)
            commandService = SpeechService(rec, 16000.0f).also {
                it.startListening(offlineCommandListener, 6000)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Offline command failed", e)
            updateNotif("Offline listening error: ${e.message}")
            finishCycle(keepNotif = true)
        }
    }

    private fun stopOfflineCommand() {
        commandService?.let { try { it.stop(); it.shutdown() } catch (_: Exception) {} }
        commandService = null
    }

    private val offlineCommandListener = object : org.vosk.android.RecognitionListener {
        override fun onPartialResult(hypothesis: String?) {
            val raw = try { JSONObject(hypothesis ?: return).optString("partial") } catch (_: Exception) { return }
            val heard = cleanVosk(raw)
            if (heard.isNotEmpty() && LocalRules.isUnambiguous(heard)) main.post { endOffline(heard) }
        }
        override fun onResult(hypothesis: String?) = check(hypothesis)
        override fun onFinalResult(hypothesis: String?) = check(hypothesis)
        override fun onError(exception: Exception?) { main.post { endOffline(null) } }
        override fun onTimeout() { main.post { endOffline(null) } }

        private fun check(json: String?) {
            val raw = try { JSONObject(json ?: return).optString("text") } catch (_: Exception) { return }
            val heard = raw.replace("[unk]", " ").trim().replace(Regex("\\s+"), " ")
            if (heard.isEmpty()) return // keep listening until the timeout
            main.post { endOffline(heard) }
        }
    }

    private fun endOffline(heard: String?) {
        if (commandService == null) return
        stopOfflineCommand()
        val plan = heard?.let { LocalRules.quick(it) }
        if (heard == null || plan == null) {
            updateNotif("Offline: didn't catch that. Try \"next song\", \"volume up\", \"pause\".")
            finishCycle(keepNotif = true)
            return
        }
        abandonFocus()
        scope.launch {
            delay(400)
            val result = executor.run(plan.actions)
            updateNotif("\"$heard\" → $result [offline]")
            finishCycle(keepNotif = true)
        }
    }

    private var recognizerAttempt = 0

    /** Set when a partial result was already acted on, so the final result is ignored. */
    private var handledPartial = false

    private fun startRecognizer() {
        handledPartial = false
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speak("Speech recognition not available")
            finishCycle(); return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    if (handledPartial) return
                    val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    // Prefer an alternative that is a known quick command ("next song" over "next son")
                    val text = all.firstOrNull { LocalRules.quick(it) != null } ?: all.firstOrNull()
                    recognizerAttempt = 0
                    handleText(text)
                }
                override fun onError(error: Int) {
                    if (handledPartial) return
                    Log.w(TAG, "Speech error $error")
                    // The mic may still be held by the wake-word listener for a moment: retry once.
                    val retryable = error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT
                    if (retryable && recognizerAttempt == 0) {
                        recognizerAttempt = 1
                        recognizer?.destroy(); recognizer = null
                        main.postDelayed({ startRecognizer() }, 600)
                        return
                    }
                    recognizerAttempt = 0
                    if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_SERVER) {
                        // Internet dropped: ask again and listen offline instead.
                        recognizer?.destroy(); recognizer = null
                        updateNotif("No internet — say the command again (offline)…")
                        beep()
                        main.postDelayed({ startOfflineCommand() }, 350)
                        return
                    }
                    updateNotif("Didn't catch that (${speechError(error)}). Say the wake word again.")
                    finishCycle(keepNotif = true)
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {
                    if (handledPartial) return
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.lowercase()?.trim() ?: return
                    if (!LocalRules.isUnambiguous(text)) return
                    handledPartial = true
                    try { recognizer?.cancel() } catch (_: Exception) {}
                    handleText(text)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language(this@VoiceService))
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            })
        }
    }

    private fun handleText(text: String?) {
        if (text.isNullOrBlank()) { finishCycle(); return }
        updateNotif("Heard: $text")
        scope.launch {
            val plan = withContext(Dispatchers.IO) {
                brain.understand(
                    text,
                    AssistantAccessibilityService.instance?.visibleTexts().orEmpty(),
                    executor.installedAppNames()
                )
            }
            // Give the mic/focus back first and let the music app resume, otherwise a
            // "pause" sent now gets undone a moment later when the app resumes by itself.
            abandonFocus()
            delay(400)
            val result = executor.run(plan.actions)
            updateNotif("\"$text\" → $result [${plan.source}]")
            if (plan.reply.isNotBlank() && Prefs.spokenReplies(this@VoiceService)) speak(plan.reply)
            finishCycle(keepNotif = true)
        }
    }

    private fun speechError(code: Int) = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech heard"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "no internet"
        SpeechRecognizer.ERROR_AUDIO -> "mic busy / audio error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "mic permission"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        SpeechRecognizer.ERROR_CLIENT -> "client error"
        SpeechRecognizer.ERROR_SERVER -> "Google server error"
        else -> "error $code"
    }

    private fun finishCycle(keepNotif: Boolean = false) {
        keepResultInNotif = keepNotif
        recognizer?.destroy()
        recognizer = null
        abandonFocus()
        busy = false
        main.postDelayed({ startWakeWord() }, 200)
    }

    // ---------- audio helpers ----------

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

    // ---------- notification ----------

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
