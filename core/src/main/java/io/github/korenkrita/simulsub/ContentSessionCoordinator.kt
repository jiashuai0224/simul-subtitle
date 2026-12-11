package io.github.korenkrita.simulsub

/**
 * Shared lifecycle rules for every content source that can feed the caption pipeline.
 *
 * A source adapter (TikTok Hook, manual video control, or automatic media-session watcher)
 * identifies the content. The coordinator decides whether it is the same content or a new
 * session. It deliberately does not infer video identity from audio silence.
 */
enum class ContentMode {
    NONE,
    LIVE,
    VIDEO_MANUAL,
    VIDEO_AUTO
}

data class ContentIdentity(
    val packageName: String,
    val mediaId: String? = null,
    val sessionToken: String? = null
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
    }
}

data class ContentSessionState(
    val generation: Long,
    val mode: ContentMode,
    val identity: ContentIdentity?
) {
    val active: Boolean get() = mode != ContentMode.NONE
}

data class ContentSessionTransition(
    val previous: ContentSessionState,
    val current: ContentSessionState
)

/**
 * Thread-safe source-independent session coordinator.
 *
 * - Same mode + same identity is the same content (pause/resume does not reset it).
 * - A changed identity, changed mode, or explicit forceNew starts a clean generation.
 * - Leaving a source invalidates its generation immediately.
 *
 * Callers must tag asynchronous ASR/translation callbacks with [ContentSessionState.generation]
 * and apply them only while [isCurrent] remains true.
 */
class ContentSessionCoordinator {
    @Volatile
    private var state = ContentSessionState(0L, ContentMode.NONE, null)

    fun current(): ContentSessionState = state

    @Synchronized
    fun activate(
        mode: ContentMode,
        identity: ContentIdentity,
        forceNew: Boolean = false
    ): ContentSessionTransition? {
        require(mode != ContentMode.NONE) { "NONE cannot be activated" }
        val before = state
        if (!forceNew && before.mode == mode && before.identity == identity) return null
        val after = ContentSessionState(before.generation + 1L, mode, identity)
        state = after
        return ContentSessionTransition(before, after)
    }

    @Synchronized
    fun deactivate(expectedMode: ContentMode? = null): ContentSessionTransition? {
        val before = state
        if (!before.active || (expectedMode != null && before.mode != expectedMode)) return null
        val after = ContentSessionState(before.generation + 1L, ContentMode.NONE, null)
        state = after
        return ContentSessionTransition(before, after)
    }

    fun isCurrent(generation: Long): Boolean = state.generation == generation && state.active
}
