package io.github.korenkrita.simulsub

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import io.github.korenkrita.simulsub.domain.MediaKey

/**
 * Resolves ordinary video/audio playback to media identities and observes metadata changes inside
 * an existing controller, not only additions/removals from the active-session list.
 */
class MediaSessionIdentityMonitor(
    context: Context,
    private val onIdentityChanged: (MediaKey?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val listenerComponent = ComponentName(appContext, MediaSessionAccessService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val callbacks = mutableMapOf<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var lastKey: MediaKey? = null
    private var started = false

    private val poll = object : Runnable {
        override fun run() {
            if (!started) return
            refresh()
            handler.postDelayed(this, IDENTITY_POLL_INTERVAL_MS)
        }
    }

    private val callback = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        update(controllers.orEmpty())
    }

    fun start() {
        if (started) return
        started = true
        try {
            manager.addOnActiveSessionsChangedListener(callback, listenerComponent, handler)
            refresh()
            handler.removeCallbacks(poll)
            handler.postDelayed(poll, IDENTITY_POLL_INTERVAL_MS)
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
        observeControllers(controllers)
        val candidate = controllers.firstOrNull { controller ->
            val state = controller.playbackState?.state
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_CONNECTING
        } ?: controllers.firstOrNull { controller ->
            controller.playbackState?.state == PlaybackState.STATE_PAUSED
        }
        val next = candidate?.let(::mediaKey)
        if (next != lastKey) {
            lastKey = next
            onIdentityChanged(next)
        }
    }

    private fun observeControllers(controllers: List<MediaController>) {
        val activeTokens = controllers.map { it.sessionToken }.toSet()
        callbacks.keys.filterNot { it in activeTokens }.toList().forEach { token ->
            callbacks.remove(token)?.let { (controller, observer) ->
                runCatching { controller.unregisterCallback(observer) }
            }
        }
        controllers.forEach { controller ->
            val token = controller.sessionToken
            if (callbacks.containsKey(token)) return@forEach
            val observer = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) { refresh() }
                override fun onMetadataChanged(metadata: MediaMetadata?) { refresh() }
                override fun onSessionDestroyed() {
                    callbacks.remove(token)?.let { (owner, registered) ->
                        runCatching { owner.unregisterCallback(registered) }
                    }
                    refresh()
                }
            }
            callbacks[token] = controller to observer
            runCatching { controller.registerCallback(observer, handler) }
        }
    }

    private fun mediaKey(controller: MediaController): MediaKey {
        val metadata = controller.metadata
        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
        val displayTitle = metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
        // Some video apps keep one mediaId/session token while replacing the playing item.
        // Include visible title metadata so a changed video can create a fresh subtitle epoch.
        val identity = listOfNotNull(mediaId, title, displayTitle, artist, album)
            .joinToString("|").ifBlank { controller.sessionToken.hashCode().toString() }
        return MediaKey("${controller.packageName}:$identity")
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(poll)
        runCatching { manager.removeOnActiveSessionsChangedListener(callback) }
        callbacks.values.forEach { (controller, observer) ->
            runCatching { controller.unregisterCallback(observer) }
        }
        callbacks.clear()
        if (lastKey != null) {
            lastKey = null
            onIdentityChanged(null)
        }
    }

    companion object {
        private const val IDENTITY_POLL_INTERVAL_MS = 1_500L
    }
}
