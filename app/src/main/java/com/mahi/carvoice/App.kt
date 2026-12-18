package com.mahi.carvoice

import android.app.Application
import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves the reason for any crash so the setup screen can show it (no computer/ADB needed). */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.migrate(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val time = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US).format(Date())
                val trace = e.stackTraceToString().lines().take(14).joinToString("\n")
                crashFile(this).writeText("$time  (${thread.name})\n$trace")
            } catch (_: Exception) {}
            previous?.uncaughtException(thread, e)
        }
    }

    companion object {
        fun crashFile(c: Context) = File(c.filesDir, "last_crash.txt")
        fun lastCrash(c: Context): String? = crashFile(c).takeIf { it.exists() }?.readText()
        fun clearCrash(c: Context) { crashFile(c).delete() }
    }
}
