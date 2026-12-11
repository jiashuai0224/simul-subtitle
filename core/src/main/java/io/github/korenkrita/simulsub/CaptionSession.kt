package io.github.korenkrita.simulsub

import io.github.korenkrita.simulsub.ServiceStatus.jevShown
import io.github.korenkrita.simulsub.ServiceStatus.light
import io.github.korenkrita.simulsub.ServiceStatus.reason
import io.github.korenkrita.simulsub.ServiceStatus.serviceWarning
import java.io.File

/** The settings a session reads; the app's and the desktop's Prefs. */
interface SessionPrefs {
    val jevOn: Boolean
    val jevCheck: Boolean
    val keepLogs: Boolean
    /** the finished sentences are kept as plain text ([Transcript]) */
    val keepTranscript: Boolean
    val keepSentences: Int
    val keepChars: Int
    val finalOnly: Boolean
    val showJa: Boolean
    val showStats: Boolean
    val scene: Scene
    val sourceLang: Lang?
    val targetLang: Target
    val dedupeJoin: Boolean
    val contextOn: Boolean
    val contextSentences: Int
    val jevProvider: JevProvider
    fun jevKey(p: JevProvider): String?
    /** the saved [JevProvider.CUSTOM] service and its key ("" = none), read together; null before one is saved */
    fun jevCustomService(): Pair<JevCustom, String>?
    fun byokService(): ByokService?
    fun byokVariant(url: String, model: String): String?
    fun setByokVariant(url: String, model: String, name: String?)
}

/** The speech models a session runs on, released by its session thread when it ends. */
interface LiveAsr : AutoCloseable {
    interface Listener {
        fun onInterim(text: String)
        fun onFinal(text: String)
        /** Direct source/target transcript pair from a speech-to-speech translation model. */
        fun onTranslated(original: String, translated: String, isFinal: Boolean) {}
        /** The live model discarded an unconfirmed partial turn after transport/session interruption. */
        fun onStreamReset() {}
        fun onTurnComplete()
        fun onStatus(message: String)
        fun onError(message: String)
    }
    fun start()
    fun sendAudio(frame: FloatArray)
    /** Flush the visible interim hypothesis before a normal stop; fatal fallback uses [close] directly. */
    fun finish() { close() }
    override fun close()
}

interface SpeechModels {
    val asr: Asr
    /** Whether this platform has a usable local recognizer when Gemini is unavailable. */
    val supportsLocalAsrFallback: Boolean get() = true
    /** Silero VAD: the probability that [frame] is speech */
    fun vadProb(frame: FloatArray): Float
    /** Optional cloud streaming ASR; Android requires this provider and has no local transcription fallback. */
    fun createLiveAsr(listener: LiveAsr.Listener): LiveAsr? = null
    fun release()
}

/** System audio, 16 kHz mono, opened, read and closed by the session thread. */
interface AudioSource {
    /**
     * Fills [frame] (blocking). @return when its last sample was captured (ms, [monoMs]'s clock), or -1 once the
     * audio ended: [cancel], or the source ending by itself ([endReason])
     */
    fun read(frame: FloatArray): Long
    /** the last [read] gave the read time, not the capture time */
    val estimated: Boolean
    /**
     * After the audio ended by itself, or was ended because a worker failed: why, for the user (shown in the first
     * case only), and its end in the log; null when it ended without a reason to show
     */
    fun endReason(): String?
    /** Session thread, after the last read. */
    fun close()
    /** Any thread: the session stops; a [read] in progress returns -1 soon. */
    fun cancel()
}

/** One caption line on screen. */
class CaptionLine(val zh: String, val ja: String?, val isFinal: Boolean, /** the sentence (segment id); -1 = none */ val id: Long = -1)

/** What the platform does for a [CaptionSession]. */
interface SessionHost {
    val prefs: SessionPrefs
    /** runs [r] on the UI thread */
    fun post(r: () -> Unit)
    /** runs [r] on the UI thread after [ms]; closing the result cancels it */
    fun postDelayed(r: () -> Unit, ms: Long): AutoCloseable
    /** the clock service pauses (429) are measured on: on the phone it counts deep sleep, unlike [monoMs] */
    fun clock(): Long
    fun logInfo(m: String)
    fun logWarn(m: String, e: Throwable? = null)
    /** where session logs are kept (SessionLog.dir) */
    val logRoot: File
    val appVersion: String
    /** what the session log's session_start says about this device (and its proxy for [byokUrl]) */
    fun deviceInfo(byokUrl: String?): Map<String, Any?>
    /** "手机" / "电脑", in "⚠ 手机忙不过来" */
    val deviceWord: String
    /** how the user ends captions: "点字幕再点 ✕ 结束" / "点 ✕ 结束" */
    val endHint: String
    /** Session thread: loads the models (slow). */
    fun loadModels(asrThreads: Int): SpeechModels
    /** Session thread: starts the system audio; throws with a message for the user when it cannot. */
    fun openAudio(log: SessionLog?): AudioSource
    /** UI thread: what the caption window shows now. */
    fun show(lines: List<CaptionLine>, diag: String?, mtLight: ServiceStatus.Light, jevLight: ServiceStatus.Light,
             mtReason: String?, jevReason: String?)
    /** The session ended by itself and its captions and message stay until the user ends them. Any thread. */
    fun ended()
    /** The session ended by itself with nothing left to show: close it as the user would. UI thread. */
    fun finished()
}

/**
 * One captioning session, on the phone and the desktop: system audio ([SessionHost.openAudio]) → Silero VAD →
 * [Segmenter] → [Pipeline] → the caption window ([SessionHost.show]).
 * Everything heavy happens on its own threads; the UI thread only renders.
 * Start with [start], end with [stop]; settings changes come in through [prefChanged].
 */
class CaptionSession(private val host: SessionHost) {
    private val main = host

    /**
     * One "session" thread owns every native object (VAD, ASR, MT) and the audio source from creation to release:
     * load → capture loop → stop pipeline → wait for its workers → release. [stop] only flips [stopping]
     * and cancels the audio, so nothing is ever freed while another thread is still inside it.
     */
    @Volatile private var stopping = false
    /** Room switches discard all queued/in-flight translations instead of draining old-room captions. */
    @Volatile private var discardPendingOnStop = false
    /** Guards [pipeline] so stop never races the session thread's release. */
    private val cancelLock = Any()
    private var pipeline: Pipeline? = null
    /** A BYOK first-use probe in progress (at start or after "保存" while running), so stop can cancel it. */
    private var probing: ByokTranslator? = null
    /** The running session's settings versions and BYOK probe (shares [cancelLock]); null outside a session. */
    @Volatile private var order: SetupOrder<ByokService, ByokTranslator.ThinkingOff?>? = null
    /** The running session's rebuild trigger; null before its pipeline exists and after it ended. */
    @Volatile private var onSetupChange: (() -> Unit)? = null
    /** the audio source, under [cancelLock]: cancelled by stop, also while it is being opened */
    private var audio: AudioSource? = null

    private val prefs = host.prefs
    private val board by lazy { CaptionBoard(prefs.keepSentences, prefs.keepChars) }
    // main thread only
    private val lastUpdateMs = HashMap<Pair<Long, Int>, Long>()
    /** Visible to the main-thread renderer so actual caption display times join the same session log. */
    @Volatile private var activeSessionLog: SessionLog? = null
    @Volatile private var backlog = 0
    @Volatile private var overloaded = false
    /** True only while the session thread is draining after capture ended; stop may cancel that drain. */
    @Volatile private var drainActive = false
    /** a pipeline worker failed: its error stays on screen */
    @Volatile private var failed = false
    /**
     * The Jev client of the setup published last; its pause shows without a new request, and a 429 of its service
     * installed by any client (also one of an earlier session, or after the last result) refreshes. Main thread only.
     */
    private var activeJudge: Judge? = null
        set(j) {
            if (j === field) return
            jevWatch?.close()
            // an activation queued before stop and run after it must not watch again
            jevWatch = if (stopping) null else j?.watch { refresh() }
            field = j
        }
    private var jevWatch: AutoCloseable? = null
    /** Jev's light state now ([jevShown]); main thread only. */
    private fun jevNow(): ServiceCall? = jevShown(jevState, activeJudge?.paused(), activeJudge?.lastLimit(), jevFrom)
    /** shows a pause that just ended as such; scheduled by [refresh] for the pause on screen */
    private val pauseOver: () -> Unit = { refresh() }
    private var pauseTimer: AutoCloseable? = null
    /** the translator in use: the service its probe accepted */
    /** Last real result of the translator / Jev in this session (null: not asked yet); main thread only. */
    private var mtState: ServiceCall? = null
    private var jevState: ServiceCall? = null
    /** Jev is used this session (one of its switches on) and which of them; set before the pipeline starts. */
    @Volatile private var jevEndsOn = false
    @Volatile private var jevCheckOn = false
    /**
     * Oldest setup version whose results count for each light: raised when a published setup uses another
     * translator / Jev service, so a slow request to the old one does not light the new one. Main thread only.
     */
    private var mtFrom = 0
    private var jevFrom = 0
    /** this session has a Jev judge: the segmenter asks it at sentence ends */
    @Volatile private var jevActive = false
    @Volatile private var logWarned = false
    /** the finished sentences as text, when kept; written by the pipeline's thread, closed by the session thread */
    @Volatile private var transcript: Transcript? = null
    @Volatile private var transcriptFailed = false

    @Volatile private var status = "正在准备…"
    /** the session ended by itself (overload, error, capture lost): the window stays with its last message */
    @Volatile var ended = false; private set
    /**
     * Paused by the user: the audio keeps coming and is dropped before the VAD, so the models, the log and the window
     * stay and a resume needs no reload. The sentence being spoken when it pauses is finished as it stands.
     */
    @Volatile var paused = false; private set
    /** how many times it was paused: the capture thread sees a pause even if it is over by its next frame */
    private val pauses = java.util.concurrent.atomic.AtomicInteger()

    /** UI thread. */
    fun setPaused(p: Boolean) {
        if (ended || paused == p) return // an ended session has nothing to pause or resume
        if (p) pauses.incrementAndGet()
        paused = p
        refresh()
    }

    @Volatile private var worker: Thread? = null

    /** UI thread. One CaptionSession is one-shot; a room switch creates a new instance. */
    @Synchronized
    fun start() {
        if (worker != null) return
        refresh()
        val keepLogs = prefs.keepLogs; val keepTranscript = prefs.keepTranscript
        worker = Thread({ session(keepLogs, keepTranscript) }, "jpsub-session").also { it.start() }
    }

    /** Called by the room-reset coordinator off the Android main thread. */
    fun awaitStopped() {
        val thread = worker ?: return
        if (thread !== Thread.currentThread()) thread.join()
    }

    private fun session(keepLogs: Boolean, keepTranscript: Boolean) {
        var models: SpeechModels? = null
        var log: SessionLog? = null
        var keepOverlay = false
        try {
            // Fixed for the whole session (the home screen disables them while running): the two Jev switches.
            // Everything else a sentence is translated with is a [Setup], rebuilt when it changes (below).
            val jevEnds = prefs.jevOn; val jevCheck = prefs.jevCheck
            val wantJev = jevEnds || jevCheck
            // a change from here on is seen by the snapshot below or rebuilt after the start
            val order = SetupOrder<ByokService, ByokTranslator.ThinkingOff?>(cancelLock).also { this.order = it }
            val v0 = order.version()
            val s0 = Snap(prefs, wantJev)
            if (s0.byok == null || s0.byok.model.isEmpty()) {
                setStatus("⚠ LLM API 还没填完整（地址、模型 ID），请到设置「翻译」里填好"); host.logWarn("byok incomplete"); return
            }
            val t0 = monoMs()
            val m = host.loadModels(ASR_THREADS).also { models = it }
            val asr = m.asr
            val t1 = monoMs()
            if (stopping) return
            // warm-up so the first real sentence does not pay page-in / first-run costs (nothing is sent anywhere)
            asr.recognize(FloatArray(16_000))
            val t2 = monoMs()
            host.logInfo("load asr=${t1 - t0}ms warmup=${t2 - t1}ms")
            if (stopping) return
            setStatus("准备好了，开始播放就会出字幕")

            // off by default: a log is written only after the user turned it on in settings
            val sl = if (!keepLogs) null
                else SessionLog(SessionLog.dir(host.logRoot), onFail = { host.logWarn("session log: $it"); logWarned = true; main.post { refresh() } })
            log = sl
            activeSessionLog = sl
            if (keepTranscript) transcript = runCatching { Transcript.open(host.logRoot) }
                .onFailure { host.logWarn("transcript", it); transcriptFailed = true; refresh() }.getOrNull()
            sl?.write(mapOf("ev" to "session_start", "diagnostics_version" to 2, "app" to host.appVersion,
                "jev_requested" to jevEnds, "jev_ends" to jevEnds, "jev_check" to jevCheck, "final_only" to prefs.finalOnly,
                "mt_engine" to "byok_with_google_translate_429_fallback",
                "load_ms" to (t2 - t0)) + host.deviceInfo(s0.byok?.url) + s0.log())

            /**
             * BYOK probes: a URL + model used for the first time is first probed for the switch that turns thinking off
             * (logged like any MT call). At the start the session waits for it; while running it runs on [probeExec] and
             * the service in use keeps translating until it is done, so other changes are not held up behind it.
             * [order] keeps this session's results, also an inconclusive one (no switch stored, used without one), and
             * tells a wanted probe from one a newer save or the end made pointless.
             */
            val probeExec = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "jpsub-probe") }
            /** The BYOK service of the setup published last (session / setup worker thread only). */
            var inUse: ByokService? = null

            /** Runs probe [token] of [t]; false: stopped, closed or overtaken by a newer save (nothing recorded). */
            fun runProbe(t: ByokService, token: Long, system: String, target: Target): Boolean {
                val asking = "第一次用这个模型，正在试怎样关闭思考…"
                val before = status
                val probe = ByokTranslator(t, system, null, maxTokens = mtMaxTokens(target))
                synchronized(cancelLock) {
                    // registered under the lock a newer save or the session end cancels under: neither slips in between
                    if (stopping || !order.current(token)) return false
                    probing = probe
                }
                setStatus(asking)
                try {
                    val steps = mutableListOf<ByokTranslator.Step>()
                    val variant = probe.probe(steps)
                    steps.forEach { st -> sl?.write(mapOf("ev" to "byok_probe", "variant" to st.variant.name, "request" to st.result.request,
                        "http" to st.result.http, "response" to st.result.response, "error" to st.result.error, "usable" to st.result.usable,
                        "thinking" to st.result.thinking, "first_content_ms" to st.result.firstContentMs)) }
                    val none = variant == null && probe.exhausted(steps)
                    // stopped early (service error): no switch is stored, the next session tries again
                    val trouble = if (variant == null && !none)
                        "⚠ 你的翻译服务现在不能用：${steps.lastOrNull()?.result?.let { ByokTranslator.why(it) } ?: "没有回应"}" else null
                    synchronized(cancelLock) {
                        if (probing === probe) probing = null
                        // cancelled by a newer save or the end: a partial result says nothing about this model
                        if (stopping || !order.endProbe(t, token, variant, trouble)) return false
                    }
                    when {
                        variant != null -> prefs.setByokVariant(t.url, t.model, variant.name)
                        none -> prefs.setByokVariant(t.url, t.model, ByokTranslator.NONE_WORKED)
                    }
                    return true
                } finally {
                    synchronized(cancelLock) { if (probing === probe) probing = null }
                    if (status == asking) setStatus(before) // unless something more important replaced it meanwhile
                }
            }

            /** A built setup, the warnings it comes with, the BYOK service it really uses and its log entry. */
            class Built(val setup: Setup, val notice: String, val byok: ByokService, val byokEv: Map<String, Any?>)

            /**
             * The translator for BYOK and the service it uses. [wait]: probe a new service here (the start); otherwise
             * start its probe in the background and keep the service in use (with the new prompt) until it is done.
             * null: stopped, or overtaken by a newer change (whose own rebuild follows).
             */
            fun byok(s: Snap, version: Int, wait: Boolean, notices: MutableList<String>): Triple<ByokTranslator, ByokService, Map<String, Any?>>? {
                val t = s.byok!!
                val system = byokSystem(s.scene, s.source, s.target)
                fun known(k: ByokService): Pair<Boolean, ByokTranslator.ThinkingOff?> {
                    val stored = prefs.byokVariant(k.url, k.model)
                    if (stored != null) return true to ByokTranslator.variant(stored)
                    return if (order.knows(k)) true to order.result(k) else false to null
                }
                // the log names the service really used (never the key): the one saved last may still be in its probe
                fun use(k: ByokService, variant: ByokTranslator.ThinkingOff?) = Triple(
                    ByokTranslator(k, system, variant, maxTokens = mtMaxTokens(s.target)), k,
                    mapOf("variant" to variant?.name, "system" to system, "mt_url" to k.url, "mt_model" to k.model) + k.log())
                var (ready, variant) = known(t)
                if (!ready) {
                    val keep = inUse
                    val token = order.beginProbe(t, version)
                    when {
                        // refused because its probe finished since known() above: use that result
                        token == null && order.knows(t) -> variant = known(t).second
                        wait || keep == null -> {
                            if (token == null || !runProbe(t, token, system, s.target)) return null
                            variant = known(t).second
                        }
                        else -> {
                            if (token != null) {
                                val started = runCatching {
                                    probeExec.execute {
                                        if (runProbe(t, token, system, s.target) && order.changed())
                                            onSetupChange?.invoke() // now build with the tested service
                                    }
                                }.isSuccess
                                if (!started) return null // the session is ending
                            } else if (!order.isProbing(t)) return null // overtaken: the newer change builds again
                            notices += "正在测试新保存的模型，测好之前先用原来的"
                            return use(keep, known(keep).second)
                        }
                    }
                }
                order.trouble(t)?.let { notices += it }
                if (variant == null && prefs.byokVariant(t.url, t.model) == ByokTranslator.NONE_WORKED)
                    notices += "⚠ 关不掉这个模型的思考，翻译可能很慢或经常失败"
                return use(t, variant)
            }
            /** A setup for [s] and the warnings it comes with; null: stopped, or overtaken (the newer change builds). */
            fun make(s: Snap, version: Int, wait: Boolean): Built? {
                val notices = mutableListOf<String>()
                val (mt, used, ev) = byok(s, version, wait, notices) ?: return null
                // one Jev client for both features; no key = both paused until one is entered
                // pauses count deep sleep: one kept across sessions ends at the time the service named
                val judge = s.jevKey?.let {
                    Jev(s.provider, it, url = s.jevUrl!!, model = s.jevModel, source = s.source, target = s.target, clock = host::clock)
                }
                if (wantJev && judge == null) notices += "⚠ 在线 Decisions 模型辅助已暂停：" +
                    if (s.provider == JevProvider.CUSTOM) "自定义服务的地址或模型还没填好" else "还没填 ${s.provider.label} 的 key"
                // Google Translate is a keyless emergency route only while the primary model is rate-limited.
                // A successful primary probe automatically returns the session to its configured BYOK model.
                val resilientMt = RateLimitFallbackMt(mt, GoogleTranslateMt(s.source, s.target), onEvent = { event ->
                    sl?.write(event + mapOf("setup" to version))
                })
                return Built(Setup(resilientMt, s.scene, s.source, s.target, judge, s.dedupe, s.contextN, version),
                    notices.joinToString("  ·  "), used, ev)
            }
            /** Log a built setup that is now in use: its BYOK details, and [change] = also as a config_change of [s]. */
            fun logUsed(b: Built, s: Snap, change: Boolean) {
                sl?.write(mapOf("ev" to "byok") + b.byokEv)
                // the service really in use: while a newly saved one is probed that is still the previous one
                if (change) sl?.write(mapOf("ev" to "config_change", "setup" to b.setup.version) + s.log() +
                    b.byokEv.filterKeys { it == "mt_url" || it == "mt_model" })
            }
            // A change during the start probe overtakes it: build again from the newest settings (stop ends the loop).
            // Taken only while its version is still the newest, under the lock every change bumps it under, like a
            // setup published while running; a dropped one is not cancelled (nothing to free).
            var firstSnap = s0
            var v = v0
            var built = make(s0, v0, wait = true)
            while (!stopping && (built == null || !order.publish(v) { true })) {
                v = order.version()
                val s = Snap(prefs, wantJev, firstSnap.byok)
                if (s.byok == null || s.byok.model.isEmpty()) return
                firstSnap = s
                built = make(s, v, wait = true)
            }
            if (stopping || built == null) return
            val first = built.setup
            notice = built.notice
            inUse = built.byok
            jevEndsOn = jevEnds; jevCheckOn = jevCheck
            // the services really in use (BYOK: the one its probe accepted, not a newly saved one still probed)
            var mtId = built.byok; var jevId = firstSnap.jevId
            first.judge.let { j -> main.post { activeJudge = j; refresh() } }
            // the settings in use are not the ones session_start logged: say so, like a change while running
            logUsed(built, firstSnap, change = firstSnap !== s0)
            val pl = Pipeline(
                asr, first.mt,
                onCaption = { onCaption(it, sl) },
                onBacklog = { backlog = it; refresh() },
                onOverload = {
                    overloaded = true // capture loop exits, then accepted finals are drained below
                    stopCapture() // also when no audio comes (nothing playing): a read must not wait for it
                    setStatus("⚠ ${host.deviceWord}忙不过来，先停止听新的声音，正在处理已经听到的句子…")
                },
                onFailure = { e ->
                    host.logWarn("pipeline worker failed", e)
                    setStatus("出错：${e.message}。${host.endHint}后可以重新开始。")
                    failed = true
                    stopCapture() // the loop sees the audio end; the window stays with the error until the user stops
                },
                scene = first.scene,
                source = first.source,
                target = first.target,
                judge = first.judge,
                judgeEnds = jevEnds,
                checkTranslations = jevCheck,
                dedupeJoin = first.dedupeJoin,
                previousSentences = first.previousSentences,
                setupVersion = first.version,
                log = { e -> sl?.write(e) },
                drafts = { !prefs.finalOnly }, // "only finished sentences" saves the draft work, not just hides it
                onService = { jev, c ->
                    main.post {
                        // a slow request to a service replaced since says nothing about the current one
                        if (c.setup < if (jev) jevFrom else mtFrom) return@post
                        if (jev) jevState = c else mtState = c
                        refresh()
                    }
                },
            )
            // The segmenter's judged hold and its timings follow the sentence-end switch; while its key is missing the
            // pipeline answers "finished" at once, so a cut happens at the shorter Jev limit.
            jevActive = jevEnds

            // Settings changed while running: one worker rebuilds the setup from a fresh snapshot, so a burst of changes
            // (a slider) makes one or two setups, and setups are published in order. A rebuild that a newer change
            // overtook is dropped; the newer one's own task builds again.
            var published = first.version
            val rebuild = Runnable {
                try {
                    val v = order.version()
                    if (v == published || stopping) return@Runnable
                    val s = Snap(prefs, wantJev, inUse)
                    // BYOK is only switched by "保存", which checks the fields; a half-filled one keeps the current setup
                    if (s.byok == null || s.byok.model.isEmpty()) return@Runnable
                    val b = make(s, v, wait = false) ?: return@Runnable
                    // the version check and the publication under the lock every change bumps the version under: a newer
                    // change or the session end either comes before (this setup is dropped) or after (it rebuilds again)
                    // another translator or Jev service: its light starts unknown (grey), never the old one's. The
                    // switch is queued on the main thread before the new setup can produce any result
                    val m = b.byok; val j = s.jevId
                    val mtNew = m != mtId; val jevNew = j != jevId
                    val judge = b.setup.judge
                    val activate = Runnable {
                        activeJudge = judge
                        if (mtNew) { mtFrom = v; mtState = null }
                        if (jevNew) { jevFrom = v; jevState = null }
                        refresh()
                    }
                    if (!order.publish(v) { pl.setSetup(b.setup) { main.post { activate.run() } } }) return@Runnable
                    mtId = m; jevId = j
                    published = v
                    inUse = b.byok
                    notice = b.notice
                    logUsed(b, s, change = true)
                    refresh()
                } catch (t: Throwable) {
                    // a failed rebuild keeps the current settings; it must not end the session
                    host.logWarn("setup rebuild failed", t)
                    notice = "⚠ 新的设置没能生效：${t.message}"; refresh()
                }
            }
            synchronized(cancelLock) { pipeline = pl }
            if (stopping) return // onDestroy ran before the pipeline was visible to it
            pl.start()
            // after start: setSetup refuses a pipeline that is not running
            val exec = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "jpsub-setup") }
            onSetupChange = { runCatching { exec.execute(rebuild) } } // rejected once the session ends
            exec.execute(rebuild) // a change made since the first snapshot only bumped the version
            try {
                val lost = capture(pl, m, sl)
                if (!failed) {
                    // Stop/EOF/overload all close the input side first, then drain accepted finals. A manual stop
                    // gets a shorter wait; overload and capture errors get the longer recovery window.
                    synchronized(cancelLock) { drainActive = true }
                    val left = try {
                        pl.drainFinals(if (stopping) STOP_DRAIN_TIMEOUT_MS else DRAIN_TIMEOUT_MS)
                    } finally {
                        synchronized(cancelLock) { drainActive = false }
                    }
                    if (lost != null && !stopping && !failed) {
                        if (left == 0) setStatus("$lost。已听到的句子已处理。${host.endHint}后可以重新开始。")
                        else setStatus("$lost。还有 $left 句未翻译完成。${host.endHint}后可以重新开始。")
                        keepOverlay = true
                    }
                    if (overloaded && !stopping && !failed) {
                        val dev = host.deviceWord
                        setStatus(if (left == 0) "⚠ ${dev}处理跟不上，已停止采集；已收到的句子都已翻译。${host.endHint}。"
                                  else "⚠ ${dev}处理跟不上，已停止采集；还有 $left 句未翻译被放弃。${host.endHint}。")
                        keepOverlay = true
                    }
                    if (lost == null && !overloaded && !stopping && left > 0 && !failed) {
                        setStatus("⚠ 音频已结束；还有 $left 句未翻译完成。${host.endHint}后可以重新开始。")
                        keepOverlay = true
                    }
                } else if (!stopping) keepOverlay = true
            } finally {
                // No new setup or probe from here on (closed under the lock both check), then end the rebuild worker:
                // it is either in a probe (cancelled now, returns within the request's cancel) or in quick local work,
                // so the wait ends; only then the log is closed and the models are freed below.
                onSetupChange = null
                synchronized(cancelLock) { order.close(); probing?.cancel() }
                exec.shutdownNow(); probeExec.shutdownNow()
                while (!exec.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS) ||
                    !probeExec.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) host.logWarn("waiting for the setup worker")
                pl.stop()
                pl.awaitStopped() // ASR/MT workers are out of native code after this
            }
        } catch (e: Throwable) {
            host.logWarn("session failed", e)
            setStatus("出错：${e.message}。${host.endHint}后可以重新开始。")
            keepOverlay = true
        } finally {
            // the pipeline workers have exited (or never started), so this is the last event
            log?.let { it.write(mapOf("ev" to "session_end", "overloaded" to overloaded)); it.close() } // failure → onFail
            activeSessionLog = null
            // a failure stays shown on the window an ended session keeps
            transcript?.let { it.close(); if (it.failed) transcriptFailed = true }; transcript = null
            // Detach the pipeline under the same lock stop uses; the native free happens outside it.
            synchronized(cancelLock) { pipeline = null }
            models?.release()
            host.logInfo("session released")
            // the captions and the reason stay until the user ends them (✕, the menu bar or the home screen)
            // (a stop that came during the drain or the teardown ends it as the user wanted)
            if (keepOverlay && !stopping) { ended = true; paused = false; host.ended() }
            else if (!keepOverlay && !stopping) main.post { if (!stopping) host.finished() }
        }
    }

    /**
     * Blocking capture loop on the session thread: reads the audio until stop (which cancels it, so the read ends),
     * overload, or the audio ending by itself. @return why it ended by itself, for the user (null: stopped, overloaded,
     * failed, or no reason to show)
     */
    private fun capture(pl: Pipeline, models: SpeechModels, log: SessionLog?): String? {
        // opened outside the lock: starting the audio may take a while, and stop must never wait for it
        if (stopping) return null
        val src = host.openAudio(log)
        synchronized(cancelLock) {
            if (stopping) { src.close(); return null } // stop came while it opened: it found nothing to cancel
            audio = src
        }
        var liveForClose: LiveAsr? = null
        var localFallbackForClose: java.util.concurrent.atomic.AtomicBoolean? = null
        var replayPreReadyOnFinish: (() -> Unit)? = null
        try {
            // with Jev the forced cut asks first and an "unfinished" head may grow to twice this (10 s); without Jev it
            // now cuts at 5 s rather than 7 s, reducing the worst-case wait during continuous speech.
            // An utterance that starts while Jev is paused (its key is missing) is cut as without Jev.
            val allowLocalFallback = models.supportsLocalAsrFallback
            val localFallback = java.util.concurrent.atomic.AtomicBoolean(allowLocalFallback)
            localFallbackForClose = localFallback
            // Once a Live connection fails, stay on local ASR for this session. This avoids late local jobs racing
            // already-confirmed Gemini captions after an automatic reconnect.
            val fallbackLocked = java.util.concurrent.atomic.AtomicBoolean(false)
            val nextSegmentId = java.util.concurrent.atomic.AtomicLong(0)
            val localIds = java.util.concurrent.ConcurrentHashMap<Long, Long>()
            // Keep a short local-ASR safety buffer until Gemini is confirmed ready. If setup stalls, replay
            // completed local segments instead of losing speech that ended during the WebSocket handshake.
            val localCache = java.util.concurrent.ConcurrentSkipListMap<Long, AsrJob>()
            val localCacheLock = Any()
            // Keep enough recent local audio to bridge the Gemini setup window, independent of how
            // many short utterances the speaker produces during the handshake.
            var localCacheSamples = 0L
            val localCacheMaxSamples = 18L * 16_000L
            val replayedLocalRevision = java.util.concurrent.ConcurrentHashMap<Long, Int>()
            val geminiReadyOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            val cloudOutputSeen = java.util.concurrent.atomic.AtomicBoolean(false)
            val callbackLock = Any()
            var translatedSegmentId = 0L
            var translatedRevision = 0
            var translatedStartedAt = 0L
            // If the user stops before Gemini has produced any transcript, finish the short local safety cache
            // instead of silently throwing away speech captured during a slow initial handshake.
            replayPreReadyOnFinish = {
                if (allowLocalFallback && !localFallback.get() && !cloudOutputSeen.get()) {
                    val cached = synchronized(localCacheLock) {
                        val items = localCache.values.map { it.copy(samples = it.samples.copyOf()) }
                        localCache.clear()
                        localCacheSamples = 0L
                        items
                    }
                    if (cached.isNotEmpty()) {
                        log?.write(mapOf("ev" to "gemini_pre_ready_local_replay", "segments" to cached.size,
                            "audio_ms" to cached.sumOf { it.audioDurationMs ?: (it.samples.size * 1000L / 16_000L) }))
                        cached.forEach { job -> pl.submit(job.copy(segmentId = nextSegmentId.incrementAndGet())) }
                    }
                }
            }
            fun appendLiveDelta(previous: String, next: String): String {
                if (previous.isEmpty()) return next
                if (next.isEmpty()) return previous
                fun latinWord(ch: Char) = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
                return previous + (if (latinWord(previous.last()) && latinWord(next.first())) " " else "") + next
            }
            var liveSegmentId = 0L
            var lastLiveSegmentId = 0L
            var liveRevision = 0
            var liveInterim = ""
            val liveInterimSegmenter = LiveInterimSegmenter()
            // A final refused by the bounded pipeline reserve is kept separately from the rolling interim tail.
            var liveRejectedFinalText = ""
            var liveFinalRejected = false
            var liveAudioEndAt = 0L
            var liveAudioSamples = 0L
            var liveAudioEstimated = true
            var liveInSpeech = false
            var activeLocalSegmentId = -1L
            val liveClient = runCatching {
                models.createLiveAsr(object : LiveAsr.Listener {
                    override fun onTranslated(original: String, translated: String, isFinal: Boolean) {
                        if (localFallback.get() || discardPendingOnStop) return
                        synchronized(callbackLock) {
                            val source = original.trim()
                            val target = translated.trim()
                            if (source.isEmpty() || target.isEmpty()) return@synchronized
                            if (translatedSegmentId == 0L) {
                                translatedSegmentId = nextSegmentId.incrementAndGet()
                                translatedStartedAt = monoMs()
                                translatedRevision = 0
                            }
                            translatedRevision++
                            val audioMs = liveAudioSamples * 1000L / 16_000L
                            val elapsedMs = (monoMs() - translatedStartedAt).coerceAtLeast(0L)
                            onCaption(Caption(
                                segmentId = translatedSegmentId,
                                revision = translatedRevision,
                                isFinal = isFinal,
                                ja = source,
                                zh = target,
                                timing = Timing(audioMs, 0L, 0L, 0L, 0L, elapsedMs, elapsedMs),
                                audioEndAt = liveAudioEndAt,
                                timeEstimated = liveAudioEstimated,
                            ), log)
                            cloudOutputSeen.set(true)
                            if (isFinal) {
                                translatedSegmentId = 0L
                                translatedRevision = 0
                                translatedStartedAt = 0L
                                liveAudioSamples = 0L
                                liveInSpeech = false
                            }
                        }
                    }
                    override fun onInterim(text: String) {
                        if (localFallback.get()) return
                        synchronized(callbackLock) {
                            if (text.isBlank()) {
                                // An empty cloud hypothesis retracts only this segment's draft. Never retract
                                // a final waiting for retry, and never touch committed history.
                                if (!liveFinalRejected) {
                                    val segment = if (liveSegmentId != 0L) liveSegmentId else lastLiveSegmentId
                                    if (segment != 0L) {
                                        liveRevision++
                                        liveInterim = ""
                                        if (board.clearDraft(segment, liveRevision)) refresh()
                                    }
                                }
                                return@synchronized
                            }
                            cloudOutputSeen.set(true)
                            val currentText = liveInterimSegmenter.stripCommitted(text.trim())
                            if (currentText.isEmpty()) return@synchronized
                            if (liveSegmentId == 0L) {
                                liveSegmentId = nextSegmentId.incrementAndGet()
                                lastLiveSegmentId = liveSegmentId
                            }
                            if (liveFinalRejected) {
                                // Keep the rejected committed prefix separate from the still-editable tail.
                                liveInterim = currentText
                                liveRevision++
                                return@synchronized
                            }

                            val audioMs = liveAudioSamples * 1000L / 16_000L
                            val cut = liveInterimSegmenter.offer(text.trim(), audioMs)
                            if (cut != null && cut.text.isNotBlank()) {
                                liveRevision++
                                val segment = liveSegmentId
                                val revision = liveRevision
                                val accepted = pl.submitRecognizedText(cut.text, true, segment, revision,
                                    liveAudioEndAt, audioMs, liveAudioEstimated)
                                // Remember the cut even when the bounded pipeline refuses it: the next cumulative
                                // Gemini hypothesis must not re-display or re-append the same prefix.
                                liveInterimSegmenter.commit(cut.text)
                                liveInterim = cut.remainder
                                val totalChars = (cut.text.length + cut.remainder.length).coerceAtLeast(1)
                                val remainingAudioMs = if (cut.remainder.isEmpty()) 0L else
                                    (audioMs * cut.remainder.length / totalChars).coerceAtMost(2_000L)
                                if (accepted) {
                                    // The tail is already represented in this rolling hypothesis. Carry a bounded
                                    // share of its audio duration forward so it does not wait another full 3 seconds.
                                    liveAudioSamples = remainingAudioMs * 16L
                                    liveSegmentId = 0L
                                    liveRevision = 0
                                    log?.write(mapOf("ev" to "gemini_interim_segment_committed", "seg" to segment,
                                        "rev" to revision, "chars" to cut.text.length, "remaining_chars" to cut.remainder.length,
                                        "audio_ms" to audioMs, "remaining_audio_ms_estimated" to remainingAudioMs,
                                        "cut_reason" to cut.reason))
                                    if (cut.remainder.isNotEmpty()) {
                                        liveSegmentId = nextSegmentId.incrementAndGet()
                                        lastLiveSegmentId = liveSegmentId
                                        liveRevision = 1
                                        pl.submitRecognizedText(cut.remainder, false, liveSegmentId, liveRevision,
                                            liveAudioEndAt, remainingAudioMs, liveAudioEstimated)
                                    }
                                } else {
                                    // Keep the whole unaccepted duration attached to the retained final text.
                                    liveAudioSamples = audioMs * 16L
                                    liveRejectedFinalText = appendLiveDelta(liveRejectedFinalText, cut.text)
                                    liveFinalRejected = true
                                    log?.write(mapOf("ev" to "gemini_interim_segment_rejected", "seg" to segment,
                                        "rev" to revision, "chars" to cut.text.length, "audio_ms" to audioMs))
                                    setStatus("⚠ 已识别到语音，但翻译队列已满；正在保留当前片段")
                                }
                                return@synchronized
                            }

                            liveInterim = currentText
                            liveRevision++
                            pl.submitRecognizedText(liveInterim, false, liveSegmentId, liveRevision,
                                liveAudioEndAt, audioMs, liveAudioEstimated)
                        }
                    }
                    override fun onFinal(text: String) {
                        if (localFallback.get()) return
                        synchronized(callbackLock) {
                            val part = liveInterimSegmenter.stripRepeatedFinal(text.trim())
                            if (part.isEmpty()) return@synchronized
                            cloudOutputSeen.set(true)
                            if (liveSegmentId == 0L) {
                                liveSegmentId = nextSegmentId.incrementAndGet()
                                lastLiveSegmentId = liveSegmentId
                            }
                            liveRevision++
                            // Confirmed Gemini deltas enter the normal final MT queue immediately. Any prefix
                            // already emitted from stable interim snapshots is removed before it reaches history.
                            val segment = liveSegmentId
                            val revision = liveRevision
                            val wasRejected = liveFinalRejected
                            val finalText = if (wasRejected) appendLiveDelta(liveRejectedFinalText, part) else part
                            val audioMs = liveAudioSamples * 1000L / 16_000L
                            val accepted = pl.submitRecognizedText(finalText, true, segment, revision,
                                liveAudioEndAt, audioMs, liveAudioEstimated)
                            // The server's confirmed delta is now immutable too. If an earlier cut was rejected,
                            // its prefix is already in the tracker and only this new delta is added.
                            liveInterimSegmenter.commit(part)
                            if (accepted) {
                                liveSegmentId = 0L
                                liveRevision = 0
                                liveInterim = ""
                                liveRejectedFinalText = ""
                                liveFinalRejected = false
                                liveAudioSamples = 0L
                                liveInSpeech = false
                            } else {
                                // Preserve a refused final for the turn-complete callback, as before.
                                liveInterim = ""
                                liveRejectedFinalText = finalText
                                liveFinalRejected = true
                                log?.write(mapOf("ev" to "stream_final_submit_rejected", "seg" to segment,
                                    "rev" to revision, "chars" to part.length, "audio_ms" to audioMs))
                                setStatus("⚠ 已识别到语音，但翻译队列已满；正在保留最后一段识别文本")
                            }
                        }
                    }
                    override fun onStreamReset() {
                        if (localFallback.get() || discardPendingOnStop) return
                        synchronized(callbackLock) {
                            // A reconnect is not a sentence boundary. Remove only the unfinished live draft;
                            // confirmed history remains immutable and the next connection starts a fresh segment.
                            if (translatedSegmentId != 0L) {
                                translatedRevision++
                                if (board.clearDraft(translatedSegmentId, translatedRevision)) refresh()
                            }
                            translatedSegmentId = 0L
                            translatedRevision = 0
                            translatedStartedAt = 0L
                            liveAudioSamples = 0L
                            liveInSpeech = false
                        }
                    }
                    override fun onTurnComplete() {
                        if (localFallback.get()) return
                        synchronized(callbackLock) {
                            // Some turns contain only an interim hypothesis and no inputTranscription final event.
                            val tail = liveInterimSegmenter.stripCommitted(liveInterim.trim())
                            val text = if (liveFinalRejected) appendLiveDelta(liveRejectedFinalText, tail) else tail
                            var accepted = true
                            if (text.isNotEmpty()) {
                                cloudOutputSeen.set(true)
                                if (liveSegmentId == 0L) {
                                    liveSegmentId = nextSegmentId.incrementAndGet()
                                    lastLiveSegmentId = liveSegmentId
                                }
                                liveRevision++
                                val segment = liveSegmentId
                                val revision = liveRevision
                                accepted = pl.submitRecognizedText(text, true, segment, revision,
                                    liveAudioEndAt, liveAudioSamples * 1000L / 16_000L, liveAudioEstimated)
                                if (!accepted) {
                                    liveRejectedFinalText = text
                                    liveInterim = ""
                                    liveFinalRejected = true
                                    log?.write(mapOf("ev" to "stream_turn_final_submit_rejected", "seg" to segment,
                                        "rev" to revision, "chars" to text.length,
                                        "audio_ms" to (liveAudioSamples * 1000L / 16_000L)))
                                    setStatus("⚠ 最后一段识别文本仍在保留；请稍后查看诊断日志")
                                }
                            }
                            if (accepted) {
                                liveSegmentId = 0L
                                liveRevision = 0
                                liveInterim = ""
                                liveRejectedFinalText = ""
                                liveFinalRejected = false
                                liveAudioSamples = 0L
                                liveInSpeech = false
                                liveInterimSegmenter.reset()
                            }
                        }
                    }
                    override fun onStatus(message: String) {
                        if (message.contains("已就绪")) {
                            geminiReadyOnce.set(true)
                            if (!fallbackLocked.get()) localFallback.set(false)
                        }
                        setStatus(message)
                    }
                    override fun onError(message: String) {
                        fallbackLocked.set(true)
                        if (!allowLocalFallback) {
                            synchronized(localCacheLock) {
                                localCache.clear()
                                localCacheSamples = 0L
                            }
                            host.logWarn("Gemini Live ASR unavailable; Android local fallback is disabled: $message")
                            setStatus("⚠ Gemini 识别暂不可用，正在等待云端恢复：$message")
                            return
                        }
                        var activeLocal = -1L
                        var cloudSegment = 0L
                        synchronized(callbackLock) {
                            activeLocal = activeLocalSegmentId
                            cloudSegment = liveSegmentId
                            if (cloudSegment > 0 && activeLocal >= 0) localIds[activeLocal] = cloudSegment
                        }
                        localFallback.set(true)
                        val replay = synchronized(localCacheLock) {
                            val candidates = if (!geminiReadyOnce.get()) {
                                localCache.entries.map { it.key to it.value }
                            } else if (activeLocal >= 0) {
                                localCache[activeLocal]?.let { listOf(activeLocal to it) }.orEmpty()
                            } else emptyList()
                            localCache.clear()
                            localCacheSamples = 0L
                            candidates.map { (localId, job) ->
                                val id = if (localId == activeLocal && cloudSegment > 0) cloudSegment
                                    else localIds.computeIfAbsent(localId) { nextSegmentId.incrementAndGet() }
                                localIds[localId] = id
                                replayedLocalRevision[localId] = job.revision
                                job.copy(segmentId = id)
                            }
                        }
                        runCatching { liveForClose?.close() }
                        replay.forEach { pl.submit(it) }
                        setStatus("⚠ Gemini 识别暂不可用，已切换本地语音识别：$message")
                    }
                })
            }.onFailure {
                host.logWarn("Gemini Live ASR initialization failed", it)
                setStatus("⚠ Gemini 初始化失败：${it.message}")
            }.getOrNull()
            liveForClose = liveClient
            if (liveClient == null && !allowLocalFallback) {
                setStatus("⚠ Gemini 语音识别未配置或初始化失败，请检查 Gemini API Key")
                throw IllegalStateException("Gemini Live ASR unavailable; Android has no local ASR fallback")
            }
            if (liveClient != null) {
                // GeminiLiveAsr buffers up to eighteen seconds during the initial handshake; keep local output disabled
                // until a real connection error so the same speech is never sent through both recognizers.
                localFallback.set(false)
                runCatching { liveClient.start() }.onFailure {
                    fallbackLocked.set(true)
                    localFallback.set(allowLocalFallback)
                    if (allowLocalFallback) runCatching { liveClient.close() }
                    host.logWarn("Gemini Live ASR start failed", it)
                    setStatus(if (allowLocalFallback) "⚠ Gemini 连接失败，已切换本地语音识别：${it.message}"
                        else "⚠ Gemini 连接失败，等待云端恢复：${it.message}")
                }
            }
            val seg = Segmenter({ job ->
                val id = localIds.computeIfAbsent(job.segmentId) { nextSegmentId.incrementAndGet() }
                var submitLocal = false
                synchronized(localCacheLock) {
                    if (localFallback.get()) {
                        val replayedRevision = replayedLocalRevision[job.segmentId]
                        submitLocal = replayedRevision == null || job.revision > replayedRevision
                        if (job.isFinal) replayedLocalRevision.remove(job.segmentId)
                    } else if (allowLocalFallback) {
                        val cached = job.copy(samples = job.samples.copyOf())
                        val replaced = localCache.put(job.segmentId, cached)
                        localCacheSamples -= replaced?.samples?.size ?: 0
                        localCacheSamples += cached.samples.size
                        while (localCacheSamples > localCacheMaxSamples && localCache.isNotEmpty()) {
                            val oldest = localCache.pollFirstEntry() ?: break
                            localCacheSamples -= oldest.value.samples.size
                        }
                    }
                }
                if (submitLocal) pl.submit(job.copy(segmentId = id))
                if (job.isFinal) {
                    localIds.remove(job.segmentId)
                    synchronized(callbackLock) {
                        if (activeLocalSegmentId == job.segmentId) activeLocalSegmentId = -1L
                    }
                }
            }, endSilenceMs = 350, draftEveryMs = 500, minDraftMs = 400,
                minFinalMs = MIN_FINAL_MS, maxHoldSilenceMs = 1_500,
                maxUtteranceMs = if (jevActive) JEV_MAX_UTTERANCE_MS else PLAIN_MAX_UTTERANCE_MS,
                hintWaitMs = if (jevActive) JEV_WAIT_MS else 0,
                holdHint = { localId, revision -> localIds[localId]?.let { pl.holdHint(it, revision) } },
                judged = { localId ->
                    synchronized(callbackLock) { activeLocalSegmentId = localId }
                    pl.judged(localIds.computeIfAbsent(localId) { nextSegmentId.incrementAndGet() })
                },
                plainMaxUtteranceMs = PLAIN_MAX_UTTERANCE_MS,
                askSilenceMs = JEV_ASK_SILENCE_MS,
                earlyCutAfterMs = EARLY_CUT_AFTER_MS, earlyCutSilenceMs = EARLY_CUT_SILENCE_MS)
            val frame = FloatArray(seg.frameSize)
            var framesRead = 0L
            var statSq = 0.0; var statN = 0; var statMaxP = 0f
            var first = true
            var wasPaused = false
            var pausesSeen = 0
            val geminiChunk = FloatArray(1_600) // 100 ms at 16 kHz
            var geminiChunkUsed = 0
            while (!stopping && !overloaded && !failed) {
                val capturedAt = src.read(frame)
                if (capturedAt < 0) break // stopped, or the audio ended by itself
                if (first) { first = false; setStatus("") } // audio arrives: the capture is running
                // counted, not only read: a pause and resume between two frames (a read may wait) still ends the sentence
                val n = pauses.get()
                if (n != pausesSeen) { pausesSeen = n; seg.flush(); log?.write(mapOf("ev" to "pause")); wasPaused = true }
                if (paused != wasPaused) { wasPaused = paused; log?.write(mapOf("ev" to if (wasPaused) "pause" else "resume")) }
                if (wasPaused) continue
                val f = frame.copyOf()
                framesRead += f.size
                val prob = models.vadProb(f)
                val hal = !src.estimated
                synchronized(callbackLock) {
                    if (prob >= 0.5f) {
                        liveInSpeech = true
                        liveAudioEndAt = capturedAt
                        liveAudioEstimated = !hal
                    }
                    // Count from the first VAD speech frame through the turn's trailing pause, not from
                    // session start; otherwise final backlog accounting would grow with total watch time.
                    if (liveInSpeech) liveAudioSamples += f.size
                }
                seg.accept(f, prob, capturedAt, estimated = !hal)
                if (liveClient != null) {
                    var offset = 0
                    while (offset < f.size) {
                        val n = minOf(geminiChunk.size - geminiChunkUsed, f.size - offset)
                        System.arraycopy(f, offset, geminiChunk, geminiChunkUsed, n)
                        geminiChunkUsed += n
                        offset += n
                        if (geminiChunkUsed == geminiChunk.size) {
                            runCatching { liveClient.sendAudio(geminiChunk.copyOf()) }.onFailure {
                                fallbackLocked.set(true)
                                localFallback.set(allowLocalFallback)
                                if (allowLocalFallback) runCatching { liveClient.close() }
                                host.logWarn("Gemini audio send failed; ${if (allowLocalFallback) "using local ASR" else "awaiting cloud reconnect"}", it)
                            }
                            geminiChunkUsed = 0
                        }
                    }
                }
                // once every ~5 s: proves audio arrives and what the VAD makes of it (silence vs. no capture)
                var e = 0.0; for (x in f) e += x * x
                statSq += e; statN += f.size; if (prob > statMaxP) statMaxP = prob
                if (framesRead % (16_000 * 5) < f.size) {
                    val rms = Math.sqrt(statSq / statN.coerceAtLeast(1))
                    host.logInfo("capture: frames=$framesRead rms=${"%.4f".format(rms)} vadMax=${"%.2f".format(statMaxP)} hal=$hal")
                    log?.write(mapOf("ev" to "capture", "samples" to framesRead, "rms" to rms, "vad_max" to statMaxP.toDouble(), "hal" to hal))
                    statSq = 0.0; statN = 0; statMaxP = 0f
                }
            }
            if (stopping || overloaded) {
                // Send the final partial 100 ms PCM frame before closing the cloud stream; otherwise stop/overload
                // could discard the tail that has not filled a complete chunk yet.
                if (liveClient != null && !localFallback.get() && geminiChunkUsed > 0) {
                    runCatching { liveClient.sendAudio(geminiChunk.copyOf(geminiChunkUsed)) }
                    geminiChunkUsed = 0
                }
                // Do not discard the current local utterance when stop/overload interrupts the read loop.
                // Streaming Gemini is finalized separately by LiveAsr.finish() in the finally block.
                seg.flush()
                return null
            }
            // a worker failed: the audio was ended for it; its end goes to the log (the message is the worker's)
            if (failed) { src.endReason(); return null }
            if (liveClient != null && geminiChunkUsed > 0) runCatching { liveClient.sendAudio(geminiChunk.copyOf(geminiChunkUsed)) }
            seg.flush()
            return src.endReason()
        } finally {
            val live = liveForClose
            if (live != null && localFallbackForClose?.get() == false) {
                runCatching { live.finish() }
                runCatching { replayPreReadyOnFinish?.invoke() }
            } else runCatching { live?.close() }
            synchronized(cancelLock) { audio = null }
            src.close()
        }
    }

    private fun onCaption(c: Caption, log: SessionLog?) {
        // Room switch invalidates every late callback before it can enter transcript/history or update the board.
        if (discardPendingOnStop) return
        // a failed translation is kept as shown ("[翻译失败] …"); a segment with nothing to show is not a sentence
        if (c.isFinal && c.zh.isNotEmpty()) transcript?.sentence(c.segmentId, c.ja, c.zh)
        val t = c.timing
        // timings only: the text of what was said stays out of logcat (it goes to the session log when that is on)
        host.logInfo("seg=${c.segmentId}.${c.revision}${if (c.isFinal) "F" else "d"} audio=${t.audioMs} wait=${t.segmentWaitMs} " +
            "asrQ=${t.asrQueueMs} asr=${t.asrMs} mtQ=${t.mtQueueMs} mt=${t.mtMs} mtDone=${t.mtDoneMs} ja=${c.ja.length} zh=${c.zh.length}")
        log?.write(mapOf("ev" to "caption", "seg" to c.segmentId, "rev" to c.revision, "source_rev" to c.sourceRevision,
            "final" to c.isFinal, "ja" to c.ja,
            "zh" to c.zh, "audio_ms" to t.audioMs, "wait_ms" to t.segmentWaitMs, "asr_q_ms" to t.asrQueueMs, "asr_ms" to t.asrMs,
            "mt_q_ms" to t.mtQueueMs, "mt_ms" to t.mtMs, "check_ms" to t.checkMs, "done_ms" to t.mtDoneMs, "hal" to !c.timeEstimated))
        if (board.accept(c)) refresh()
    }

    private fun setStatus(s: String) { status = s; refresh() }
    /** A warning that stays for the whole session (the status line is cleared once capture starts). */
    @Volatile private var notice = ""

    /** Shows the captions and the state now; any thread. */
    fun refresh() = main.post {
        if (stopping) return@post // a stopped session's late events never touch the window
        // "only finished sentences": drafts are hidden (and a draft already on screen disappears), read live from prefs
        val shown = board.snapshot().let { s -> if (prefs.finalOnly) s.filter { it.isFinal } else s }
        val showJa = prefs.showJa
        val lines = shown.map { CaptionLine(it.zh, if (showJa) it.ja else null, it.isFinal, it.segmentId) }
        // status messages (loading, errors, overload) always show; timings only when enabled in settings
        val diag = buildString {
            if (status.isNotEmpty()) append(status)
            // with no caption yet the placeholder line says it already
            if (paused && status.isEmpty() && lines.isNotEmpty()) append("⏸ 已暂停")
            if (notice.isNotEmpty()) append("${if (isNotEmpty()) "  ·  " else ""}$notice")
            if (logWarned) append("${if (isNotEmpty()) "  ·  " else ""}⚠ 日志写入失败，本次日志不完整")
            if (transcriptFailed || transcript?.failed == true) append("${if (isNotEmpty()) "  ·  " else ""}⚠ 字幕文本保存失败，本次文本不完整")
            // a failing service stays shown, also with timings off; one that works says nothing here
            serviceWarning(mtState, jevNow(), jevEndsOn, jevCheckOn, host.clock(), System.currentTimeMillis())?.let {
                append("${if (isNotEmpty()) "  ·  " else ""}$it")
            }
            // an operational status (stopped, error) must never be pushed out of the capped area by timings
            if (prefs.showStats && status.isEmpty()) shown.lastOrNull()?.let { c ->
                val t = c.timing
                if (isNotEmpty()) append("  ·  ")
                append("识别 ${t.asrMs}ms · 翻译 ${t.mtMs}ms")
                // capture → this text update, for the caption actually rendered now ("~": read time, not capture time)
                lastUpdateMs[c.segmentId to c.revision]?.let { ms ->
                    append(" · 延迟 ${if (c.timeEstimated) "~" else ""}${"%.1f".format(ms / 1000.0)}s")
                }
            }
            if (backlog >= 2 && !overloaded) append("${if (isNotEmpty()) "  ·  " else ""}⚠ 处理跟不上（积压 $backlog 句）")
        }
        val jevNow = jevNow()
        val jevOn = jevEndsOn || jevCheckOn
        val clock = host.clock(); val wall = System.currentTimeMillis()
        host.show(if (lines.isEmpty() && status.isEmpty()) listOf(CaptionLine(if (paused) "已暂停" else "正在听…", null, false)) else lines,
            diag.ifEmpty { null }, light(mtState, true), light(jevNow, jevOn),
            mtState?.let { reason(it, false, clock, wall) },
            if (jevOn) jevNow?.let { reason(it, true, clock, wall) } else "未开启")
        // a pause on screen says "下一句重试" once it is over: show that then, without a request
        pauseTimer?.close(); pauseTimer = null
        jevNow?.limit?.untilMs?.takeIf { it != Long.MAX_VALUE }?.let { until ->
            val left = until - clock
            if (left > 0) pauseTimer = main.postDelayed(pauseOver, left + 50)
        }
        // Record capture → text-update latency once per (segment, revision), right after it was set.
        val now = monoMs()
        for (c in shown) {
            val key = c.segmentId to c.revision
            if (key !in lastUpdateMs && c.audioEndAt > 0) {
                val displayMs = now - c.audioEndAt
                lastUpdateMs[key] = displayMs
                host.logInfo("shown seg=${c.segmentId}.${c.revision}${if (c.isFinal) "F" else "d"} update=${displayMs}ms hal=${!c.timeEstimated}")
                activeSessionLog?.write(mapOf("ev" to "caption_display", "seg" to c.segmentId, "rev" to c.revision,
                    "final" to c.isFinal, "capture_to_display_ms" to displayMs,
                    "audio_time_estimated" to c.timeEstimated))
            }
        }
        if (lastUpdateMs.size > 64) lastUpdateMs.keys.removeAll { k -> shown.none { it.segmentId to it.revision == k } }
    }

    /**
     * A setting changed while subtitles run; the look itself is the window's. Called with every changed key, from
     * the thread the platform tells it on.
     */
    fun prefChanged(key: String) {
        when (key) {
            // a newer BYOK save makes an unfinished probe of the previous one pointless (and billed): stop it
            "byokSaved" -> {
                synchronized(cancelLock) { order?.byokSaved(); probing?.cancel() }
                onSetupChange?.invoke()
            }
            "showJa", "showStats", "finalOnly" -> refresh()
            "keepSentences", "keepChars" -> main.post { if (board.setLimits(prefs.keepSentences, prefs.keepChars)) refresh() }
            // translation settings: the session rebuilds its setup off the UI thread, from the next sentence on
            in setupKeys -> { order?.changed(); onSetupChange?.invoke() }
            else -> if (key.startsWith("jevKey:")) { order?.changed(); onSetupChange?.invoke() }
        }
    }

    /** Cancels the audio (the capture loop sees it end). Any thread. */
    private fun stopCapture() { synchronized(cancelLock) { audio?.cancel() } }

    /**
     * Never blocks and never frees native objects: the session thread notices [stopping], finishes, waits for the
     * pipeline workers and releases everything itself. UI thread.
     */
    fun stopForRoomSwitch() {
        discardPendingOnStop = true
        stop()
    }

    fun stop() {
        stopping = true
        pauseTimer?.close(); pauseTimer = null
        activeJudge = null // stops watching its service
        // Only flags and request cancels (the session thread detaches the pipeline under the same lock before
        // freeing), and the audio's cancel, which the capture loop sees as its end.
        // Keep the pipeline alive until capture flushes its tail. If it is already draining, cancel that drain now.
        synchronized(cancelLock) {
            probing?.cancel()
            audio?.cancel()
            if (drainActive || discardPendingOnStop) pipeline?.stop()
        }
    }

    /**
     * The settings a [Setup] is built from, read once so a setup never mixes two states of the preferences.
     * [log] leaves out the keys.
     */
    private class Snap(prefs: SessionPrefs, wantJev: Boolean, fallback: ByokService? = null) {
        val scene = prefs.scene
        val source = prefs.sourceLang
        val target = prefs.targetLang
        val dedupe = prefs.dedupeJoin
        val contextN = if (prefs.contextOn) prefs.contextSentences else 0
        // the BYOK fields from one read; an unfilled profile in settings keeps the service already in use
        val byok = prefs.byokService()?.takeIf { it.model.isNotEmpty() } ?: fallback
        val provider = prefs.jevProvider
        // the address and its key from one read
        private val customService = if (provider == JevProvider.CUSTOM) prefs.jevCustomService() else null
        private val custom = customService?.first
        /** null: a custom service without a valid address */
        val jevUrl = if (provider == JevProvider.CUSTOM) custom?.endpoint()?.second else provider.url
        val jevModel = custom?.model ?: provider.model
        /** null: no Jev wanted, or its key (custom: its address or model) is missing; "" when no key is sent */
        val jevKey = when {
            !wantJev -> null
            provider == JevProvider.CUSTOM -> if (jevUrl == null || jevModel.isEmpty()) null else customService?.second
            provider.needsKey -> prefs.jevKey(provider)
            else -> ""
        }
        /** the Jev service in use: another address, model or key is another service (its light starts grey) */
        val jevId = jevKey?.let { "${provider.name}\n$jevUrl\n$jevModel\n$it" }

        fun log() = mapOf("scene" to scene.label, "source_lang" to (source?.code ?: "auto"), "target_lang" to target.stored,
            "jev" to jevKey?.let { provider.name }, "jev_model" to jevKey?.let { jevModel },
            "jev_url" to jevKey?.let { if (provider == JevProvider.CUSTOM) jevUrl else null },
            "dedupe_join" to dedupe, "context_sentences" to contextN,
            "mt_model" to byok?.model, "mt_url" to byok?.url)
    }

    companion object {
        /**
         * Settings a running session takes from the next sentence. BYOK changes as one: "保存" writes its fields and
         * then bumps byokSaved, so a half-saved address or model never becomes a setup. jevKey:* is matched apart.
         */
        private val setupKeys = setOf("scene", "scenes", "contextOn", "contextSentences", "dedupeJoin", "jevProvider", "jevCustom",
            "sourceLang", "targetLang")
        // Apple silicon: four of the performance cores (M4 Pro: a 7 s recognition 53 -> 44 ms against 2 threads; 6 gave
        // 41 ms), and four threads on a Windows PC too. 8 Gen 3 (1×X4 + 5×A720 + 2×A520): four threads fit on the big
        // cores; not measured on a phone.
        private const val ASR_THREADS = 4
        private const val DRAIN_TIMEOUT_MS = 60_000L
        private const val STOP_DRAIN_TIMEOUT_MS = 15_000L
        /** How long after a sentence-end candidate to wait for Jev before finalizing (ASR ~0.1 s + Jev p90 ~0.7 s). */
        private const val JEV_WAIT_MS = 1_000
        /** Jev on: a pause is recognized and asked about after this much silence, cut at 400 ms as before. Replayed
         *  15 min clip: final wait p50 673 -> 544 ms, Jev calls 240 -> 307 (pauses the speaker talked through). */
        private const val JEV_ASK_SILENCE_MS = 224
        private const val JEV_MAX_UTTERANCE_MS = 5_000
        private const val PLAIN_MAX_UTTERANCE_MS = 5_000
        /**
         * Jev off: an utterance with 3 s of audio ends at a 192 ms pause (see Segmenter.earlyCutAfterMs). On a 15 min
         * clip a quarter of the finals came from the 7 s forced cut, which goes back to a pause seconds after it was
         * spoken (one final 4.6 s late): final p90 2610 -> 681 ms, first translation seen p90 1638 -> 644 ms, finals
         * 199 -> 210, the share ending on a particle such as て/けど/から unchanged (25%). A cut at 3.5 s instead got
         * p90 1657 ms with 298 finals; 256 ms pauses p90 1588 ms.
         */
        private const val EARLY_CUT_AFTER_MS = 3_000
        private const val EARLY_CUT_SILENCE_MS = 192
        /**
         * Below this many ms of speech a cut waits for [Segmenter.maxHoldSilenceMs] before it is sent (see
         * Segmenter.holding), so short utterances ("はい", "えっ") used to sit ~1.1 s longer than everything else:
         * a 15 min clip showed a median 1408 ms wait on those against 321 ms on the rest, and the same clip after
         * this change 617 ms end to end (was 1686 ms), at the cost of ~1% of the recognized text differing.
         * 600 has no effect: those utterances carry 400-600 ms of speech, so they still hit the hold.
         */
        private const val MIN_FINAL_MS = 400
    }
}
