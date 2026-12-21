package com.mahi.carvoice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat

/** One-time setup screen. After setup the driver never needs to touch it again. */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val wake = findViewById<EditText>(R.id.wakeWords)
        val wifi = findViewById<EditText>(R.id.wifiNames)
        val gemini = findViewById<EditText>(R.id.geminiKey)
        val claude = findViewById<EditText>(R.id.claudeKey)
        val model = findViewById<EditText>(R.id.model)
        val lang = findViewById<EditText>(R.id.lang)
        val music = findViewById<RadioGroup>(R.id.musicGroup)
        val speak = findViewById<CheckBox>(R.id.speak)

        wake.setText(Prefs.wakeWordsRaw(this))
        wifi.setText(Prefs.wifiNamesRaw(this))
        gemini.setText(Prefs.geminiKey(this))
        claude.setText(Prefs.claudeKey(this))
        model.setText(Prefs.modelOverride(this))
        lang.setText(Prefs.language(this))
        speak.isChecked = Prefs.spokenReplies(this)
        music.check(
            when (Prefs.musicApp(this)) {
                "youtube_music" -> R.id.rbYtMusic
                "youtube" -> R.id.rbYoutube
                else -> R.id.rbSpotify
            }
        )

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val app = when (music.checkedRadioButtonId) {
                R.id.rbYtMusic -> "youtube_music"
                R.id.rbYoutube -> "youtube"
                else -> "spotify"
            }
            App.clearCrash(this)
            Prefs.setWifiNames(this, wifi.text.toString())
            Prefs.save(
                this, wake.text.toString(), gemini.text.toString(), claude.text.toString(),
                model.text.toString(),
                lang.text.toString(), app, speak.isChecked
            )
            // Restart so a new wake-word key takes effect
            stopService(Intent(this, VoiceService::class.java))
            ensurePermissionsThenStart()
        }
        findViewById<Button>(R.id.btnAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnNotif).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.btnTest).setOnClickListener {
            if (hasMic()) VoiceService.start(this, VoiceService.ACTION_LISTEN_NOW)
            else ensurePermissionsThenStart()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, VoiceService::class.java))
            updateStatus()
        }

        handleAutostart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutostart(intent)
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    /** Called by the accessibility service at boot: start listening, then get out of the way. */
    private fun handleAutostart(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_AUTOSTART, false) != true) return
        if (hasMic()) {
            VoiceService.start(this)
            moveTaskToBack(true)
        }
    }

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsThenStart() {
        val need = mutableListOf<String>()
        if (!hasMic()) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isEmpty()) startVoice() else requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasMic()) startVoice()
        else Toast.makeText(this, "Microphone permission is needed", Toast.LENGTH_LONG).show()
    }

    private fun startVoice() {
        VoiceService.start(this)
        Toast.makeText(this, "Listening for wake word", Toast.LENGTH_SHORT).show()
        updateStatus()
    }

    private fun updateStatus() {
        fun mark(ok: Boolean) = if (ok) "✅" else "❌"
        findViewById<TextView>(R.id.status).text = buildString {
            appendLine("${mark(hasMic())} Microphone permission")
            appendLine("${mark(AssistantAccessibilityService.instance != null)} Accessibility on")
            appendLine("${mark(NotificationManagerCompat.getEnabledListenerPackages(this@MainActivity).contains(packageName))} Notification access (pause / next)")
            appendLine("🎙 Wake words: ${Prefs.wakeWords(this@MainActivity).joinToString(" / ")}")
            append("${mark(Prefs.geminiKey(this@MainActivity).isNotBlank())} Gemini key (smart commands)")
            App.lastCrash(this@MainActivity)?.let {
                append("\n\n⚠️ LAST CRASH (send a photo of this):\n$it")
            }
            if (Prefs.claudeKey(this@MainActivity).isNotBlank()) append("\n✅ Claude backup key")
        }
    }
}
