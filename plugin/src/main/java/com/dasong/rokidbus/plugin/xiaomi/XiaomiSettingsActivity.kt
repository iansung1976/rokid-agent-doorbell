package com.dasong.rokidbus.plugin.xiaomi

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.anezium.rokidbus.client.ui.BusTheme
import com.anezium.rokidbus.client.ui.NexusUi

/**
 * The phone settings screen the hub opens by explicit component. While it is visible it binds
 * the plugin service (one registration) to read the Speech to text approval and to publish or end
 * the Keep in activities entry; it lets go shortly after the screen leaves.
 *
 * Holds the queue connection: the Apps Script URL, the mode (real queue / mock), the HMAC
 * secret (generated here, shown exactly once, copied as sensitive, never shown again) and a
 * "測試連線" that sends nothing sensitive.
 */
class XiaomiSettingsActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var sttValue: TextView? = null
    private var activityValue: TextView? = null
    private var queueValue: TextView? = null
    private var modeValue: TextView? = null
    private var endpointField: EditText? = null
    private var endpointValue: TextView? = null
    private var secretValue: TextView? = null
    private var secretButton: TextView? = null
    private var testValue: TextView? = null
    private var binding: ServiceConnection? = null
    private val unbindLater = Runnable { releaseBinding() }
    private val refresh: () -> Unit = { updateStatus() }

    private val queue get() = XiaomiRuntime.queue(this)
    private val sender get() = XiaomiRuntime.sender(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        XiaomiRuntime.addListener(refresh)
        main.removeCallbacks(unbindLater)
        bindPluginService()
        updateStatus()
    }

    override fun onStop() {
        XiaomiRuntime.removeListener(refresh)
        // Give a just-sent activity start/end a moment on the bus before the registration goes.
        main.postDelayed(unbindLater, RELEASE_DELAY_MS)
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(unbindLater)
        releaseBinding()
        super.onDestroy()
    }

    private fun buildUi() {
        window.statusBarColor = NexusUi.BG
        window.navigationBarColor = NexusUi.BG
        val context = this
        val content = NexusUi.contentColumn(this).apply {
            addView(NexusUi.sectionRow(context, "狀態"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            addView(infoCard("版本", "${BuildConfig.VERSION_NAME}（versionCode ${BuildConfig.VERSION_CODE}）· SDK ${XiaomiRuntime.SDK_CONTRACT}"), NexusUi.block())
            addView(BusTheme.gap(context, 8))
            addView(infoCard("語音辨識（stt）核准", "…").also { sttValue = it.getChildAt(1) as TextView }, NexusUi.block())
            addView(BusTheme.gap(context, 8))
            addView(infoCard("佇列 endpoint", "…").also { modeValue = it.getChildAt(1) as TextView }, NexusUi.block())

            addView(BusTheme.gap(context, 24))
            addView(NexusUi.sectionRow(context, "佇列連線"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            addView(
                NexusUi.cardBody(
                    context,
                    "貼上 Apps Script 網頁應用程式網址（https://script.google.com/macros/s/…/exec），再按「產生密鑰」，把密鑰貼到 Apps Script 的指令碼屬性 HMAC_SECRET。兩樣都設好就自動改用正式佇列。",
                ),
                NexusUi.block(),
            )
            addView(BusTheme.gap(context, 8))
            val field = NexusUi.field(context, "https://script.google.com/macros/s/…/exec").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(sender.settings.endpoint.orEmpty())
            }
            endpointField = field
            addView(field, NexusUi.block())
            addView(NexusUi.textButton(context, "儲存網址").apply { setOnClickListener { saveEndpoint() } }, NexusUi.block())
            addView(NexusUi.statusLine(context).also { endpointValue = it }, NexusUi.block())

            addView(BusTheme.gap(context, 12))
            addView(infoCard("HMAC 密鑰", "…").also { secretValue = it.getChildAt(1) as TextView }, NexusUi.block())
            addView(NexusUi.textButton(context, "產生密鑰").also { secretButton = it; it.setOnClickListener { onSecretButton() } }, NexusUi.block())

            addView(BusTheme.gap(context, 12))
            val mockToggle = NexusUi.switch(context).apply { isChecked = sender.settings.forceMock }
            mockToggle.setOnCheckedChangeListener { _, enabled ->
                sender.settings.forceMock = enabled
                updateStatus()
            }
            addView(
                NexusUi.switchRow(context, "強制使用假佇列", "只寫手機本機檔案、不連網（測試用）。關閉＝設好網址和密鑰就用正式佇列。", mockToggle, wrapSub = true),
                NexusUi.block(),
            )

            addView(BusTheme.gap(context, 12))
            addView(NexusUi.textButton(context, "測試連線").apply { setOnClickListener { testConnection() } }, NexusUi.block())
            addView(NexusUi.statusLine(context).also { testValue = it; it.text = "只送一個不帶 token 的 ping，不含任何指令或密鑰。" }, NexusUi.block())

            addView(BusTheme.gap(context, 24))
            addView(NexusUi.sectionRow(context, "Activities 備用入口"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            val toggle = NexusUi.switch(context).apply { isChecked = XiaomiRuntime.keepInActivities(context) }
            toggle.setOnCheckedChangeListener { _, enabled ->
                XiaomiRuntime.setKeepInActivities(context, enabled)
                updateStatus()
            }
            addView(
                NexusUi.activitySettingRow(
                    context,
                    toggle,
                    "開啟後，眼鏡三擊 launcher 的 Activities 會常駐「小蜜」卡片，點開是對話頁（Dictate / Type / Send）。關閉即移除。",
                ),
                NexusUi.block(),
            )
            addView(BusTheme.gap(context, 6))
            addView(NexusUi.statusLine(context).also { activityValue = it }, NexusUi.block())
            addView(NexusUi.activityDisplaySettingsRow(context, XiaomiRuntime.PLUGIN_ID), NexusUi.block())

            addView(BusTheme.gap(context, 24))
            addView(NexusUi.sectionRow(context, "假佇列（mock queue）"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            addView(NexusUi.cardBody(context, "假佇列模式下，送出的指令只寫入這支手機的 App 私有檔案，不連網。\n${queue.file.absolutePath}"), NexusUi.block())
            addView(BusTheme.gap(context, 6))
            addView(NexusUi.statusLine(context).also { queueValue = it }, NexusUi.block())
            addView(NexusUi.textButton(context, "檢視內容").apply { setOnClickListener { showQueue() } }, NexusUi.block())
            addView(NexusUi.textButton(context, "匯出／分享（JSON Lines）").apply { setOnClickListener { shareQueue() } }, NexusUi.block())
            addView(NexusUi.textButton(context, "清空佇列", danger = true).apply { setOnClickListener { confirmClear() } }, NexusUi.block())

            addView(BusTheme.gap(context, 24))
            addView(NexusUi.sectionRow(context, "診斷紀錄"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            addView(NexusUi.cardBody(context, "只記錄狀態、按鍵和 SDK 回應（不含你說的內容與密鑰），回報問題用。"), NexusUi.block())
            addView(NexusUi.textButton(context, "檢視診斷紀錄").apply { setOnClickListener { showDiag() } }, NexusUi.block())
            addView(NexusUi.textButton(context, "分享診斷紀錄").apply { setOnClickListener { shareDiag() } }, NexusUi.block())
            addView(NexusUi.textButton(context, "清空診斷紀錄", danger = true).apply { setOnClickListener { DiagLog.clear(this@XiaomiSettingsActivity) } }, NexusUi.block())

            addView(BusTheme.gap(context, 24))
            addView(NexusUi.sectionRow(context, "外掛"), NexusUi.block())
            addView(BusTheme.gap(context, 10))
            addView(
                NexusUi.uninstallCard(context, "小蜜") {
                    startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
                },
                NexusUi.block(),
            )
        }
        val root = NexusUi.fixedRoot(this).apply {
            addView(
                NexusUi.pluginHeader(
                    context,
                    R.drawable.nexus_glyph_xiaomi,
                    "小蜜",
                    "小蜜卡門鈴 · v${BuildConfig.VERSION_NAME}",
                ),
                NexusUi.block(),
            )
            addView(
                NexusUi.screen(context, content),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
        setContentView(root)
    }

    private fun infoCard(label: String, value: String): LinearLayout = NexusUi.card(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(NexusUi.rowTitle(this@XiaomiSettingsActivity, label))
        addView(NexusUi.rowSub(this@XiaomiSettingsActivity, value).apply { maxLines = 4 })
    }

    private fun updateStatus() {
        sttValue?.text = XiaomiRuntime.sttStatus()
        activityValue?.text = "Keep in activities：${XiaomiRuntime.activityStatus.label}"
        val count = queue.count()
        val last = queue.recent().lastOrNull()?.createdAt
        queueValue?.text = if (count == 0) "目前 0 筆" else "目前 $count 筆 · 最後一筆 $last"

        val settings = sender.settings
        modeValue?.text = sender.mode().label
        endpointValue?.text = settings.endpoint?.let { "已儲存：${QueueEndpoint.display(it)}" } ?: "尚未設定網址"
        val secrets = sender.secrets
        if (secrets.hasSecret()) {
            secretValue?.text = "已設定（產生於 ${secrets.createdAt() ?: "?"}）。密鑰不會再顯示；忘了就按「重新產生」。"
            secretButton?.text = "重新產生密鑰"
        } else {
            secretValue?.text = "尚未設定"
            secretButton?.text = "產生密鑰"
        }
    }

    private fun saveEndpoint() {
        val raw = endpointField?.text?.toString().orEmpty()
        if (raw.isBlank()) {
            sender.settings.endpoint = null
            updateStatus()
            return
        }
        val url = QueueEndpoint.normalize(raw)
        if (url == null) {
            endpointValue?.text = "網址格式不對：要是 https://script.google.com/macros/s/…/exec（部署後「網頁應用程式」那一條）"
            return
        }
        sender.settings.endpoint = url
        endpointField?.setText(url)
        updateStatus()
    }

    private fun onSecretButton() {
        if (!sender.secrets.hasSecret()) {
            generateSecret()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("重新產生密鑰？")
            .setMessage("舊密鑰會立即失效。新密鑰要貼到 Apps Script 的指令碼屬性 HMAC_SECRET（取代舊值），否則之後送出都會被拒。")
            .setNegativeButton("取消", null)
            .setPositiveButton("重新產生") { _, _ -> generateSecret() }
            .show()
    }

    /** Shows the new secret exactly once. Not selectable (only the sensitive copy button), FLAG_SECURE. */
    private fun generateSecret() {
        val secret = sender.secrets.generate()
        updateStatus()
        if (secret == null) {
            AlertDialog.Builder(this).setMessage("手機的金鑰庫（Keystore）出錯，沒有產生密鑰。請再試一次。").setPositiveButton("好", null).show()
            return
        }
        var shown: String? = secret
        val view = TextView(this).apply {
            text = secret
            typeface = Typeface.MONOSPACE
            textSize = 15f
            setTextIsSelectable(false)
            val pad = NexusUi.dp(this@XiaomiSettingsActivity, 20)
            setPadding(pad, pad, pad, pad)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("小蜜 HMAC 密鑰（只顯示這一次）")
            .setMessage("按「複製」後，到 Apps Script → 專案設定 → 指令碼屬性，新增或更新 HMAC_SECRET 並貼上。關掉這個視窗後就看不到了。")
            .setView(view)
            .setNeutralButton("複製", null)
            .setPositiveButton("完成", null)
            .setCancelable(false)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                shown?.let { copySensitive(it) }
                (it as TextView).text = "已複製"
            }
        }
        dialog.setOnDismissListener {
            shown = null
            view.text = ""
        }
        dialog.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun copySensitive(value: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("小蜜密鑰", value)
        // ClipDescription.EXTRA_IS_SENSITIVE is API 33; its value is a plain string, so it is set
        // literally (releases before 13 simply ignore it). Hides the clipboard preview.
        clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
        clipboard.setPrimaryClip(clip)
    }

    private fun testConnection() {
        val raw = endpointField?.text?.toString().orEmpty()
        val url = QueueEndpoint.normalize(raw) ?: sender.settings.endpoint
        if (url == null) {
            testValue?.text = "請先貼上並儲存正確的網址。"
            return
        }
        testValue?.text = "測試中…"
        sender.testConnection(url) { result, ms ->
            testValue?.text = when (result) {
                QueueResult.Reachable -> "連得到 ✓（$ms ms）。伺服器回了預期的拒絕，沒有送出任何資料。"
                QueueResult.NoNetwork -> "手機沒有網路，或連不到 Google。"
                QueueResult.Timeout -> "逾時（超過 15 秒）。"
                QueueResult.NeedsLogin -> "網址要求登入：部署時「存取權」要選「任何人」。"
                QueueResult.InvalidEndpoint -> "網址格式不對。"
                else -> "回應不像小蜜佇列（網址貼錯、部署版本不對，或 Code.gs 沒貼完整？）。"
            }
        }
    }

    private fun showQueue() {
        val text = queue.readAll().ifBlank { "（空的）" }
        val view = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            val pad = NexusUi.dp(this@XiaomiSettingsActivity, 16)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle("假佇列內容")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("關閉", null)
            .show()
    }

    private fun showDiag() {
        val view = TextView(this).apply {
            text = DiagLog.readAll(this@XiaomiSettingsActivity).ifBlank { "（空的）" }
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            val pad = NexusUi.dp(this@XiaomiSettingsActivity, 16)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle("診斷紀錄")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("關閉", null)
            .show()
    }

    private fun shareDiag() {
        val text = DiagLog.readAll(this)
        if (text.isBlank()) {
            AlertDialog.Builder(this).setMessage("診斷紀錄是空的。").setPositiveButton("好", null).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "xiaomi-diag-${BuildConfig.VERSION_NAME}.log")
            putExtra(Intent.EXTRA_TEXT, "小蜜 ${BuildConfig.VERSION_NAME}\n" + text)
        }
        startActivity(Intent.createChooser(send, "分享診斷紀錄"))
    }

    private fun shareQueue() {
        val text = queue.readAll()
        if (text.isBlank()) {
            AlertDialog.Builder(this).setMessage("佇列是空的。").setPositiveButton("好", null).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "xiaomi-mock-queue.jsonl")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, "匯出假佇列"))
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空假佇列？")
            .setMessage("會刪除手機上所有測試紀錄，無法復原。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                queue.clear()
                updateStatus()
            }
            .show()
    }

    private fun bindPluginService() {
        if (binding != null) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = updateStatus()
            override fun onServiceDisconnected(name: ComponentName?) = updateStatus()
        }
        val bound = runCatching {
            bindService(Intent(this, XiaomiPluginService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (bound) binding = connection else runCatching { unbindService(connection) }
    }

    private fun releaseBinding() {
        val connection = binding ?: return
        binding = null
        runCatching { unbindService(connection) }
    }

    private companion object {
        const val RELEASE_DELAY_MS = 3_000L
        const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
    }
}
