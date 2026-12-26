package com.dasong.rokidbus.plugin.xiaomi

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.anezium.rokidbus.client.PluginRegistrationResult
import com.anezium.rokidbus.client.plugin.NexusActivity
import com.anezium.rokidbus.client.plugin.NexusActivityActivation
import com.anezium.rokidbus.client.plugin.NexusActivityPreference
import com.anezium.rokidbus.client.plugin.NexusPageDestination
import com.anezium.rokidbus.client.plugin.NexusPluginClient
import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.shared.plugin.PluginCapability
import java.io.File

/** Where Keep in activities stands, for the settings screen. */
internal enum class ActivityStatus(val label: String) {
    OFF("關閉"),
    WAITING("等待 Nexus 連線…"),
    NOT_APPROVED("小蜜尚未在 Nexus 核准"),
    UNAVAILABLE("這副眼鏡／Nexus 不支援 activities"),
    NEEDS_NEWER_NEXUS("需要較新的 Nexus（launcher bundle）才能常駐"),
    SHOWN("已交給 Nexus，常駐在 Activities"),
    DISABLED_IN_NEXUS("已在 Nexus 關閉這個外掛的 activities"),
    CLOSED("Nexus 已移除卡片（重新連線時會再發布）"),
}

/**
 * The process's one meeting point: the plugin service's client, the mock queue, the sender, and the
 * Keep in activities publisher. The activity always goes out through the service's own client
 * (one registration of `xiaomi`); it is published only on real events — a new approved
 * registration or the user flipping the switch — never by polling.
 *
 * Main thread.
 */
internal object XiaomiRuntime {
    const val PLUGIN_ID = "xiaomi"
    const val SDK_CONTRACT = "sdk-v0.28.0"

    private val main = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<() -> Unit>()

    private var queue: MockQueue? = null
    private var sender: CommandSender? = null
    private var prefs: SharedPreferences? = null

    var client: NexusPluginClient? = null
        private set

    /** The last registration answer this process heard, or null before any. */
    var registrationResult: Int? = null
        private set

    var activityStatus: ActivityStatus = ActivityStatus.OFF
        private set

    /** The registration generation the current activity was started on; 0 when none stands. */
    private var activityGeneration = 0

    fun queue(context: Context): MockQueue = queue ?: MockQueue(
        File(File(context.applicationContext.filesDir, MockQueue.DIRECTORY), MockQueue.FILE_NAME),
        BuildConfig.VERSION_NAME,
    ).also { queue = it }

    /** The one send path (mock file or the Apps Script queue) for glasses and the conversation page. */
    fun sender(context: Context): CommandSender = sender
        ?: CommandSender(context, queue(context), BuildConfig.VERSION_NAME).also { sender = it }

    private fun prefs(context: Context): SharedPreferences = prefs
        ?: context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }

    private fun keep(context: Context) = NexusActivityPreference(prefs(context), KEY_KEEP)

    fun keepInActivities(context: Context): Boolean = keep(context).enabled

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    fun serviceCreated(context: Context, created: NexusPluginClient?) {
        client = created
        registrationResult = null
        activityGeneration = 0
        notifyListeners()
    }

    fun serviceDestroyed(destroyed: NexusPluginClient?) {
        if (client !== destroyed) return
        client = null
        registrationResult = null
        activityGeneration = 0
        notifyListeners()
    }

    fun registrationChanged(context: Context, result: Int) {
        registrationResult = result
        publish(context)
        notifyListeners()
    }

    /** The user flipped Keep in activities. Off owes the hub an end, even across a restart. */
    fun setKeepInActivities(context: Context, enabled: Boolean) {
        keep(context).enabled = enabled
        prefs(context).edit().putBoolean(KEY_END_PENDING, !enabled).apply()
        if (enabled) activityGeneration = 0
        publish(context)
        notifyListeners()
    }

    fun activityClosed(reason: String) {
        activityGeneration = 0
        activityStatus = ActivityStatus.CLOSED
        notifyListeners()
    }

    fun activityDisabledByNexus() {
        activityGeneration = 0
        activityStatus = ActivityStatus.DISABLED_IN_NEXUS
        notifyListeners()
    }

    private fun publish(context: Context) {
        val enabled = keep(context).enabled
        val endPending = prefs(context).getBoolean(KEY_END_PENDING, false)
        val current = client
        if (current == null || registrationResult == null) {
            activityStatus = if (enabled) ActivityStatus.WAITING else ActivityStatus.OFF
            return
        }
        if (!current.isApproved) {
            activityStatus = if (enabled) ActivityStatus.NOT_APPROVED else ActivityStatus.OFF
            return
        }
        if (!current.hasCapability(PluginCapability.SURFACES) || !current.supportsActivitySurface) {
            activityStatus = if (enabled) ActivityStatus.UNAVAILABLE else ActivityStatus.OFF
            return
        }
        if (!enabled) {
            if (endPending || activityGeneration != 0) {
                val result = current.endActivity()
                if (result == NexusSdkResult.SENT || result == NexusSdkResult.CAPABILITY_NOT_AVAILABLE) {
                    prefs(context).edit().putBoolean(KEY_END_PENDING, false).apply()
                    activityGeneration = 0
                }
            }
            activityStatus = ActivityStatus.OFF
            return
        }
        if (!current.supportsLauncherInteractive()) {
            // Without the launcher bundle nothing can outlive the plugin or open the conversation page.
            activityStatus = ActivityStatus.NEEDS_NEWER_NEXUS
            return
        }
        val generation = current.registrationGeneration
        if (activityGeneration == generation && activityStatus == ActivityStatus.SHOWN) return
        val entry = keep(context).retained(ACTIVITY) ?: return
        val result = current.startActivity(entry)
        if (result == NexusSdkResult.SENT) {
            activityGeneration = generation
            activityStatus = ActivityStatus.SHOWN
        } else {
            activityStatus = ActivityStatus.WAITING
        }
    }

    /** One status line for Speech to text approval. */
    fun sttStatus(): String {
        val current = client ?: return "未連線（開著這個畫面時會嘗試連 Nexus）"
        return when (registrationResult) {
            null -> "連線中…"
            PluginRegistrationResult.APPROVED ->
                if (current.hasCapability(PluginCapability.STT)) "已核准 ✓" else "小蜜已核准，但「Speech to text」尚未核准"
            PluginRegistrationResult.PENDING_USER_APPROVAL -> "待核准：Nexus → Settings → Plugin access"
            PluginRegistrationResult.DENIED -> "已被拒絕／停用（Nexus → Plugin access）"
            PluginRegistrationResult.INVALID_DESCRIPTOR -> "Nexus 判定外掛描述無效（開 Developer details 看原因）"
            PluginRegistrationResult.IDENTITY_MISMATCH -> "簽章／身分不符（換過 key？需重新核准）"
            PluginRegistrationResult.UNSUPPORTED_API -> "Nexus 版本不支援 API 3"
            else -> "連不上 Nexus（是否已安裝 Rokid Nexus？）"
        }
    }

    private fun notifyListeners() {
        main.post { listeners.toList().forEach { it() } }
    }

    private const val PREFS = "xiaomi_settings"
    private const val KEY_KEEP = "keep_in_activities"
    private const val KEY_END_PENDING = "activity_end_pending"

    const val CHAT_PAGE = "xiaomi:chat"
    const val MAIN_PAGE = "xiaomi:main"

    private val ACTIVITY = NexusActivity(
        glyph = "mic",
        primary = "小蜜",
        secondary = "點開對小蜜說話",
        // The card opens the main page, whose first row starts the plugin's own dictation
        // (cleaned transcript, 3 s auto-send). The chat page stays one row below.
        destination = NexusPageDestination(MAIN_PAGE),
        activation = NexusActivityActivation.DESTINATION,
    )
}
