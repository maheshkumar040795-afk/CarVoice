package com.mahi.carvoice

import android.service.notification.NotificationListenerService

/**
 * Empty notification listener. Having "Notification access" turned on for this service is what
 * lets Car Voice see the playing app (Spotify, YouTube…) and control it directly:
 * pause / play / next / previous, without going through head-unit media keys.
 */
class MediaListenerService : NotificationListenerService()
