'use strict';
/**
 * In-memory stand-ins for the Apps Script services Code.gs uses, so it can run under Node
 * without touching Google. Only the methods Code.gs calls are implemented. Byte arrays are
 * signed (-128..127) like Apps Script's Java-backed Byte[].
 */
const crypto = require('crypto');
const vm = require('vm');
const fs = require('fs');
const path = require('path');

const toSigned = (buf) => Array.from(buf, (b) => (b > 127 ? b - 256 : b));
const toBuffer = (v) => (typeof v === 'string' ? Buffer.from(v, 'utf8') : Buffer.from(v.map((b) => b & 0xff)));

function iterator(items) {
  let i = 0;
  return { hasNext: () => i < items.length, next: () => items[i++] };
}

function createEnv(options = {}) {
  const clock = { now: options.now ?? Date.parse('2026-12-20T03:43:30Z') };
  const logs = [];
  const calls = { drive: 0, spreadsheet: 0 };
  let nextId = 1;
  const newId = (prefix) => `${prefix}${nextId++}`;

  class FakeDate extends Date {
    constructor(...args) {
      if (args.length === 0) super(clock.now);
      else super(...args);
    }
    static now() {
      return clock.now;
    }
  }

  // ---- PropertiesService ----
  const store = new Map();
  const scriptProperties = {
    getProperty: (k) => (store.has(k) ? store.get(k) : null),
    setProperty(k, v) {
      const s = String(v);
      if (s.length > 9 * 1024) throw new Error('Property value too large');
      store.set(k, s);
      return this;
    },
    setProperties(obj) {
      Object.keys(obj).forEach((k) => this.setProperty(k, obj[k]));
      return this;
    },
    deleteProperty(k) {
      store.delete(k);
      return this;
    },
    getProperties: () => Object.fromEntries(store),
  };
  const PropertiesService = { getScriptProperties: () => scriptProperties };

  // ---- LockService ----
  const lockState = { held: false, contended: false, acquired: 0 };
  const LockService = {
    getScriptLock: () => ({
      tryLock() {
        if (lockState.contended) return false;
        lockState.held = true;
        lockState.acquired++;
        return true;
      },
      waitLock() {
        if (!this.tryLock()) throw new Error('lock timeout');
      },
      releaseLock() {
        lockState.held = false;
      },
      hasLock: () => lockState.held,
    }),
  };

  // ---- DriveApp ----
  const folders = new Map();
  const files = new Map();
  function makeFolder(name, parentId) {
    const id = newId('folder-');
    const folder = {
      _id: id,
      _name: name,
      _parent: parentId,
      _trashed: false,
      getId: () => id,
      getName: () => name,
      isTrashed: () => folder._trashed,
      setTrashed(t) {
        folder._trashed = t;
        return folder;
      },
      createFolder(n) {
        calls.drive++;
        return makeFolder(n, id);
      },
      getFoldersByName(n) {
        calls.drive++;
        return iterator([...folders.values()].filter((f) => f._parent === id && f._name === n));
      },
      createFile(n, content, mime) {
        calls.drive++;
        if (options.failWrites) throw new Error('drive write failed');
        return makeFile(n, content, mime, id);
      },
      getFiles() {
        calls.drive++;
        return iterator([...files.values()].filter((f) => f._parent === id && !f._trashed && !f._deleted));
      },
    };
    folders.set(id, folder);
    return folder;
  }
  function makeFile(name, content, mime, parentId, idOverride) {
    const id = idOverride || newId('file-');
    const file = {
      _id: id,
      _name: name,
      _content: content,
      _mime: mime,
      _parent: parentId,
      _created: clock.now,
      _trashed: false,
      _deleted: false,
      getId: () => id,
      getName: () => name,
      getMimeType: () => mime,
      getDateCreated: () => new Date(file._created),
      isTrashed: () => file._trashed,
      setTrashed(t) {
        file._trashed = t;
        return file;
      },
      moveTo(folder) {
        file._parent = folder.getId();
        return file;
      },
      getBlob: () => ({ getDataAsString: () => file._content }),
    };
    files.set(id, file);
    return file;
  }
  const rootFolder = makeFolder('My Drive', null);
  const DriveApp = {
    getRootFolder: () => {
      calls.drive++;
      return rootFolder;
    },
    getFolderById(id) {
      calls.drive++;
      const f = folders.get(id);
      if (!f) throw new Error('No item with the given ID');
      return f;
    },
    getFileById(id) {
      calls.drive++;
      const f = files.get(id);
      if (!f || f._deleted) throw new Error('No item with the given ID');
      return f;
    },
  };

  // ---- Advanced Drive (optional) ----
  const advancedDrive = {
    Files: {
      remove(id) {
        const f = files.get(id);
        if (!f) throw new Error('not found');
        f._deleted = true;
      },
    },
  };

  // ---- SpreadsheetApp ----
  const sheets = new Map();
  function makeSpreadsheet(name) {
    const rows = [];
    const sheet = {
      _rows: rows,
      appendRow(row) {
        calls.spreadsheet++;
        rows.push(Array.from(row)); // copy into this realm
        return sheet;
      },
      getLastRow: () => rows.length,
      getRange: (r, c, nr, nc) => ({
        getValues: () => rows.slice(r - 1, r - 1 + nr).map((row) => row.slice(c - 1, c - 1 + nc)),
      }),
      deleteRows(start, n) {
        rows.splice(start - 1, n);
      },
      setFrozenRows: () => sheet,
    };
    const file = makeFile(name, '', 'application/vnd.google-apps.spreadsheet', rootFolder.getId());
    const ss = { getId: () => file.getId(), getSheets: () => [sheet], _sheet: sheet };
    sheets.set(file.getId(), ss);
    return ss;
  }
  const SpreadsheetApp = {
    create: (name) => makeSpreadsheet(name),
    openById(id) {
      calls.spreadsheet++;
      const ss = sheets.get(id);
      if (!ss) throw new Error('not found');
      return ss;
    },
  };

  // ---- ScriptApp ----
  const triggers = [];
  const ScriptApp = {
    getProjectTriggers: () => triggers.slice(),
    newTrigger(fn) {
      const spec = { fn };
      const builder = {
        timeBased: () => builder,
        everyDays(n) {
          spec.everyDays = n;
          return builder;
        },
        atHour(h) {
          spec.atHour = h;
          return builder;
        },
        create() {
          const t = { getHandlerFunction: () => fn, spec };
          triggers.push(t);
          return t;
        },
      };
      return builder;
    },
  };

  // ---- ContentService ----
  const ContentService = {
    MimeType: { JSON: 'JSON', TEXT: 'TEXT' },
    createTextOutput(s) {
      const out = {
        _content: s,
        _mime: null,
        setMimeType(m) {
          out._mime = m;
          return out;
        },
        getContent: () => s,
      };
      return out;
    },
  };

  // ---- Utilities ----
  const Utilities = {
    Charset: { UTF_8: 'UTF_8' },
    DigestAlgorithm: { SHA_256: 'SHA_256' },
    computeHmacSha256Signature(value, key, charset) {
      return toSigned(crypto.createHmac('sha256', toBuffer(key)).update(toBuffer(value)).digest());
    },
    computeDigest(alg, value) {
      if (alg !== 'SHA_256') throw new Error('unsupported');
      return toSigned(crypto.createHash('sha256').update(toBuffer(value)).digest());
    },
    base64EncodeWebSafe(bytes) {
      // Java's URL-safe encoder keeps padding.
      return toBuffer(bytes).toString('base64').replace(/\+/g, '-').replace(/\//g, '_');
    },
    getUuid: () => crypto.randomUUID(),
  };

  const capture = (...args) => logs.push(args.map(String).join(' '));
  const context = {
    Date: FakeDate,
    JSON,
    Math,
    Array,
    Object,
    String,
    Number,
    RegExp,
    Error,
    isNaN,
    console: { log: capture, info: capture, warn: capture, error: capture },
    Logger: { log: capture },
    PropertiesService,
    LockService,
    DriveApp,
    SpreadsheetApp,
    ScriptApp,
    ContentService,
    Utilities,
  };
  if (options.advancedDrive) context.Drive = advancedDrive;
  vm.createContext(context);
  const source = fs.readFileSync(path.join(__dirname, '..', 'Code.gs'), 'utf8');
  vm.runInContext(source, context, { filename: 'Code.gs' });

  return {
    gs: context,
    clock,
    logs,
    calls,
    store,
    lockState,
    folders,
    files,
    sheets,
    triggers,
    enableAdvancedDrive() {
      context.Drive = advancedDrive;
    },
    auditRows() {
      const id = store.get('AUDIT_SHEET_ID');
      return id ? sheets.get(id)._sheet._rows : [];
    },
    filesIn(folderKey) {
      const id = store.get(folderKey);
      return [...files.values()].filter((f) => f._parent === id && !f._trashed && !f._deleted);
    },
  };
}

module.exports = { createEnv };
