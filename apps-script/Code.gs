/**
 * 小蜜卡門鈴 — 指令佇列（Google Apps Script，V8）
 *
 * 只做佇列：驗簽、防重放、寫檔、稽核。不推理、不接任何 LLM。
 *
 *  - doPost  ：眼鏡 plugin 送指令。body = {"payload":"<JSON 字串>","sig":"<hex HMAC-SHA256>"}
 *  - doGet   ：小蜜 ping，?action=ping&token=<PING_TOKEN>，只回 latest_id / latest_at
 *  - setup   ：使用者在編輯器手動執行一次（可重複執行）
 *  - cleanup ：每日排程，刪除 7 天前的檔案與稽核列
 *  - rotatePingToken：撤銷／更換小蜜的 ping token（手動執行）
 *
 * 安全原則：任何密鑰（HMAC_SECRET、PING_TOKEN）與指令文字都不寫進 log、不出現在回應裡。
 * 失敗一律回同一個 {"ok":false}；只有簽章通過後的「太長」與「時間不準」有獨立錯誤碼。
 */

var CONFIG = {
  FOLDER_NAME: '小蜜佇列',
  INBOX_NAME: 'inbox',
  DONE_NAME: 'done',
  SHEET_NAME: '小蜜佇列-稽核',
  DEFAULT_DEVICE: 'my-rokid-phone',
  MAX_BODY_BYTES: 8 * 1024,
  MAX_TEXT_CODE_POINTS: 1000,
  CLOCK_WINDOW_MS: 5 * 60 * 1000,
  SEEN_TTL_MS: 15 * 60 * 1000,
  SEEN_MAX_CHARS: 8000, // Script Properties 單一值上限約 9 KB
  RETENTION_MS: 7 * 24 * 60 * 60 * 1000,
  LOCK_WAIT_MS: 10 * 1000,
  OFFSET_MINUTES: 8 * 60, // 台灣 +08:00，無日光節約
  CLEANUP_HOUR: 4,
  AUDIT_HEADER: ['received_at', 'id', 'device_id', 'result'],
};

var PROP = {
  ROOT_ID: 'ROOT_FOLDER_ID',
  INBOX_ID: 'INBOX_FOLDER_ID',
  DONE_ID: 'DONE_FOLDER_ID',
  AUDIT_ID: 'AUDIT_SHEET_ID',
  PING_TOKEN: 'PING_TOKEN',
  HMAC_SECRET: 'HMAC_SECRET',
  ALLOWED_DEVICE: 'ALLOWED_DEVICE',
  LATEST_ID: 'LATEST_ID',
  LATEST_AT: 'LATEST_AT',
  SEEN: 'SEEN_IDS',
};

var GENERIC_FAILURE = { ok: false };
var UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
var ISO_WITH_OFFSET = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,3})?([+-]\d{2}:\d{2}|Z)$/;
var HEX_64 = /^[0-9a-f]{64}$/;
var SAFE_DEVICE = /^[a-z0-9][a-z0-9-]{0,63}$/;

// ---- Web app -------------------------------------------------------------------------------

/** 送指令。回應永遠不含指令文字。 */
function doPost(e) {
  var now = new Date();
  var outcome;
  try {
    outcome = submit_(e, now);
  } catch (err) {
    outcome = { reason: 'internal', response: GENERIC_FAILURE };
  }
  audit_(outcome.receivedAt || isoTaipei_(now), outcome.id || '', outcome.device || '', outcome.reason);
  return json_(outcome.response);
}

/** 小蜜 ping：只讀 Script Properties，不碰 Drive。 */
function doGet(e) {
  try {
    var params = (e && e.parameter) || {};
    if (params.action !== 'ping' || typeof params.token !== 'string' || params.token === '') {
      return json_(GENERIC_FAILURE);
    }
    var props = PropertiesService.getScriptProperties();
    var token = props.getProperty(PROP.PING_TOKEN);
    if (!token || !constantTimeEquals_(token, params.token)) return json_(GENERIC_FAILURE);
    return json_({
      latest_id: props.getProperty(PROP.LATEST_ID) || null,
      latest_at: props.getProperty(PROP.LATEST_AT) || null,
    });
  } catch (err) {
    return json_(GENERIC_FAILURE);
  }
}

/**
 * 依序檢查，第一個失敗就停。回傳 {reason, response, id?, device?, receivedAt?}。
 * 只有 reason（固定代碼）會進稽核表，指令文字從不進。
 */
function submit_(e, now) {
  var fail = function (reason, extra) {
    var out = { reason: reason, response: GENERIC_FAILURE };
    if (extra) for (var k in extra) out[k] = extra[k];
    return out;
  };

  // 1. 大小
  var body = e && e.postData && typeof e.postData.contents === 'string' ? e.postData.contents : null;
  if (body === null) return fail('bad_envelope');
  if (utf8Length_(body) > CONFIG.MAX_BODY_BYTES) return fail('too_large');

  // 2. 信封
  var envelope;
  try {
    envelope = JSON.parse(body);
  } catch (err) {
    return fail('bad_envelope');
  }
  if (!envelope || typeof envelope !== 'object' || Array.isArray(envelope) ||
      typeof envelope.payload !== 'string' || typeof envelope.sig !== 'string') {
    return fail('bad_envelope');
  }

  // 3. 密鑰已設定
  var props = PropertiesService.getScriptProperties();
  var secret = props.getProperty(PROP.HMAC_SECRET);
  if (!secret) return fail('no_secret');

  // 4. 簽章（常數時間比較）
  var expected = hmacHex_(secret, envelope.payload);
  var sigOk = constantTimeEquals_(expected, envelope.sig);
  if (!sigOk || !HEX_64.test(envelope.sig)) return fail('bad_sig');

  // ---- 以下內容都經過簽章驗證 ----

  // 5. payload 欄位
  var cmd = parseCommand_(envelope.payload);
  if (!cmd) return fail('bad_payload');
  var ids = { id: cmd.id, device: SAFE_DEVICE.test(cmd.device_id) ? cmd.device_id : '' };

  // 6. 裝置 allowlist
  var allowed = props.getProperty(PROP.ALLOWED_DEVICE);
  if (!allowed || cmd.device_id !== allowed) return fail('wrong_device', ids);

  // 7. 時間窗 ±5 分鐘
  var createdMs = Date.parse(cmd.created_at);
  if (isNaN(createdMs) || Math.abs(now.getTime() - createdMs) > CONFIG.CLOCK_WINDOW_MS) {
    var clockFail = fail('clock', ids);
    clockFail.response = { ok: false, error: 'clock' };
    return clockFail;
  }

  // 8. 文字長度（以 Unicode code point 計）
  if (cmd.text.trim() === '') return fail('empty_text', ids);
  if (codePointLength_(cmd.text) > CONFIG.MAX_TEXT_CODE_POINTS) {
    var longFail = fail('too_long', ids);
    longFail.response = { ok: false, error: 'too_long' };
    return longFail;
  }

  // 9. 防重放＋寫檔（同一把 script lock 內完成）
  var lock = LockService.getScriptLock();
  if (!lock.tryLock(CONFIG.LOCK_WAIT_MS)) return fail('busy', ids);
  try {
    var seen = readSeen_(props, now.getTime());
    if (Object.prototype.hasOwnProperty.call(seen, cmd.id)) {
      // 冪等：同一個 id（已通過簽章，只有手機做得出來）重送＝已收過，回原本的成功，不重複寫檔。
      // 手機逾時後會用同一份 envelope 再送一次確認，所以這裡不能回失敗。
      var firstAt = seen[cmd.id][1] || isoTaipei_(new Date(seen[cmd.id][0]));
      return {
        reason: 'duplicate',
        id: cmd.id,
        device: ids.device,
        receivedAt: firstAt,
        response: { ok: true, id: cmd.id, received_at: firstAt, duplicate: true },
      };
    }
    var receivedAt = isoTaipei_(now);
    seen[cmd.id] = [now.getTime(), receivedAt];
    var seenJson = JSON.stringify(seen);
    if (seenJson.length > CONFIG.SEEN_MAX_CHARS) return fail('rate_limited', ids);

    var record = {
      id: cmd.id,
      device_id: cmd.device_id,
      text: cmd.text,
      created_at: cmd.created_at,
      source: cmd.source,
      plugin_version: cmd.plugin_version,
      received_at: receivedAt,
      status: 'pending',
    };
    var inboxId = props.getProperty(PROP.INBOX_ID);
    if (!inboxId) return fail('not_setup', ids);
    try {
      DriveApp.getFolderById(inboxId).createFile(
        stampTaipei_(now) + '_' + cmd.id + '.json',
        JSON.stringify(record, null, 2),
        'application/json'
      );
    } catch (err) {
      return fail('write_failed', ids);
    }

    var update = {};
    update[PROP.SEEN] = seenJson;
    update[PROP.LATEST_ID] = cmd.id;
    update[PROP.LATEST_AT] = receivedAt;
    props.setProperties(update);

    return {
      reason: 'ok',
      id: cmd.id,
      device: ids.device,
      receivedAt: receivedAt,
      response: { ok: true, id: cmd.id, received_at: receivedAt },
    };
  } finally {
    lock.releaseLock();
  }
}

/** payload 欄位；任何一項不符就回 null。只取已知欄位。 */
function parseCommand_(payload) {
  var obj;
  try {
    obj = JSON.parse(payload);
  } catch (err) {
    return null;
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return null;
  var str = function (v, max) { return typeof v === 'string' && v.length > 0 && v.length <= max; };
  if (typeof obj.id !== 'string' || !UUID_V4.test(obj.id)) return null;
  if (!str(obj.device_id, 64)) return null;
  if (typeof obj.text !== 'string') return null;
  if (typeof obj.created_at !== 'string' || !ISO_WITH_OFFSET.test(obj.created_at)) return null;
  if (!str(obj.source, 64)) return null;
  if (!str(obj.plugin_version, 32)) return null;
  return {
    id: obj.id,
    device_id: obj.device_id,
    text: obj.text,
    created_at: obj.created_at,
    source: obj.source,
    plugin_version: obj.plugin_version,
  };
}

/** 已見過的 id → [收到時間 ms, received_at 字串]，順手清掉 15 分鐘前的。舊格式（只有 ms）也接受。 */
function readSeen_(props, nowMs) {
  var seen = {};
  try {
    seen = JSON.parse(props.getProperty(PROP.SEEN) || '{}') || {};
  } catch (err) {
    seen = {};
  }
  var kept = {};
  for (var id in seen) {
    if (!Object.prototype.hasOwnProperty.call(seen, id)) continue;
    var entry = typeof seen[id] === 'number' ? [seen[id], null] : seen[id];
    if (entry && typeof entry[0] === 'number' && nowMs - entry[0] <= CONFIG.SEEN_TTL_MS) {
      kept[id] = entry;
    }
  }
  return kept;
}

// ---- Setup / maintenance -------------------------------------------------------------------

/**
 * 在編輯器執行一次。可重複執行：已存在的資料夾、試算表、token、排程都沿用。
 * 不產生 HMAC_SECRET（由手機產生，使用者貼到 Script properties）。
 * 不 log、不回傳任何密鑰。
 */
function setup() {
  var props = PropertiesService.getScriptProperties();

  var root = folderFromProp_(props, PROP.ROOT_ID) || findOrCreateFolder_(DriveApp.getRootFolder(), CONFIG.FOLDER_NAME);
  var inbox = folderFromProp_(props, PROP.INBOX_ID) || findOrCreateFolder_(root, CONFIG.INBOX_NAME);
  var done = folderFromProp_(props, PROP.DONE_ID) || findOrCreateFolder_(root, CONFIG.DONE_NAME);
  var sheetId = existingSheetId_(props) || createAuditSheet_(root);

  var ids = {};
  ids[PROP.ROOT_ID] = root.getId();
  ids[PROP.INBOX_ID] = inbox.getId();
  ids[PROP.DONE_ID] = done.getId();
  ids[PROP.AUDIT_ID] = sheetId;
  props.setProperties(ids);

  var tokenCreated = false;
  if (!props.getProperty(PROP.PING_TOKEN)) {
    props.setProperty(PROP.PING_TOKEN, newToken_());
    tokenCreated = true;
  }
  if (!props.getProperty(PROP.ALLOWED_DEVICE)) {
    props.setProperty(PROP.ALLOWED_DEVICE, CONFIG.DEFAULT_DEVICE);
  }
  var triggerCreated = ensureCleanupTrigger_();

  console.log(
    'setup 完成：資料夾與稽核表已就緒；PING_TOKEN ' + (tokenCreated ? '已產生' : '沿用既有') +
    '（不顯示，請到 專案設定 → 指令碼屬性 查看）；HMAC_SECRET ' +
    (props.getProperty(PROP.HMAC_SECRET) ? '已設定' : '尚未設定（請從手機貼上）') +
    '；每日 cleanup 排程 ' + (triggerCreated ? '已建立' : '已存在') + '。'
  );
}

/** 撤銷／更換小蜜用的 PING_TOKEN。舊 token 立即失效。新值請到 Script properties 查看。 */
function rotatePingToken() {
  PropertiesService.getScriptProperties().setProperty(PROP.PING_TOKEN, newToken_());
  console.log('PING_TOKEN 已更換（不顯示）。請把新 token 交給小蜜，舊 token 已失效。');
}

/**
 * 每日執行：刪除 inbox、done 內建立超過 7 天的檔案，以及 7 天前的稽核列。
 * 有開「進階 Drive 服務」→ Drive.Files.remove 永久刪除；沒開 → setTrashed(true)，
 * 檔案會在垃圾桶再留 30 天才被 Google 自動清除。
 */
function cleanup() {
  var props = PropertiesService.getScriptProperties();
  var cutoff = Date.now() - CONFIG.RETENTION_MS;
  var permanent = permanentDeleteAvailable_();
  var removed = 0;
  var trashed = 0;

  [PROP.INBOX_ID, PROP.DONE_ID].forEach(function (key) {
    var folder = folderFromProp_(props, key);
    if (!folder) return;
    var files = folder.getFiles();
    while (files.hasNext()) {
      var file = files.next();
      if (file.getDateCreated().getTime() >= cutoff) continue;
      if (permanent) {
        try {
          Drive.Files.remove(file.getId());
          removed++;
          continue;
        } catch (err) {
          // 例如不是擁有者：退回丟垃圾桶
        }
      }
      file.setTrashed(true);
      trashed++;
    }
  });

  var rows = 0;
  var sheet = auditSheet_(props);
  if (sheet) {
    var last = sheet.getLastRow();
    if (last >= 2) {
      var values = sheet.getRange(2, 1, last - 1, 1).getValues();
      for (var i = 0; i < values.length; i++) {
        var ms = cellTime_(values[i][0]);
        if (!isNaN(ms) && ms < cutoff) rows++;
        else break; // 稽核列依時間順序附加
      }
      if (rows > 0) sheet.deleteRows(2, rows);
    }
  }
  console.log('cleanup：永久刪除 ' + removed + ' 個檔案、丟垃圾桶 ' + trashed + ' 個、刪除稽核列 ' + rows + ' 列。');
}

function permanentDeleteAvailable_() {
  try {
    return typeof Drive !== 'undefined' && Drive && Drive.Files && typeof Drive.Files.remove === 'function';
  } catch (err) {
    return false;
  }
}

function ensureCleanupTrigger_() {
  var exists = ScriptApp.getProjectTriggers().some(function (t) {
    return t.getHandlerFunction() === 'cleanup';
  });
  if (exists) return false;
  ScriptApp.newTrigger('cleanup').timeBased().everyDays(1).atHour(CONFIG.CLEANUP_HOUR).create();
  return true;
}

function folderFromProp_(props, key) {
  var id = props.getProperty(key);
  if (!id) return null;
  try {
    var folder = DriveApp.getFolderById(id);
    return folder.isTrashed() ? null : folder;
  } catch (err) {
    return null;
  }
}

function findOrCreateFolder_(parent, name) {
  var found = parent.getFoldersByName(name);
  while (found.hasNext()) {
    var folder = found.next();
    if (!folder.isTrashed()) return folder;
  }
  return parent.createFolder(name);
}

function existingSheetId_(props) {
  var id = props.getProperty(PROP.AUDIT_ID);
  if (!id) return null;
  try {
    if (DriveApp.getFileById(id).isTrashed()) return null;
    SpreadsheetApp.openById(id);
    return id;
  } catch (err) {
    return null;
  }
}

function createAuditSheet_(root) {
  var ss = SpreadsheetApp.create(CONFIG.SHEET_NAME);
  var sheet = ss.getSheets()[0];
  sheet.appendRow(CONFIG.AUDIT_HEADER);
  sheet.setFrozenRows(1);
  DriveApp.getFileById(ss.getId()).moveTo(root);
  return ss.getId();
}

function auditSheet_(props) {
  var id = props.getProperty(PROP.AUDIT_ID);
  if (!id) return null;
  try {
    return SpreadsheetApp.openById(id).getSheets()[0];
  } catch (err) {
    return null;
  }
}

/** 稽核：時間、id、device_id、結果代碼。永遠不寫指令文字；寫入失敗不影響回應。 */
function audit_(receivedAt, id, device, result) {
  try {
    var sheet = auditSheet_(PropertiesService.getScriptProperties());
    if (!sheet) return;
    sheet.appendRow([
      receivedAt,
      UUID_V4.test(id) ? id : '',
      SAFE_DEVICE.test(device) ? device : '',
      String(result).replace(/[^a-z_]/g, '').slice(0, 32),
    ]);
  } catch (err) {
    // 稽核失敗不能讓指令失敗，也不 log 細節
  }
}

function cellTime_(value) {
  if (value instanceof Date) return value.getTime();
  return Date.parse(String(value));
}

// ---- Crypto / encoding helpers -------------------------------------------------------------

/** 小寫 hex 的 HMAC-SHA256；key 與 payload 都以 UTF-8 編碼。 */
function hmacHex_(secret, payload) {
  var bytes = Utilities.computeHmacSha256Signature(payload, secret, Utilities.Charset.UTF_8);
  return bytesToHex_(bytes);
}

function bytesToHex_(bytes) {
  var out = '';
  for (var i = 0; i < bytes.length; i++) {
    var b = bytes[i] & 0xff; // Apps Script 的 Byte[] 是有號數 -128..127
    out += (b < 16 ? '0' : '') + b.toString(16);
  }
  return out;
}

/** 長度不同也會跑完整個比較，不提早結束。 */
function constantTimeEquals_(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  var diff = a.length ^ b.length;
  for (var i = 0; i < a.length; i++) {
    var bc = i < b.length ? b.charCodeAt(i) : 0;
    diff |= a.charCodeAt(i) ^ bc;
  }
  return diff === 0;
}

/**
 * 32 bytes、base64url（43 字元）。Apps Script 沒有直接的 CSPRNG API；
 * Utilities.getUuid() 是隨機 UUID v4（每個 122 bits），取三個再 SHA-256 濃縮成 256 bits。
 */
function newToken_() {
  var seed = [Utilities.getUuid(), Utilities.getUuid(), Utilities.getUuid(), String(Date.now())].join('|');
  var digest = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, seed, Utilities.Charset.UTF_8);
  return Utilities.base64EncodeWebSafe(digest).replace(/=+$/, '');
}

function utf8Length_(s) {
  var n = 0;
  for (var i = 0; i < s.length; i++) {
    var c = s.charCodeAt(i);
    if (c < 0x80) n += 1;
    else if (c < 0x800) n += 2;
    else if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length &&
             s.charCodeAt(i + 1) >= 0xdc00 && s.charCodeAt(i + 1) <= 0xdfff) {
      n += 4;
      i++;
    } else n += 3;
  }
  return n;
}

/** Unicode code point 數（與 Java String.codePointCount 一致，落單的 surrogate 各算 1）。 */
function codePointLength_(s) {
  return Array.from(s).length;
}

function taipeiParts_(date) {
  var d = new Date(date.getTime() + CONFIG.OFFSET_MINUTES * 60 * 1000);
  var pad = function (n) { return (n < 10 ? '0' : '') + n; };
  return {
    y: String(d.getUTCFullYear()),
    mo: pad(d.getUTCMonth() + 1),
    d: pad(d.getUTCDate()),
    h: pad(d.getUTCHours()),
    mi: pad(d.getUTCMinutes()),
    s: pad(d.getUTCSeconds()),
  };
}

/** 2026-12-20T11:43:30+08:00 */
function isoTaipei_(date) {
  var p = taipeiParts_(date);
  return p.y + '-' + p.mo + '-' + p.d + 'T' + p.h + ':' + p.mi + ':' + p.s + '+08:00';
}

/** 20261220-114330（檔名用，+08:00） */
function stampTaipei_(date) {
  var p = taipeiParts_(date);
  return p.y + p.mo + p.d + '-' + p.h + p.mi + p.s;
}

function json_(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj)).setMimeType(ContentService.MimeType.JSON);
}
