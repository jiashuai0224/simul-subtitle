package io.github.korenkrita.simulsub

import android.service.notification.NotificationListenerService

/** Grants MediaSessionManager access after the user enables notification-listener access. */
class MediaSessionAccessService : NotificationListenerService()
