package io.github.korenkrita.simulsub

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.ComponentName
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.session.MediaSessionManager
import android.os.Build
import android.util.Log

/**
 * Observes Android media sessions. It does not capture audio and does not grant capture permission;
 * it only reports playback identity/state to the already-authorized CaptionService.
 */
class MediaSessionListenerService : NotificationListenerService() {
    private val callbacks = mutableMapOf<MediaSession.Token, MediaController.Callback>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        publishActiveSessions()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        publishActiveSessions()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        publishActiveSessions()
    }

    private fun publishActiveSessions() {
        val manager = getSystemService(MediaSessionManager::class.java) ?: return
        val controllers = try {
            manager.getActiveSessions(ComponentName(this, MediaSessionListenerService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot inspect active media sessions; notification access may be disabled", t)
            return
        }
        controllers.forEach(::observe)
        val active = controllers.mapNotNull(::snapshot)
            .filter { it.state == PlaybackState.STATE_PLAYING }
            .filterNot { it.packageName == packageName }
            .maxByOrNull { it.updatedAt }
        if (active != null) send(active)
        else sendStopped()
    }

    private fun observe(controller: MediaController) {
        val token = controller.sessionToken
        if (callbacks.containsKey(token)) return
        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) { publishActiveSessions() }
            override fun onMetadataChanged(metadata: MediaMetadata?) { publishActiveSessions() }
            override fun onSessionDestroyed() {
                callbacks.remove(token)?.let { runCatching { controller.unregisterCallback(it) } }
                publishActiveSessions()
            }
        }
        callbacks[token] = callback
        runCatching { controller.registerCallback(callback) }
    }

    override fun onListenerDisconnected() {
        callbacks.clear()
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        callbacks.clear()
        super.onDestroy()
    }

    private fun snapshot(controller: MediaController): MediaSnapshot? {
        val metadata = controller.metadata
        val state = controller.playbackState?.state ?: PlaybackState.STATE_NONE
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val identityPart = mediaId.ifBlank { title }
        if (identityPart.isBlank()) return null
        return MediaSnapshot(
            packageName = controller.packageName,
            mediaId = identityPart,
            title = title,
            state = state,
            updatedAt = controller.playbackState?.lastPositionUpdateTime ?: 0L
        )
    }

    private fun send(item: MediaSnapshot) {
        if (!CaptionService.running) return
        val intent = Intent(this, CaptionService::class.java).setAction(CaptionService.ACTION_MEDIA_SESSION)
            .putExtra(CaptionService.EXTRA_MEDIA_PACKAGE, item.packageName)
            .putExtra(CaptionService.EXTRA_MEDIA_ID, item.mediaId)
            .putExtra(CaptionService.EXTRA_MEDIA_TITLE, item.title)
            .putExtra(CaptionService.EXTRA_MEDIA_PLAYING, true)
        runCatching { startService(intent) }.onFailure { Log.w(TAG, "Cannot deliver media session event", it) }
    }

    private fun sendStopped() {
        if (!CaptionService.running) return
        runCatching {
            startService(Intent(this, CaptionService::class.java).setAction(CaptionService.ACTION_MEDIA_SESSION)
                .putExtra(CaptionService.EXTRA_MEDIA_PLAYING, false))
        }.onFailure { Log.w(TAG, "Cannot deliver stopped media session event", it) }
    }

    private data class MediaSnapshot(
        val packageName: String, val mediaId: String, val title: String,
        val state: Int, val updatedAt: Long
    )

    companion object {
        private const val TAG = "SimulSubMediaSession"
        @Volatile private var instance: MediaSessionListenerService? = null
        fun refreshIfConnected() { instance?.publishActiveSessions() }
    }
}
