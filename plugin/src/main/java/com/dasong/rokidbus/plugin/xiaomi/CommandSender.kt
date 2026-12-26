package com.dasong.rokidbus.plugin.xiaomi

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Where a confirmed command goes. */
internal enum class SendMode(val label: String) {
    ENDPOINT("正式佇列（Apps Script）"),
    MOCK_FORCED("假佇列（本機檔案，手動選擇）"),
    MOCK_UNCONFIGURED("假佇列（本機檔案；設好網址和密鑰後自動改用正式佇列）"),
    ;

    val isMock: Boolean get() = this != ENDPOINT

    companion object {
        /** The real queue by default once a valid URL and a secret are set, unless mock is forced. */
        fun resolve(forceMock: Boolean, endpoint: String?, hasSecret: Boolean): SendMode = when {
            forceMock -> MOCK_FORCED
            endpoint != null && QueueEndpoint.normalize(endpoint) != null && hasSecret -> ENDPOINT
            else -> MOCK_UNCONFIGURED
        }
    }
}

internal sealed interface SendOutcome {
    data class Sent(val id: String, val clock: String, val mock: Boolean) : SendOutcome
    data class Failed(val problem: DictationProblem) : SendOutcome
}

/** The queue settings on the phone. The endpoint URL is not a secret: security rests on the HMAC. */
internal class QueueSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var endpoint: String?
        get() = prefs.getString(KEY_ENDPOINT, null)
        set(value) {
            prefs.edit().apply { if (value == null) remove(KEY_ENDPOINT) else putString(KEY_ENDPOINT, value) }.apply()
        }

    var forceMock: Boolean
        get() = prefs.getBoolean(KEY_FORCE_MOCK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FORCE_MOCK, value).apply()
        }

    /** created_at/received_at of the newest accepted command (no text). */
    var lastSentAt: String?
        get() = prefs.getString(KEY_LAST_SENT_AT, null)
        set(value) {
            prefs.edit().putString(KEY_LAST_SENT_AT, value).apply()
        }

    private companion object {
        // Same file as the Keep in activities preference.
        const val PREFS = "xiaomi_settings"
        const val KEY_ENDPOINT = "queue_endpoint"
        const val KEY_FORCE_MOCK = "queue_force_mock"
        const val KEY_LAST_SENT_AT = "queue_last_sent_at"
    }
}

/** One line of the conversation page's history. Lives in memory only for the real queue. */
internal data class ChatEntry(
    val id: String,
    val text: String,
    val status: Status,
    val clock: String? = null,
    val problem: DictationProblem? = null,
    val mock: Boolean = false,
) {
    enum class Status { SENDING, SENT, FAILED }
}

/**
 * Sends one confirmed command along the current [SendMode]: the mock file, or a signed
 * HTTPS POST to the Apps Script queue. Glasses and the conversation page share this one path.
 * The network call runs on one background thread; results come back on the main thread.
 * Text and secret are never logged.
 */
internal class CommandSender(
    context: Context,
    private val mock: MockQueue,
    private val pluginVersion: String,
    private val client: QueueClient = QueueClient(),
) {
    private val appContext = context.applicationContext
    val settings = QueueSettings(appContext)
    val secrets = SecretStore(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xiaomi-queue").apply { isDaemon = true }
    }

    private var history: MutableList<ChatEntry>? = null
    /** The last envelope that ended ambiguously or failed, reused by a manual retry of the same text. */
    @Volatile private var lastUnconfirmed: Pending? = null

    private class Pending(val text: String, val signed: CommandEnvelope.Signed, val builtAtMs: Long)

    fun mode(): SendMode = SendMode.resolve(settings.forceMock, settings.endpoint, secrets.hasSecret())

    /** Newest last, at most [HISTORY_LIMIT]. Main thread. */
    fun history(): List<ChatEntry> = historyList().toList()

    /** HH:MM:SS of the last accepted command, or null. */
    fun lastSentClock(): String? =
        historyList().lastOrNull { it.status == ChatEntry.Status.SENT }?.clock
            ?: settings.lastSentAt?.let(QueueCommand::clockOf)

    /** The synchronous path, used for the mock modes. Main thread. */
    fun sendMockNow(raw: String): SendOutcome {
        val text = TranscriptCleaner.clean(raw)
        if (!CommandEnvelope.withinLimit(text)) return SendOutcome.Failed(DictationProblem.TOO_LONG)
        val entry = mock.append(text, Instant.now())
        if (entry == null) {
            Log.w(TAG, "mock queue write failed")
            return SendOutcome.Failed(DictationProblem.QUEUE_FAILED)
        }
        Log.i(TAG, "queued command (mock) id=${entry.id}")
        val clock = QueueCommand.clockOf(entry.createdAt) ?: ""
        settings.lastSentAt = entry.createdAt
        record(ChatEntry(entry.id, text, ChatEntry.Status.SENT, clock, mock = true))
        return SendOutcome.Sent(entry.id, clock, mock = true)
    }

    /** Sends [text] along the current mode; [onDone] runs once on the main thread. */
    fun send(raw: String, onDone: (SendOutcome) -> Unit) {
        // Insurance: collapse cumulative-partial chains on every path, including the chat page.
        val text = TranscriptCleaner.clean(raw)
        if (!CommandEnvelope.withinLimit(text)) {
            main.post { onDone(SendOutcome.Failed(DictationProblem.TOO_LONG)) }
            return
        }
        val mode = mode()
        if (mode.isMock) {
            val outcome = sendMockNow(text)
            main.post { onDone(outcome) }
            return
        }
        val endpoint = settings.endpoint
        val localId = "pending-${SystemClock.elapsedRealtimeNanos()}"
        record(ChatEntry(localId, text, ChatEntry.Status.SENDING))
        worker.execute {
            val secret = secrets.read()
            val outcome: SendOutcome
            var acceptedAt: String? = null
            if (secret == null || endpoint == null) {
                outcome = SendOutcome.Failed(DictationProblem.NOT_CONFIGURED)
            } else {
                // The server is idempotent per id: resending the same signed envelope can never create
                // a second command. So a retry of the same text reuses the earlier envelope while it is
                // fresh, and an ambiguous first try (timeout / server error) is confirmed by one resend.
                val nowMs = SystemClock.elapsedRealtime()
                val reuse = lastUnconfirmed?.takeIf { it.text == text && nowMs - it.builtAtMs < QueueClient.REUSE_ID_MS }
                val signed = reuse?.signed ?: CommandEnvelope.build(text, secret, Instant.now(), pluginVersion)
                val builtAt = reuse?.builtAtMs ?: nowMs
                val started = SystemClock.elapsedRealtime()
                var result = client.submit(endpoint, signed.body)
                Log.i(TAG, "send id=${signed.id} reuse=${reuse != null} result=${result.javaClass.simpleName} ms=${SystemClock.elapsedRealtime() - started}")
                if (result is QueueResult.Timeout || result is QueueResult.ServerError) {
                    val confirmStarted = SystemClock.elapsedRealtime()
                    result = client.submit(endpoint, signed.body, QueueClient.CONFIRM_DEADLINE_MS)
                    Log.i(TAG, "confirm id=${signed.id} result=${result.javaClass.simpleName} ms=${SystemClock.elapsedRealtime() - confirmStarted}")
                }
                lastUnconfirmed = if (result is QueueResult.Accepted) null else Pending(text, signed, builtAt)
                outcome = when (result) {
                    is QueueResult.Accepted -> {
                        acceptedAt = result.receivedAt ?: signed.createdAt
                        SendOutcome.Sent(signed.id, QueueCommand.clockOf(acceptedAt) ?: "", mock = false)
                    }
                    else -> SendOutcome.Failed(result.problem() ?: DictationProblem.SERVER_ERROR)
                }
            }
            main.post {
                acceptedAt?.let { settings.lastSentAt = it }
                replace(localId) { entry ->
                    when (outcome) {
                        is SendOutcome.Sent -> entry.copy(id = outcome.id, status = ChatEntry.Status.SENT, clock = outcome.clock)
                        is SendOutcome.Failed -> entry.copy(status = ChatEntry.Status.FAILED, problem = outcome.problem)
                    }
                }
                onDone(outcome)
            }
        }
    }

    /** 測試連線: a token-less ping; nothing sensitive leaves the phone. [onDone] on main. */
    fun testConnection(endpoint: String, onDone: (QueueResult, Long) -> Unit) {
        worker.execute {
            val started = SystemClock.elapsedRealtime()
            val result = client.testConnection(endpoint)
            val elapsed = SystemClock.elapsedRealtime() - started
            Log.i(TAG, "test connection result=${result.javaClass.simpleName} ms=$elapsed")
            main.post { onDone(result, elapsed) }
        }
    }

    private fun historyList(): MutableList<ChatEntry> = history ?: mock.recent()
        .takeLast(HISTORY_LIMIT)
        .map { ChatEntry(it.id, it.text, ChatEntry.Status.SENT, QueueCommand.clockOf(it.createdAt), mock = true) }
        .toMutableList()
        .also { history = it }

    private fun record(entry: ChatEntry) {
        val list = historyList()
        list += entry
        while (list.size > HISTORY_LIMIT) list.removeAt(0)
    }

    private fun replace(id: String, transform: (ChatEntry) -> ChatEntry) {
        val list = historyList()
        val index = list.indexOfFirst { it.id == id }
        if (index >= 0) list[index] = transform(list[index])
    }

    private companion object {
        const val TAG = "XiaomiPlugin"
        const val HISTORY_LIMIT = 20
    }
}
