# Car Voice — hands-free assistant for your Android head unit

Wake word → speak in Tamil / English / Tanglish → it plays Spotify, YouTube, YouTube Music,
opens apps, starts Maps navigation, controls volume, and taps things on screen for you.

## How it works

```
"Jarvis" (offline wake word, Porcupine)
   → beep, music pauses
   → Google speech-to-text (ta-IN)
   → short commands handled instantly on-device (next, pause, volume…)
     everything else → Gemini API (free tier) → JSON actions
     (Claude API is an optional backup if you add a key)
   → actions run: Spotify/YT Music "play from search" intent, YouTube search + auto-tap
     first video, media keys, volume, Maps, open app, tap text on screen, back/home/scroll
   → back to listening for the wake word
```

## One-time setup (the only time you touch the screen)

1. **Keys**
   - Picovoice AccessKey (free): https://console.picovoice.ai
   - Gemini API key (free, no card): https://aistudio.google.com → sign in with your Google
     account → Get API key → copy. Without it, only basic offline commands work.
   - Claude API key (optional backup, paid): https://console.anthropic.com
2. **Optional "Hey Mahi" wake word**: in Picovoice Console → Porcupine → type the phrase →
   platform *Android* → download the `.ppn` → rename to `keyword.ppn` → put it in
   `app/src/main/assets/`. Without it the wake word is **"Jarvis"**.
3. Open the folder in **Android Studio** → let Gradle sync → Build → Build APK.
4. Install on the head unit (USB cable with ADB, or copy the APK on a pen drive and install;
   allow "Install unknown apps").
5. Open **Car Voice** → paste keys → choose default music app → **Save & start listening** →
   allow microphone.
6. Tap **Turn on Accessibility** → enable **Car Voice**. This lets it tap buttons, and makes it
   start automatically every time the car turns on.
7. Head unit settings: put Car Voice in the auto-start / "don't kill" / battery whitelist
   (Chinese head units often kill background apps).
8. Settings → System → Languages → Text-to-speech → Google → install the **Tamil** voice
   (for spoken replies).
9. Make sure the **Google** app (speech services) is installed and updated — Android's
   speech recognizer comes from it.

## Things you can say

| You say | What happens |
|---|---|
| Jarvis… "Spotify-ல தமிழ் ரொமான்டிக் சாங்ஸ் போடு" | Spotify searches and plays |
| "YouTube-ல Magale song போடு" | YouTube search → first video plays |
| "ஏ.ஆர். ரஹ்மான் night songs" | Default music app plays it |
| "அடுத்த பாட்டு" / "next" | Next track (instant, offline) |
| "நிறுத்து" / "pause", "தொடர்" | Pause / resume |
| "சத்தம் கூட்டு" / "volume down" | Volume |
| "Chennai airport-க்கு route போடு" | Google Maps navigation |
| "WhatsApp திற" | Opens the app |
| "Polimer News live-ஐ open பண்ணு" | Taps that item on the current screen |
| "Skip ad" / "back போ" / "home" / "scroll down" | Screen control |

## Tuning

- Wake word misses with loud music → raise `setSensitivity(0.6f)` in `VoiceService.kt` (max 1.0).
  An external USB/3.5mm mic near the driver helps a lot.
- YouTube auto-tap looks for result cards whose description contains "play video"
  (English YouTube UI). If YouTube changes its layout, adjust
  `clickYouTubeFirstResult()` in `AssistantAccessibilityService.kt`.
- Model: leave the setup field blank to use `gemini-2.5-flash` (free tier). Type another
  Gemini model name there if Google changes which models are free; check AI Studio for limits.
- Free-tier Gemini requests may be used by Google to improve its models.

## Notes

- Keys are stored in the app's private storage on the head unit — fine for your own car,
  don't ship this build to clients as is.
- Needs internet (hotspot) for speech-to-text and Claude; basic commands work without Claude.
- Keep videos to audio while driving — YouTube Premium background play works with the screen off.
