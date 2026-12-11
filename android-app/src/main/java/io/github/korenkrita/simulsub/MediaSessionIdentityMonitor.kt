package io.github.korenkrita.simulsub

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import io.github.korenkrita.simulsub.domain.MediaKey

/**
 * Resolves ordinary video/audio playback to stable media identities.
 * LIVE integrations can feed the same MediaKey contract through the hook adapter.
 */
class MediaSessionIdentityMonitor(
    context: Context,
    private val onIdentityChanged: (MediaKey?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val listenerComponent = ComponentName(appContext, MediaSessionAccessService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var lastKey: MediaKey? = null
    private var started = false

    private val callback = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        update(controllers.orEmpty())
    }

    fun start() {
        if (started) return
        started = true
        try {
            manager.addOnActiveSessionsChangedListener(callback, listenerComponent, handler)
            update(manager.getActiveSessions(listenerComponent))
        } catch (t: SecurityException) {
            started = false
            onIdentityChanged(null)
            throw t
        }
    }

    fun refresh(force: Boolean = false) {
        if (!started) return
        if (force) lastKey = null
        runCatching { update(manager.getActiveSessions(listenerComponent)) }
    }

    private fun update(controllers: List<MediaController>) {
        val candidate = controllers.firstOrNull { controller ->
            val state = controller.playbackState?.state
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING
        } ?: controllers.firstOrNull { controller ->
            val state = controller.playbackState?.state
            state == PlaybackState.STATE_PAUSED
        }
        val next = candidate?.let(::mediaKey)
        if (next != lastKey) {
            lastKey = next
            onIdentityChanged(next)
        }
    }

    private fun mediaKey(controller: MediaController): MediaKey {
        val metadata = controller.metadata
        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
        val identity = mediaId ?: listOfNotNull(title, artist).joinToString("|").ifBlank {
            controller.sessionToken.hashCode().toString()
        }
        return MediaKey("${controller.packageName}:$identity")
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { manager.removeOnActiveSessionsChangedListener(callback) }
        if (lastKey != null) {
            lastKey = null
            onIdentityChanged(null)
        }
    }
}
