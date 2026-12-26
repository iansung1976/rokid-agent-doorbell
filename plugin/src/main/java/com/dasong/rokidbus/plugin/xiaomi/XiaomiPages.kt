package com.dasong.rokidbus.plugin.xiaomi

import com.anezium.rokidbus.client.plugin.NexusActionType
import com.anezium.rokidbus.client.plugin.NexusPage
import com.anezium.rokidbus.client.plugin.NexusPageAction
import com.anezium.rokidbus.client.plugin.NexusPageActionKind
import com.anezium.rokidbus.client.plugin.NexusPageActionMode
import com.anezium.rokidbus.client.plugin.NexusPageActionSpec
import com.anezium.rokidbus.client.plugin.NexusPageClosed
import com.anezium.rokidbus.client.plugin.NexusPageRequest
import com.anezium.rokidbus.client.plugin.NexusPageResult
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.ConversationComposer
import com.anezium.rokidbus.shared.ConversationMessage
import com.anezium.rokidbus.shared.ConversationMessageStatus
import com.anezium.rokidbus.shared.ConversationRole
import com.anezium.rokidbus.shared.PageBody
import com.anezium.rokidbus.shared.PageRow
import com.anezium.rokidbus.shared.PageTarget

/**
 * The plugin's two launcher pages, answered from memory on the main thread:
 *  - `xiaomi:main` — what the Applications row and a favourite open (pages plugins open their
 *    main page, not the immersion): one row starts the zh-hant dictation immersion, one opens
 *    the conversation page.
 *  - `xiaomi:chat` — a conversation with the hub composer (Dictate / Type / Send); the ongoing
 *    activity's destination. Send goes through the same [CommandSender] as the glasses flow.
 *
 * A page action has eight seconds; a real-queue send can take up to about 15. So the mock modes
 * answer at once, and the real queue answers `done` with a live "送出中…"
 * revision, then publishes the result as a newer live revision against the current request
 * (the SDK's documented pattern for slow work). If the page is gone by then, the result simply
 * shows the next time it opens.
 */
internal class XiaomiPages(
    private val sender: () -> CommandSender,
    private val launcherInteractive: () -> Boolean,
    private val publish: (NexusPageRequest, NexusPage) -> NexusSdkResult?,
) {
    private var revision = 0L
    private var chatRequest: NexusPageRequest? = null

    private fun nextRevision(floor: Long?): Long {
        revision = maxOf(revision, floor ?: 0L) + 1
        return revision
    }

    fun request(request: NexusPageRequest): NexusPage = when (request.pageId) {
        XiaomiRuntime.MAIN_PAGE -> mainPage(nextRevision(request.minimumRevision))
        XiaomiRuntime.CHAT_PAGE -> {
            chatRequest = request
            chatPage(nextRevision(request.minimumRevision))
        }
        else -> NexusPage.Unavailable
    }

    fun closed(closed: NexusPageClosed) {
        val current = chatRequest ?: return
        if (closed.pageId == current.pageId && closed.frameIndex == current.frameIndex &&
            closed.sessionGeneration == current.sessionGeneration
        ) {
            chatRequest = null
        }
    }

    fun action(action: NexusPageAction): NexusPageResult = when {
        action.pageId == XiaomiRuntime.CHAT_PAGE && action.actionId == ACTION_SEND -> send(action)
        action.pageId == XiaomiRuntime.CHAT_PAGE && action.actionId == ACTION_RETRY -> retry(action)
        // The IMMERSION action is launched by the hub itself; nothing to do if it is also delivered.
        action.actionId == ACTION_DICTATE -> NexusPageResult.done()
        else -> NexusPageResult.rejected()
    }

    private fun send(action: NexusPageAction): NexusPageResult {
        if (action.mode != NexusPageActionMode.COMPOSE) return NexusPageResult.rejected()
        val text = action.text?.trim().orEmpty()
        if (text.isEmpty()) return NexusPageResult.rejected("沒有內容", NexusPageResult.CODE_NOT_SENT)
        return dispatch(text, action.revision)
    }

    private fun retry(action: NexusPageAction): NexusPageResult {
        val text = retryableText() ?: return NexusPageResult.rejected("沒有可以重試的指令")
        return dispatch(text, action.revision)
    }

    private fun dispatch(text: String, actedOn: Long): NexusPageResult {
        if (!CommandEnvelope.withinLimit(text)) {
            return NexusPageResult.rejected(DictationProblem.TOO_LONG.message, NexusPageResult.CODE_NOT_SENT)
        }
        val sender = sender()
        if (sender.mode().isMock) {
            return when (val outcome = sender.sendMockNow(text)) {
                is SendOutcome.Sent -> NexusPageResult.done(
                    message = "已送出 ${outcome.clock}",
                    replacement = chatPage(nextRevision(actedOn)),
                )
                is SendOutcome.Failed -> NexusPageResult.rejected(outcome.problem.message, NexusPageResult.CODE_NOT_SENT)
            }
        }
        sender.send(text) { publishChat() }
        return NexusPageResult.done(message = "送出中…", replacement = chatPage(nextRevision(actedOn)))
    }

    /** A newer live revision for the page the wearer is looking at, if it is still there. */
    private fun publishChat() {
        val request = chatRequest ?: return
        publish(request, chatPage(nextRevision(request.minimumRevision)))
    }

    private fun retryableText(): String? = sender().history().lastOrNull()
        ?.takeIf { it.status == ChatEntry.Status.FAILED && it.problem?.retry == RetryKind.RESEND }
        ?.text

    private fun mainPage(revision: Long): NexusPage.Content {
        val sender = sender()
        val lastLine = sender.lastSentClock()?.let { "最近送出 $it" } ?: "還沒有送出過指令"
        val modeLine = if (sender.mode().isMock) "目前：手機本機假佇列（未連網）" else "目前：正式佇列"
        val rows = buildList {
            add(
                PageRow(
                    id = "dictate",
                    label = "對小蜜說話",
                    sub = "講完 3 秒自動送出",
                    target = PageTarget.Action(ACTION_DICTATE),
                ),
            )
            // 0.2.6: the chat-page row (Nexus's own Dictate/Type/Send, no auto-send) was removed at
            // the wearer's request so the dictation entry is the first and only row.
        }
        return NexusPage.Content(
            revision = revision,
            title = "小蜜",
            body = PageBody.Commands(items = rows, text = "$lastLine\n$modeLine"),
            actions = listOf(NexusPageActionSpec(ACTION_DICTATE, "對小蜜說話", kind = NexusPageActionKind.IMMERSION)),
        )
    }

    private fun chatPage(revision: Long): NexusPage.Content {
        if (!launcherInteractive()) {
            return NexusPage.Content(
                revision = revision,
                title = "小蜜",
                body = PageBody.Summary(
                    primary = "對話頁需要較新的 Nexus",
                    text = "請改用「對小蜜說話」。",
                ),
            )
        }
        val sender = sender()
        val history = sender.history().takeLast(CHAT_HISTORY).flatMap { entry ->
            listOf(
                ConversationMessage(
                    id = "q-${entry.id}",
                    role = ConversationRole.OURS,
                    text = entry.text.take(MAX_MESSAGE_CHARS),
                    status = if (entry.status == ChatEntry.Status.SENT) {
                        ConversationMessageStatus.HANDED_OFF
                    } else {
                        ConversationMessageStatus.UNCONFIRMED
                    },
                ),
                ConversationMessage(
                    id = "s-${entry.id}",
                    role = ConversationRole.RECEIVED,
                    text = statusLine(entry),
                    sender = "小蜜佇列",
                ),
            )
        }
        val intro = ConversationMessage(
            id = "intro",
            role = ConversationRole.RECEIVED,
            text = if (sender.mode().isMock) {
                "小蜜在這裡。按 Dictate 說話、確認後 Send。（目前只寫手機本機假佇列）"
            } else {
                "小蜜在這裡。按 Dictate 說話、確認後 Send，會送到小蜜的佇列。"
            },
            sender = "小蜜",
        )
        val actions = buildList {
            add(NexusPageActionSpec(ACTION_SEND, "送出", typed = NexusActionType.ComposeSend))
            if (retryableText() != null) add(NexusPageActionSpec(ACTION_RETRY, "重試送出"))
        }
        return NexusPage.Content(
            revision = revision,
            title = "小蜜",
            body = PageBody.Conversation(
                threadKey = THREAD_KEY,
                messages = listOf(intro) + history,
                composer = ConversationComposer(
                    recipient = "小蜜",
                    sendActionId = ACTION_SEND,
                    maxChars = MAX_COMPOSE_CHARS,
                    replyable = true,
                ),
            ),
            actions = actions,
            // Live, so a slow real-queue send can publish its result while the page is visible.
            live = true,
        )
    }

    private fun statusLine(entry: ChatEntry): String = when (entry.status) {
        ChatEntry.Status.SENDING -> "送出中…"
        ChatEntry.Status.SENT -> if (entry.mock) "已存入本機假佇列 ${entry.clock.orEmpty()}" else "已送出 ${entry.clock.orEmpty()}"
        ChatEntry.Status.FAILED -> "${entry.problem?.header ?: "沒有送出"}：${entry.problem?.message.orEmpty()}"
    }.trim()

    companion object {
        const val ACTION_DICTATE = "dictate"
        const val ACTION_SEND = "send"
        const val ACTION_RETRY = "retry"
        const val THREAD_KEY = "xiaomi-queue"
        const val CHAT_HISTORY = 10
        const val MAX_COMPOSE_CHARS = 1_000
        const val MAX_MESSAGE_CHARS = 2_000
    }
}
