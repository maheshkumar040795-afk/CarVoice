package com.mahi.carvoice

/** Whether VoiceService is alive in this process (so we don't relaunch the setup screen). */
object VoiceServiceState {
    @Volatile var running = false
}
