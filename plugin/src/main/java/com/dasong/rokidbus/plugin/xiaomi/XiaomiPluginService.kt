package com.dasong.rokidbus.plugin.xiaomi

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageAction
import com.anezium.rokidbus.client.plugin.NexusPageClosed
import com.anezium.rokidbus.client.plugin.NexusPageRequest
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.client.plugin.NexusPluginService
import com.anezium.rokidbus.client.plugin.NexusReader
import com.anezium.rokidbus.client.plugin.NexusReaderAnchor
import com.anezium.rokidbus.client.plugin.NexusReaderSegment
import com.anezium.rokidbus.client.plugin.NexusReaderSegmentKind
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSpeechCallbacks
import com.anezium.rokidbus.client.plugin.NexusSpeechError
import com.anezium.rokidbus.client.plugin.NexusSpeechSession
import com.anezium.rokidbus.client.plugin.NexusSpeechState
import com.anezium.rokidbus.client.plugin.NexusSpeechStopReason
import com.anezium.rokidbus.client.plugin.NexusSurfaceSession
import com.anezium.rokidbus.shared.ActivitySurfaceContract
import com.anezium.rokidbus.shared.BusPaths
import com.anezium.rokidbus.shared.plugin.NexusInputEvent
import com.anezium.rokidbus.shared.plugin.PluginCapability
import org.json.JSONObject

/**
 * 小蜜's plugin service. Opened from its main page's "對小蜜說話" row (or the Classic launcher),
 * it immediately starts one zh-hant utterance, shows the live partial text on a reader surface,
 * asks for confirmation, and sends the confirmed command through [CommandSender]: a signed HTTPS
 * POST to the Apps Script queue , or the phone-local mock queue as a fallback.
 *
 * Privacy: transcript text is never logged; logs carry states and reasons only.
 */
class XiaomiPluginService : NexusPluginService() {
    private val main = Handler(Looper.getMainLooper())
    private val flow = DictationFlow()
    private var surface: NexusSurfaceSession? = null
    private var surfaceShown = false
    private var speech: NexusSpeechSession? = null

    /** True while the current dictation attempt wants speech callbacks. */
    private var wantSpeech = false
    /** Bumped whenever the current send's answer must be ignored (new open, close, new send). */
    private var sendAttempt = 0
    private var lastRenderAt = 0L
    private var lastDiagScreen: String? = null
    private var renderPending = false

    private val pages by lazy {
        XiaomiPages(
            sender = { XiaomiRuntime.sender(this) },
            launcherInteractive = { nexusClient?.supportsLauncherInteractive() == true },
            publish = { request, page ->
                nexusClient?.publishPage(request, page)?.also { result ->
                    if (result != NexusSdkResult.SENT) diag("chat page publish result=$result")
                }
            },
        )
    }

    private val autoClose = Runnable { closeSurface() }
    /** Sends the confirmed text after [AUTO_SEND_SECONDS] unless tap/BACK/close came first. */
    private val autoSend = Runnable {
        autoSendArmed = false
        val confirming = flow.state is DictationState.Confirm
        diag("auto-send fired confirming=$confirming")
        if (confirming) send()
    }
    private var autoSendArmed = false
    private var autoSendDueAt = 0L
    /** Re-renders the confirm footer once a second so the countdown is visible. */
    private val countdownTick = Runnable { tickCountdown() }

    private fun diag(event: String) = DiagLog.add(this, event)

    private fun tickCountdown() {
        if (!autoSendArmed || flow.state !is DictationState.Confirm) return
        render(force = true)
        main.postDelayed(countdownTick, 1_000L)
    }
    private val deferredRender = Runnable {
        renderPending = false
        render()
    }

    override fun onCreate() {
        super.onCreate()
        XiaomiRuntime.serviceCreated(this, nexusClient)
        // Load the small queue tail now, so page answers never touch the disk.
        XiaomiRuntime.queue(this).warm()
        XiaomiRuntime.sender(this).history()
    }

    override fun onDestroy() {
        abandonSpeech()
        main.removeCallbacksAndMessages(null)
        XiaomiRuntime.serviceDestroyed(nexusClient)
        super.onDestroy()
    }

    // ---- Immersion: dictation ----------------------------------------------------------------

    /** Every open type (launcher pick, assist hand-over, composer tool) starts a fresh dictation. */
    override fun onNexusOpen() {
        diag("open")
        openDictation()
    }

    private fun openDictation() {
        // Open is re-entrant: reset everything and show again.
        abandonSpeech()
        main.removeCallbacks(autoClose)
        sendAttempt++
        flow.reset()
        surface = nexusSurfaceSession(SURFACE_ID)?.also { session ->
            session.onRejected = { code ->
                // Another plugin holds the HUD: give up quietly, never retry-loop.
                diag("surface rejected code=$code")
                main.post {
                    abandonSpeech()
                    flow.reset()
                    surfaceShown = false
                }
            }
        }
        surfaceShown = false
        startListening()
    }

    private fun startListening() {
        abandonSpeech()
        main.removeCallbacks(autoClose)
        flow.beginListening()
        val client = nexusClient
        if (client == null || !client.isApproved) {
            flow.onStartResult(NexusSdkResult.NOT_REGISTERED)
            render(force = true)
            return
        }
        if (!client.hasCapability(PluginCapability.STT)) {
            flow.onStartResult(NexusSdkResult.CAPABILITY_NOT_GRANTED)
            render(force = true)
            return
        }
        render(force = true)
        // One session object for the service's lifetime: the client holds a single speech
        // session, and an abandoned attempt still pending is adopted by this start.
        val session = speech ?: nexusSpeechSession(speechCallbacks)?.also { speech = it }
        wantSpeech = true
        val result = session?.start(language = LANGUAGE)
        diag("speech start result=$result")
        if (result != NexusSdkResult.SENT) {
            wantSpeech = false
            if (flow.onStartResult(result)) render(force = true)
        }
    }

    private val speechCallbacks = object : NexusSpeechCallbacks {
        override fun onSpeechStarted(realtime: Boolean) {
            if (!wantSpeech) {
                // An attempt abandoned while its start was pending: end it now.
                speech?.stop()
                return
            }
            diag("speech started realtime=$realtime")
        }

        override fun onSpeechState(state: NexusSpeechState) {
            if (wantSpeech && flow.onSpeechState(state)) render()
        }

        override fun onSpeechPartial(text: String) {
            // Never log transcript text.
            if (wantSpeech && flow.onPartial(text)) render()
        }

        override fun onSpeechFinal(text: String) {
            if (wantSpeech && flow.onFinal(text)) {
                render(force = true)
                armAutoSendIfConfirming()
            }
        }

        override fun onSpeechStopped(reason: NexusSpeechStopReason, error: NexusSpeechError?) {
            if (!wantSpeech) return
            wantSpeech = false
            diag("speech stopped reason=$reason kind=${error?.kind}")
            if (flow.onStopped(reason)) {
                render(force = true)
                armAutoSendIfConfirming()
            }
        }
    }

    /** Drops the current attempt; its late callbacks are ignored, a pending start is stopped. */
    private fun abandonSpeech() {
        wantSpeech = false
        speech?.stop()
    }

    override fun onNexusInput(event: NexusInputEvent) {
        if (event.action != KeyEvent.ACTION_DOWN) return
        diag("input key=${event.keyCode} state=${flow.state.javaClass.simpleName}")
        val effect = when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> flow.tap()
            KeyEvent.KEYCODE_BACK -> flow.back()
            else -> return
        }
        when (effect) {
            DictationEffect.NONE -> Unit
            DictationEffect.RENDER -> {
                disarmAutoSend() // BACK on confirm → cancelled
                render(force = true)
            }
            DictationEffect.START_LISTENING -> startListening()
            DictationEffect.SEND, DictationEffect.RETRY_SEND -> send()
            DictationEffect.CANCEL_AND_CLOSE -> {
                abandonSpeech()
                closeSurface()
            }
            DictationEffect.CLOSE -> closeSurface()
        }
    }

    /** Confirm → 送出中… → 已送出 (auto-close) or one plain error with one retry. Never retries by itself. */
    /** Arms the confirm countdown once per confirm screen, whatever the reader update answered. */
    private fun armAutoSendIfConfirming() {
        if (flow.state !is DictationState.Confirm || autoSendArmed) return
        autoSendArmed = true
        autoSendDueAt = SystemClock.elapsedRealtime() + AUTO_SEND_SECONDS * 1_000L
        main.postDelayed(autoSend, AUTO_SEND_SECONDS * 1_000L)
        main.postDelayed(countdownTick, 1_000L)
        diag("auto-send armed")
        render(force = true)
    }

    private fun disarmAutoSend() {
        if (autoSendArmed) diag("auto-send disarmed state=${flow.state.javaClass.simpleName}")
        main.removeCallbacks(countdownTick)
        main.removeCallbacks(autoSend)
        autoSendArmed = false
    }

    private fun send() {
        disarmAutoSend()
        val text = flow.textToSend ?: return
        if (!flow.onSending()) return
        render(force = true)
        if (flow.state !is DictationState.Sending) return // over the limit: TOO_LONG is showing
        val attempt = ++sendAttempt
        XiaomiRuntime.sender(this).send(text) { outcome ->
            if (attempt != sendAttempt || flow.state !is DictationState.Sending) return@send
            when (outcome) {
                is SendOutcome.Sent -> {
                    flow.onSent(outcome.clock, if (outcome.mock) "本機假佇列（未連網）" else null)
                    render(force = true)
                    main.postDelayed(autoClose, AUTO_CLOSE_MS)
                }
                is SendOutcome.Failed -> {
                    flow.onSendFailed(outcome.problem)
                    render(force = true)
                }
            }
        }
    }

    /** Hiding the last visible surface is the self-close; the hub then delivers PLUGIN_CLOSE. */
    private fun closeSurface() {
        sendAttempt++ // a send still in flight must not re-show the surface
        disarmAutoSend()
        main.removeCallbacks(autoClose)
        main.removeCallbacks(deferredRender)
        renderPending = false
        surface?.hide()
        surfaceShown = false
    }

    override fun onNexusClose() {
        diag("close state=${flow.state.javaClass.simpleName}")
        abandonSpeech()
        sendAttempt++
        disarmAutoSend()
        main.removeCallbacks(autoClose)
        main.removeCallbacks(deferredRender)
        renderPending = false
        flow.reset()
        surface?.hide()
        surface = null
        surfaceShown = false
    }

    /** Partials are throttled to about four renders a second; state changes render at once. */
    private fun render(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRenderAt < RENDER_INTERVAL_MS) {
            if (!renderPending) {
                renderPending = true
                main.postDelayed(deferredRender, RENDER_INTERVAL_MS - (now - lastRenderAt))
            }
            return
        }
        main.removeCallbacks(deferredRender)
        renderPending = false
        lastRenderAt = now
        val session = surface ?: return
        val base = flow.screen()
        val screen = if (base.key == "confirm" && autoSendArmed) {
            val left = ((autoSendDueAt - SystemClock.elapsedRealtime() + 999) / 1_000).coerceIn(1, AUTO_SEND_SECONDS.toLong())
            base.copy(footer = "${left} 秒後自動送出 · 點一下＝立即送出 · BACK＝取消／重說")
        } else base
        val segments = buildList {
            add(NexusReaderSegment(NexusReaderSegmentKind.HEADER, screen.header, emphasis = true))
            screen.body?.let { add(NexusReaderSegment(NexusReaderSegmentKind.PROSE, it.take(MAX_SEGMENT_CHARS))) }
            screen.aside?.let { add(NexusReaderSegment(NexusReaderSegmentKind.ASIDE, it)) }
        }
        val reader = NexusReader(
            title = "小蜜",
            footer = screen.footer,
            contentKey = "xiaomi-${screen.key}",
            handlesBack = true,
            segments = segments,
            anchor = NexusReaderAnchor.TOP,
        )
        val result = if (surfaceShown) session.updateReader(reader) else session.showReader(reader)
        if (screen.key != lastDiagScreen) {
            lastDiagScreen = screen.key
            diag("screen ${screen.key} result=$result")
        }
        if (result == NexusSdkResult.SENT) {
            surfaceShown = true
        } else {
            diag("reader ${if (surfaceShown) "update" else "show"} result=$result")
            if (result == NexusSdkResult.SURFACE_BUSY) abandonSpeech()
        }
    }

    // ---- Pages, registration, activity -------------------------------------------------------

    override fun onNexusPageRequest(request: NexusPageRequest): NexusPage = pages.request(request)

    override fun onNexusPageAction(action: NexusPageAction): NexusPageResult = pages.action(action)

    override fun onNexusPageClosed(closed: NexusPageClosed) = pages.closed(closed)

    override fun onNexusRegistrationState(result: Int) {
        diag("registration result=$result")
        XiaomiRuntime.registrationChanged(this, result)
    }

    override fun onNexusActivityClosed(reason: String) {
        diag("activity closed reason=$reason")
        XiaomiRuntime.activityClosed(reason)
    }

    override fun onNexusMessage(path: String, id: String, payload: JSONObject) {
        if (path == BusPaths.ERROR && payload.optString("code") == ActivitySurfaceContract.ERROR_ACTIVITY_DISABLED) {
            XiaomiRuntime.activityDisabledByNexus()
        }
    }

    private companion object {
        const val TAG = "XiaomiPlugin"
        const val SURFACE_ID = "dictation"
        const val LANGUAGE = "zh-hant"
        const val AUTO_CLOSE_MS = 2_000L
        const val RENDER_INTERVAL_MS = 250L
        const val MAX_SEGMENT_CHARS = 4_000
    }
}
