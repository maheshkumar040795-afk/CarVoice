package com.mahi.carvoice

import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineException
import ai.picovoice.porcupine.PorcupineManager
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Always-on listener:
 *   wake word (Porcupine, offline) → beep → speech-to-text → CommandBrain → ActionExecutor → back to wake word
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var audio: AudioManager
    private lateinit var brain: CommandBrain
    private lateinit var executor: ActionExecutor
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private var porcupine: PorcupineManager? = null
    private var recognizer: SpeechRecognizer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var busy = false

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
        goForeground("Starting…")
        startWakeWord()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (busy) "Listening…" else wakeHint())
        if (intent?.action == ACTION_LISTEN_NOW) main.post { onWake() }
        return START_STICKY
    }

    override fun onDestroy() {
        try { porcupine?.stop(); porcupine?.delete() } catch (_: Exception) {}
        porcupine = null
        recognizer?.destroy()
        abandonFocus()
        tts.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    // ---------- wake word ----------

    private fun startWakeWord() {
        val key = Prefs.picovoiceKey(this)
        if (key.isBlank()) {
            updateNotif("Picovoice key missing — open Car Voice")
            return
        }
        try {
            if (porcupine == null) {
                val b = PorcupineManager.Builder().setAccessKey(key).setSensitivity(0.6f)
                if (hasAsset("keyword.ppn")) b.setKeywordPath("keyword.ppn")
                else b.setKeyword(Porcupine.BuiltInKeyword.JARVIS)
                porcupine = b.build(applicationContext) { _ -> main.post { onWake() } }
            }
            porcupine?.start()
            updateNotif(wakeHint())
        } catch (e: PorcupineException) {
            Log.e(TAG, "Porcupine failed", e)
            updateNotif("Wake word error: ${e.message}")
        }
    }

    private fun wakeHint() =
        if (hasAsset("keyword.ppn")) "Say your wake word" else "Say \"Jarvis\""

    private fun hasAsset(name: String) = try {
        assets.open(name).close(); true
    } catch (_: Exception) { false }

    // ---------- one request cycle ----------

    private fun onWake() {
        if (busy) return
        busy = true
        try { porcupine?.stop() } catch (_: Exception) {}
        requestFocus() // pauses music so the mic hears you
        try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80).startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        } catch (_: Exception) {}
        updateNotif("Listening…")
        main.postDelayed({ startRecognizer() }, 350)
    }

    private fun startRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speak("Speech recognition not available")
            finishCycle(); return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    handleText(text)
                }
                override fun onError(error: Int) {
                    Log.w(TAG, "Speech error $error")
                    finishCycle()
                }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language(this@VoiceService))
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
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
            abandonFocus() // let music apps take over again
            executor.run(plan.actions)
            if (plan.reply.isNotBlank() && Prefs.spokenReplies(this@VoiceService)) speak(plan.reply)
            finishCycle()
        }
    }

    private fun finishCycle() {
        recognizer?.destroy()
        recognizer = null
        abandonFocus()
        busy = false
        main.postDelayed({ startWakeWord() }, 400)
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
