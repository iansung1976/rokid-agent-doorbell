package com.dasong.rokidbus.plugin.xiaomi

import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSpeechState
import com.anezium.rokidbus.client.plugin.NexusSpeechStopReason

/** What tap does on an error screen: listen again, or send the same confirmed text again. */
internal enum class RetryKind { REDICTATE, RESEND }

/** Why a dictation or a send could not go on, with the plain sentence the wearer reads. */
internal enum class DictationProblem(
    val message: String,
    val header: String = "沒辦法聽寫",
    val retry: RetryKind = RetryKind.REDICTATE,
) {
    NOT_GRANTED("小蜜還沒被允許使用語音辨識。請在手機 Nexus → Settings → Plugin access 核准「Speech to text」。"),
    NOT_REGISTERED("小蜜還沒連上 Nexus，請稍候再試。"),
    BUSY("麥克風正被別的功能使用中（其他外掛或語音測試），請稍後再試。"),
    NO_SPEECH("沒有聽到聲音。"),
    LINK_LOST("眼鏡和手機的連線中斷了。"),
    NOT_READY("語音辨識還沒準備好。請確認 Nexus 的 Speech 設定已有 API key。"),
    ERROR("語音辨識出錯了。"),
    QUEUE_FAILED("寫入本機佇列失敗，這句沒有送出。", "沒有送出", RetryKind.RESEND),

    // The real queue.
    TOO_LONG("超過 1,000 字，請重說", "太長了"),
    NO_NETWORK("手機沒有網路，這句沒有送出。", "沒有送出", RetryKind.RESEND),
    TIMEOUT("等了很久都沒有回應，已自動確認過一次仍不確定。重試很安全：已收到的不會重複。", "不確定是否送出", RetryKind.RESEND),
    REJECTED("送出被拒，請檢查密鑰設定", "沒有送出", RetryKind.RESEND),
    CLOCK("手機時間不準（差超過 5 分鐘）。請把手機設成自動校時再重試。", "沒有送出", RetryKind.RESEND),
    NEEDS_LOGIN("佇列網址要求登入。請把 Apps Script 部署的存取權設成「任何人」。", "沒有送出", RetryKind.RESEND),
    SERVER_ERROR("佇列伺服器沒有正常回應，這句可能沒有送出。", "不確定是否送出", RetryKind.RESEND),
    NOT_CONFIGURED("還沒設定佇列網址或密鑰。請到手機 Nexus → 小蜜設定。", "沒有送出", RetryKind.RESEND),
}

internal sealed interface DictationState {
    data object Idle : DictationState
    data class Listening(val partial: String = "", val processing: Boolean = false) : DictationState
    data class Confirm(val text: String) : DictationState
    data class Sending(val text: String) : DictationState
    data class Sent(val clock: String, val note: String? = null) : DictationState
    data object Cancelled : DictationState
    /** [text] is kept only for problems retried by resending the same confirmed text. */
    data class Failed(val problem: DictationProblem, val text: String? = null) : DictationState
}

/** What the service must do after an input. */
internal enum class DictationEffect {
    NONE,
    RENDER,
    START_LISTENING,
    SEND,
    RETRY_SEND,
    CANCEL_AND_CLOSE,
    CLOSE,
}

/** What the reader surface shows for a state. */
internal data class DictationScreen(
    val key: String,
    val header: String,
    val body: String?,
    val aside: String?,
    val footer: String,
)

/**
 * The glasses flow, free of Android: listen → confirm → send, with plain errors and one retry per
 * tap (never a loop). The reader surface forwards only tap (ENTER) and BACK, so:
 *  - confirm: tap = 送出, BACK = 取消 (then tap = 重說, BACK = 離開);
 *  - sending: wait; BACK = 離開 (the request finishes on its own, its answer is dropped);
 *  - error: tap = 重試 (listen again, or resend the same text for send errors), BACK = 離開.
 * Over [CommandEnvelope.MAX_CODE_POINTS] the text never reaches the confirm step.
 * Transcript text lives only in this object and the queue file; it is never logged.
 */
/** Seconds the confirm screen waits before sending on its own. */
internal const val AUTO_SEND_SECONDS = 3

internal class DictationFlow {
    var state: DictationState = DictationState.Idle
        private set

    private var finalText: String? = null

    fun beginListening() {
        finalText = null
        state = DictationState.Listening()
    }

    fun reset() {
        finalText = null
        state = DictationState.Idle
    }

    /** The answer to `NexusSpeechSession.start`, or null when no session could be created. */
    fun onStartResult(result: NexusSdkResult?): Boolean {
        if (state !is DictationState.Listening) return false
        val problem = when (result) {
            NexusSdkResult.SENT -> return false
            NexusSdkResult.CAPABILITY_NOT_GRANTED -> DictationProblem.NOT_GRANTED
            NexusSdkResult.NOT_REGISTERED, null -> DictationProblem.NOT_REGISTERED
            NexusSdkResult.CAPABILITY_NOT_AVAILABLE -> DictationProblem.NOT_READY
            else -> DictationProblem.ERROR
        }
        state = DictationState.Failed(problem)
        return true
    }

    fun fail(problem: DictationProblem) {
        state = DictationState.Failed(problem)
    }

    fun onSpeechState(speechState: NexusSpeechState): Boolean {
        val listening = state as? DictationState.Listening ?: return false
        val processing = speechState == NexusSpeechState.PROCESSING
        if (listening.processing == processing) return false
        state = listening.copy(processing = processing)
        return true
    }

    fun onPartial(text: String): Boolean {
        val listening = state as? DictationState.Listening ?: return false
        val shown = TranscriptCleaner.clean(text)
        if (listening.partial == shown) return false
        state = listening.copy(partial = shown)
        return true
    }

    fun onFinal(text: String): Boolean {
        if (state !is DictationState.Listening) return false
        val trimmed = TranscriptCleaner.clean(text)
        if (trimmed.isEmpty()) return false
        if (!CommandEnvelope.withinLimit(trimmed)) {
            finalText = null
            state = DictationState.Failed(DictationProblem.TOO_LONG)
            return true
        }
        finalText = trimmed
        state = DictationState.Confirm(trimmed)
        return true
    }

    fun onStopped(reason: NexusSpeechStopReason): Boolean {
        if (state !is DictationState.Listening) return false
        state = when (reason) {
            NexusSpeechStopReason.COMPLETED ->
                finalText?.let { DictationState.Confirm(it) } ?: DictationState.Failed(DictationProblem.NO_SPEECH)
            NexusSpeechStopReason.CANCELLED -> DictationState.Cancelled
            NexusSpeechStopReason.NO_SPEECH -> DictationState.Failed(DictationProblem.NO_SPEECH)
            NexusSpeechStopReason.LINK_LOST,
            NexusSpeechStopReason.DENIED_NO_LINK,
            -> DictationState.Failed(DictationProblem.LINK_LOST)
            NexusSpeechStopReason.REVOKED -> DictationState.Failed(DictationProblem.NOT_GRANTED)
            NexusSpeechStopReason.DENIED_BUSY -> DictationState.Failed(DictationProblem.BUSY)
            NexusSpeechStopReason.DENIED_NOT_READY -> DictationState.Failed(DictationProblem.NOT_READY)
            NexusSpeechStopReason.ERROR,
            NexusSpeechStopReason.DENIED_START_FAILED,
            NexusSpeechStopReason.DENIED_INVALID,
            -> DictationState.Failed(DictationProblem.ERROR)
        }
        return true
    }

    /** The text to send, only while confirming. */
    val pendingText: String?
        get() = (state as? DictationState.Confirm)?.text

    /** The text a tap would send: the confirmed text, or the text of a resendable failure. */
    val textToSend: String?
        get() = when (val current = state) {
            is DictationState.Confirm -> current.text
            is DictationState.Failed -> current.text?.takeIf { current.problem.retry == RetryKind.RESEND }
            else -> null
        }

    /** Confirm (or a resendable failure) → Sending; false when there is nothing to send. */
    fun onSending(): Boolean {
        val text = textToSend ?: return false
        if (!CommandEnvelope.withinLimit(text)) {
            state = DictationState.Failed(DictationProblem.TOO_LONG)
            return true
        }
        state = DictationState.Sending(text)
        return true
    }

    /** The send's failure; only while sending. Re-dictate problems drop the text. */
    fun onSendFailed(problem: DictationProblem): Boolean {
        val sending = state as? DictationState.Sending ?: return false
        state = DictationState.Failed(problem, sending.text.takeIf { problem.retry == RetryKind.RESEND })
        return true
    }

    fun onSent(clock: String, note: String? = null) {
        finalText = null
        state = DictationState.Sent(clock, note)
    }

    fun tap(): DictationEffect = when (state) {
        DictationState.Idle -> DictationEffect.START_LISTENING
        is DictationState.Listening -> DictationEffect.NONE
        is DictationState.Confirm -> DictationEffect.SEND
        is DictationState.Sending -> DictationEffect.NONE
        is DictationState.Sent -> DictationEffect.CLOSE
        DictationState.Cancelled -> DictationEffect.START_LISTENING
        is DictationState.Failed -> if (textToSend != null) DictationEffect.RETRY_SEND else DictationEffect.START_LISTENING
    }

    fun back(): DictationEffect = when (state) {
        is DictationState.Listening -> DictationEffect.CANCEL_AND_CLOSE
        is DictationState.Confirm -> {
            finalText = null
            state = DictationState.Cancelled
            DictationEffect.RENDER
        }
        else -> DictationEffect.CLOSE
    }

    fun screen(): DictationScreen = when (val current = state) {
        DictationState.Idle -> DictationScreen("idle", "小蜜", null, null, "點一下＝開始說話 · BACK＝離開")
        is DictationState.Listening -> DictationScreen(
            key = "listening",
            header = "小蜜聽著，說完自動停",
            body = current.partial.ifBlank { "…" },
            aside = if (current.processing) "⋯ 辨識中" else null,
            footer = "BACK＝取消",
        )
        is DictationState.Confirm -> DictationScreen(
            key = "confirm",
            header = "要送給小蜜嗎？",
            body = current.text,
            aside = null,
            footer = "${AUTO_SEND_SECONDS} 秒後自動送出 · 點一下＝立即送出 · BACK＝取消／重說",
        )
        is DictationState.Sending -> DictationScreen(
            key = "sending",
            header = "送出中…",
            body = current.text,
            aside = null,
            footer = "請稍候 · BACK＝離開",
        )
        is DictationState.Sent -> DictationScreen(
            key = "sent",
            header = "已送出 ${current.clock}",
            body = null,
            aside = listOfNotNull(current.note, "⋯ 2 秒後自動關閉").joinToString("\n"),
            footer = "點一下＝關閉",
        )
        DictationState.Cancelled -> DictationScreen(
            key = "cancelled",
            header = "已取消，沒有送出",
            body = null,
            aside = null,
            footer = "點一下＝重說 · BACK＝離開",
        )
        is DictationState.Failed -> DictationScreen(
            key = "failed-${current.problem.name.lowercase()}",
            header = current.problem.header,
            body = current.problem.message,
            aside = null,
            footer = when {
                textToSend != null -> "點一下＝重試送出 · BACK＝離開"
                current.problem == DictationProblem.TOO_LONG -> "點一下＝重說 · BACK＝離開"
                else -> "點一下＝重試 · BACK＝離開"
            },
        )
    }
}
