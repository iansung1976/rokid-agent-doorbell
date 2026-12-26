# 小蜜卡門鈴（Rokid Agent Doorbell）

戴著 Rokid 眼鏡，點兩下就能對自己的 AI 助理下語音指令。

這是一個 [Rokid Nexus](https://github.com/Anezium/Rokid-Nexus) 外掛：在眼鏡上聽寫、確認，然後把文字簽章後送進你自己的 Google Drive 佇列，讓你的 AI 助理來讀取和處理。助理的回覆走手機通知，再由 Nexus 的 Relay 外掛顯示在眼鏡上。

> **English:** A Rokid Nexus plugin that lets you dictate a command on Rokid glasses and drops it, HMAC-signed, into a queue in your own Google Drive (via Apps Script). Any AI agent that can poll a URL and read Drive can pick it up. The UI and docs are in Traditional Chinese.

「小蜜」是我替自己的 AI 助理取的名字。本專案和小米公司（Xiaomi）、Rokid、Google 都沒有關係，也不是官方產品。

## 它怎麼運作

```
Rokid 眼鏡 ──Nexus── 手機上的外掛（聽寫 → 確認 → 簽章）
                          │ HTTPS POST（HMAC-SHA256）
                          ▼
            你自己的 Google Apps Script
                          │ 驗簽、防重放、寫檔
                          ▼
            你自己的 Google Drive「小蜜佇列/inbox」
                          ▲
                          │ 定時 ping，有新指令才讀
                     你的 AI 助理 ──手機通知──▶ Nexus Relay ──▶ 眼鏡
```

- 佇列只負責收件，不接任何 LLM。用哪個 AI 助理由你決定。
- 沒有共用伺服器。資料只在你的手機、你的 Google 帳號，以及你選用的語音辨識和 AI 服務之間流動。

## 功能

- 中文（`zh-hant`）聽寫，說完自動停
- 送出前先顯示文字，3 秒後自動送出；按 BACK 取消
- 清掉中文聽寫常見的重複文字（例如「今天 今天天氣 今天天氣如何」）
- 逾時會用同一個 id 再確認一次，伺服器會去重，不會重複執行
- 指令檔和稽核紀錄預設保留 7 天後清除
- 診斷紀錄只記狀態，不記你說的話
- 有「假佇列」模式，不設定後端也能先試眼鏡端

## 需要準備

- Rokid 眼鏡，以及 Android 11 以上的手機
- 已裝好 [Rokid Nexus](https://github.com/Anezium/Rokid-Nexus)，並設定好它的語音辨識 API key
- Google 帳號（放 Apps Script 和 Drive 佇列）
- 一個能定時開網址、讀寫 Google Drive 的 AI 助理或自動化工具。這部分要自己接，規格在 [docs/agent-contract.md](docs/agent-contract.md)
- 自己編譯的話：JDK 17、Android SDK 36

## 開始使用

1. **編譯外掛**（見下方）並安裝到手機。桌面不會有圖示，這是正常的。
2. 手機 Nexus → Settings → Plugin access → 小蜜 → 核准，並允許 **Speech to text**。
3. 眼鏡打開小蜜試一句。這時是假佇列，文字只存在手機裡。
4. 照 [docs/setup.md](docs/setup.md) 部署 Apps Script、設定密鑰。
5. 照 [docs/agent-contract.md](docs/agent-contract.md) 接上你的 AI 助理。

### 編譯

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

./gradlew :plugin:testDebugUnitTest :plugin:assembleDebug
# 產物：plugin/build/outputs/apk/debug/plugin-debug.apk
```

要長期使用，建議用自己的金鑰簽 release 版。Nexus 會把簽章當成外掛身分，換金鑰就得解除安裝、重裝、重新核准，所以金鑰要備份好：

```bash
export NEXUS_RELEASE_KEYSTORE=/path/to/my-release.p12   # PKCS12
export NEXUS_RELEASE_KEY_ALIAS=my-alias
export NEXUS_RELEASE_KEYSTORE_PASSWORD=...              # 不要寫進檔案
./gradlew :plugin:assembleRelease
```

### 測試後端

```bash
node apps-script/test/run-tests.js   # 不連網，不需要 Google 帳號
```

## 想改成自己的助理

| 要改什麼 | 在哪裡 |
|---|---|
| 助理名稱「小蜜」 | `plugin/src/main` 裡的介面文字、`AndroidManifest.xml` 的 `DISPLAY_NAME`、`strings.xml` |
| 裝置代號 `my-rokid-phone` | `QueueCommand.kt` 的 `DEVICE_ID`，和 Apps Script 指令碼屬性 `ALLOWED_DEVICE` 要一致 |
| 聽寫語言 | 搜尋 `zh-hant` |
| 時區（固定 +08:00） | `QueueCommand.kt` 的 `OFFSET`、`Code.gs` 的 `OFFSET_MINUTES`、`appsscript.json` 的 `timeZone` |
| 套件名稱 | `plugin/build.gradle.kts` 和原始碼的 package（要發布自己的版本時請改） |

## 安全須知

- Apps Script 的網址任何人都能呼叫，安全靠兩把鑰匙：手機的 `HMAC_SECRET`（送指令）和助理的 `PING_TOKEN`（查有沒有新指令）。兩把都不要貼到聊天、截圖或 GitHub issue。
- 聽寫會聽錯。付款、寄信、刪除這類動作，請讓你的助理另外跟你確認，**不要因為指令在佇列裡就直接執行**。
- 指令文字會以明文存在你的 Google Drive，最長 7 天；沒開進階 Drive 服務時，會在垃圾桶再留約 30 天。
- 如何撤銷和換鑰匙，見 [docs/setup.md](docs/setup.md#撤銷與停用)。

## 已知限制

- 鎖定 Nexus SDK 0.28.0，其他版本沒測過。
- 只在一組 Rokid 眼鏡和手機上實測過。
- Nexus 的卡片只能開啟頁面，沒辦法點一下就直接開始聽寫，所以至少要點兩下。
- 這是個人作品，照現狀分享，不保證持續維護。

## 授權

[Apache License 2.0](LICENSE)。使用了 Anezium 的 Rokid Nexus SDK（Apache-2.0），詳見 [NOTICE](NOTICE)。
