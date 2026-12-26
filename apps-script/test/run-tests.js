'use strict';
/**
 * Local test harness for Code.gs. Run: node apps-script/test/run-tests.js
 * No network, no Google: every Apps Script service is an in-memory shim (shims.js).
 */
const assert = require('assert');
const crypto = require('crypto');
const { createEnv } = require('./shims');
const vector = require('./vector.json');

const SECRET = 'test-secret-' + crypto.randomBytes(32).toString('base64url');
const DEVICE = 'my-rokid-phone';
const T0 = Date.parse('2026-12-20T03:43:30Z'); // 11:43:30 +08:00
const MIN = 60 * 1000;
const DAY = 24 * 60 * MIN;

let passed = 0;
const failures = [];
function test(name, fn) {
  try {
    fn();
    passed++;
    console.log('  ok  ' + name);
  } catch (err) {
    failures.push(name);
    console.log('  FAIL ' + name + '\n       ' + (err && err.stack ? err.stack.split('\n').slice(0, 3).join('\n       ') : err));
  }
}

function isoPlus8(ms) {
  const d = new Date(ms + 8 * 60 * MIN);
  return d.toISOString().slice(0, 19) + '+08:00';
}

function command(overrides = {}) {
  return Object.assign(
    {
      id: crypto.randomUUID(),
      device_id: DEVICE,
      text: '幫我看今天下午有什麼行程',
      created_at: isoPlus8(T0),
      source: 'rokid-xiaomi-plugin',
      plugin_version: '0.2.0',
    },
    overrides
  );
}

function sign(secret, payload) {
  return crypto.createHmac('sha256', Buffer.from(secret, 'utf8')).update(Buffer.from(payload, 'utf8')).digest('hex');
}

function envelopeFor(cmd, secret = SECRET) {
  const payload = typeof cmd === 'string' ? cmd : JSON.stringify(cmd);
  return JSON.stringify({ payload, sig: sign(secret, payload) });
}

function post(env, body) {
  const out = env.gs.doPost({ postData: { contents: body, type: 'application/json', length: Buffer.byteLength(body) } });
  assert.strictEqual(out._mime, 'JSON');
  return out.getContent();
}

function get(env, parameter) {
  const out = env.gs.doGet({ parameter });
  assert.strictEqual(out._mime, 'JSON');
  return out.getContent();
}

function ready(options = {}) {
  const env = createEnv(Object.assign({ now: T0 }, options));
  env.gs.setup();
  env.store.set('HMAC_SECRET', options.secret || SECRET);
  return env;
}

const GENERIC = '{"ok":false}';

console.log('Code.gs harness');

// ---- setup ----
test('setup creates folders, sheet, token, device and one trigger; idempotent', () => {
  const env = createEnv({ now: T0 });
  env.gs.setup();
  const first = Object.fromEntries(env.store);
  for (const k of ['ROOT_FOLDER_ID', 'INBOX_FOLDER_ID', 'DONE_FOLDER_ID', 'AUDIT_SHEET_ID', 'PING_TOKEN']) {
    assert.ok(first[k], k);
  }
  assert.strictEqual(first.ALLOWED_DEVICE, DEVICE);
  assert.strictEqual(first.HMAC_SECRET, undefined, 'setup must not create HMAC_SECRET');
  assert.match(first.PING_TOKEN, /^[A-Za-z0-9_-]{43,}$/);
  assert.strictEqual(Buffer.from(first.PING_TOKEN, 'base64url').length, 32);
  const root = env.folders.get(first.ROOT_FOLDER_ID);
  assert.strictEqual(root.getName(), '小蜜佇列');
  assert.strictEqual(env.folders.get(first.INBOX_FOLDER_ID).getName(), 'inbox');
  assert.strictEqual(env.folders.get(first.DONE_FOLDER_ID).getName(), 'done');
  assert.strictEqual(env.files.get(first.AUDIT_SHEET_ID)._parent, first.ROOT_FOLDER_ID, 'sheet lives in 小蜜佇列');
  assert.strictEqual(env.files.get(first.AUDIT_SHEET_ID).getName(), '小蜜佇列-稽核');
  assert.deepStrictEqual(env.auditRows()[0], ['received_at', 'id', 'device_id', 'result']);
  assert.strictEqual(env.triggers.length, 1);
  assert.deepStrictEqual(env.triggers[0].spec, { fn: 'cleanup', everyDays: 1, atHour: 4 });

  env.store.set('ALLOWED_DEVICE', 'revoked'); // a revocation must survive a re-run
  env.gs.setup();
  const second = Object.fromEntries(env.store);
  for (const k of ['ROOT_FOLDER_ID', 'INBOX_FOLDER_ID', 'DONE_FOLDER_ID', 'AUDIT_SHEET_ID', 'PING_TOKEN']) {
    assert.strictEqual(second[k], first[k], k + ' unchanged');
  }
  assert.strictEqual(second.ALLOWED_DEVICE, 'revoked');
  assert.strictEqual(env.triggers.length, 1, 'no duplicate trigger');
  assert.strictEqual([...env.folders.values()].filter((f) => f.getName() === '小蜜佇列').length, 1);
  assert.strictEqual(env.auditRows().length, 1, 'no second header');
});

test('setup logs no secret', () => {
  const env = createEnv({ now: T0 });
  env.store.set('HMAC_SECRET', SECRET);
  env.gs.setup();
  env.gs.setup();
  env.gs.rotatePingToken();
  const all = env.logs.join('\n');
  assert.ok(!all.includes(SECRET));
  assert.ok(!all.includes(env.store.get('PING_TOKEN')));
  assert.ok(env.logs.length >= 2);
});

test('setup returns nothing', () => {
  const env = createEnv({ now: T0 });
  assert.strictEqual(env.gs.setup(), undefined);
});

// ---- cross-check vector with the Kotlin side ----
test('shared HMAC vector matches (same as Kotlin EnvelopeTest and openssl)', () => {
  const env = createEnv({ now: T0 });
  assert.strictEqual(env.gs.hmacHex_(vector.secret, vector.payload), vector.sig);
  assert.strictEqual(sign(vector.secret, vector.payload), vector.sig);
  // The Kotlin builder must produce this exact envelope string; the server must accept it.
  assert.strictEqual(JSON.parse(vector.envelope).payload, vector.payload);
  assert.strictEqual(JSON.parse(vector.envelope).sig, vector.sig);
});

test('the Kotlin-format vector envelope is accepted end to end', () => {
  const env = ready({ secret: vector.secret, now: Date.parse(JSON.parse(vector.payload).created_at) + 2000 });
  const res = JSON.parse(post(env, vector.envelope));
  assert.strictEqual(res.ok, true);
  assert.strictEqual(res.id, '3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03');
  const [file] = env.filesIn('INBOX_FOLDER_ID');
  assert.strictEqual(JSON.parse(file._content).text, JSON.parse(vector.payload).text);
});

// ---- doPost success ----
test('valid command: inbox file, LATEST_*, audit ok, response without text', () => {
  const env = ready();
  const cmd = command({ text: '提醒我下午三點打電話給會計師' });
  const body = post(env, envelopeFor(cmd));
  const res = JSON.parse(body);
  assert.deepStrictEqual(Object.keys(res).sort(), ['id', 'ok', 'received_at']);
  assert.strictEqual(res.ok, true);
  assert.strictEqual(res.id, cmd.id);
  assert.strictEqual(res.received_at, '2026-12-20T11:43:30+08:00');
  assert.ok(!body.includes('會計師'));

  const inbox = env.filesIn('INBOX_FOLDER_ID');
  assert.strictEqual(inbox.length, 1);
  assert.strictEqual(inbox[0].getName(), `20261220-114330_${cmd.id}.json`);
  assert.strictEqual(inbox[0].getMimeType(), 'application/json');
  const stored = JSON.parse(inbox[0]._content);
  assert.deepStrictEqual(stored, Object.assign({}, cmd, { received_at: '2026-12-20T11:43:30+08:00', status: 'pending' }));

  assert.strictEqual(env.store.get('LATEST_ID'), cmd.id);
  assert.strictEqual(env.store.get('LATEST_AT'), '2026-12-20T11:43:30+08:00');
  const rows = env.auditRows();
  assert.deepStrictEqual(rows[rows.length - 1], ['2026-12-20T11:43:30+08:00', cmd.id, DEVICE, 'ok']);
  assert.ok(!JSON.stringify(rows).includes('會計師'));
  assert.strictEqual(env.lockState.held, false, 'lock released');
});

test('1,000 code points of emoji (2,000 UTF-16 units) is accepted', () => {
  const env = ready();
  const res = JSON.parse(post(env, envelopeFor(command({ text: '🙂'.repeat(1000) }))));
  assert.strictEqual(res.ok, true);
});

test('timestamps within the window on both sides are accepted', () => {
  const env = ready();
  assert.strictEqual(JSON.parse(post(env, envelopeFor(command({ created_at: isoPlus8(T0 - 5 * MIN) })))).ok, true);
  assert.strictEqual(JSON.parse(post(env, envelopeFor(command({ created_at: isoPlus8(T0 + 5 * MIN) })))).ok, true);
  assert.strictEqual(JSON.parse(post(env, envelopeFor(command({ created_at: '2026-12-20T03:43:30Z' })))).ok, true);
});

// ---- doPost failures ----
function expectFailure(name, makeBody, expectedBody, reason, options) {
  test(name, () => {
    const env = ready(options);
    if (options && options.prepare) options.prepare(env);
    const before = env.filesIn('INBOX_FOLDER_ID').length;
    const body = post(env, makeBody(env));
    assert.strictEqual(body, expectedBody);
    assert.strictEqual(env.filesIn('INBOX_FOLDER_ID').length, before, 'nothing written');
    const rows = env.auditRows();
    assert.strictEqual(rows[rows.length - 1][3], reason);
    assert.ok(!JSON.stringify(rows).includes('秘密指令'), 'audit never has text');
    assert.ok(!body.includes('秘密指令'));
    assert.strictEqual(env.lockState.held, false);
  });
}

const secretText = { text: '秘密指令' };
expectFailure('body over 8 KB → generic', () => 'x'.repeat(8 * 1024 + 1), GENERIC, 'too_large');
expectFailure('8 KB counted in UTF-8 bytes', () => '中'.repeat(2731), GENERIC, 'too_large');
expectFailure('envelope not JSON → generic', () => 'not json', GENERIC, 'bad_envelope');
expectFailure('envelope missing sig → generic', () => JSON.stringify({ payload: '{}' }), GENERIC, 'bad_envelope');
expectFailure('envelope is an array → generic', () => '[1,2]', GENERIC, 'bad_envelope');
expectFailure('HMAC_SECRET not set → generic', () => envelopeFor(command(secretText)), GENERIC, 'no_secret', {
  prepare: (env) => env.store.delete('HMAC_SECRET'),
});
expectFailure('wrong secret → generic', () => envelopeFor(command(secretText), 'other-secret'), GENERIC, 'bad_sig');
expectFailure('uppercase hex sig → generic', () => {
  const p = JSON.stringify(command(secretText));
  return JSON.stringify({ payload: p, sig: sign(SECRET, p).toUpperCase() });
}, GENERIC, 'bad_sig');
expectFailure('truncated sig → generic', () => {
  const p = JSON.stringify(command(secretText));
  return JSON.stringify({ payload: p, sig: sign(SECRET, p).slice(0, 63) });
}, GENERIC, 'bad_sig');
expectFailure('tampered payload → generic', () => {
  const p = JSON.stringify(command(secretText));
  return JSON.stringify({ payload: p.replace('秘密指令', '秘密指令！'), sig: sign(SECRET, p) });
}, GENERIC, 'bad_sig');
expectFailure('signed payload not JSON → generic', () => envelopeFor('not json'), GENERIC, 'bad_payload');
expectFailure('missing field → generic', () => {
  const c = command(secretText);
  delete c.source;
  return envelopeFor(c);
}, GENERIC, 'bad_payload');
expectFailure('id not uuid v4 → generic', () => envelopeFor(command(Object.assign({ id: '3f2b8c1e-9a4d-1c7e-8f10-2b6a5d9e1c03' }, secretText))), GENERIC, 'bad_payload');
expectFailure('created_at without offset → generic', () => envelopeFor(command(Object.assign({ created_at: '2026-12-20T11:43:30' }, secretText))), GENERIC, 'bad_payload');
expectFailure('text not a string → generic', () => envelopeFor(command({ text: 42 })), GENERIC, 'bad_payload');
expectFailure('wrong device → generic', () => envelopeFor(command(Object.assign({ device_id: 'someone-else' }, secretText))), GENERIC, 'wrong_device');
expectFailure('revoked device → generic', () => envelopeFor(command(secretText)), GENERIC, 'wrong_device', {
  prepare: (env) => env.store.set('ALLOWED_DEVICE', 'revoked'),
});
expectFailure('created_at 5 min + 1 s old → clock', () => envelopeFor(command(Object.assign({ created_at: isoPlus8(T0 - 5 * MIN - 1000) }, secretText))), '{"ok":false,"error":"clock"}', 'clock');
expectFailure('created_at 6 min ahead → clock', () => envelopeFor(command(Object.assign({ created_at: isoPlus8(T0 + 6 * MIN) }, secretText))), '{"ok":false,"error":"clock"}', 'clock');
expectFailure('empty text → generic', () => envelopeFor(command({ text: '   ' })), GENERIC, 'empty_text');
expectFailure('1,001 code points → too_long', () => envelopeFor(command({ text: '秘密指令' + '字'.repeat(997) })), '{"ok":false,"error":"too_long"}', 'too_long');
expectFailure('lock unavailable → generic', () => envelopeFor(command(secretText)), GENERIC, 'busy', {
  prepare: (env) => {
    env.lockState.contended = true;
  },
});
expectFailure('Drive write fails → generic', () => envelopeFor(command(secretText)), GENERIC, 'write_failed', { failWrites: true });

test('clock / too_long are unreachable without a valid signature', () => {
  const env = ready();
  const stale = envelopeFor(command({ created_at: isoPlus8(T0 - 60 * MIN) }), 'wrong');
  const long = envelopeFor(command({ text: '字'.repeat(1001) }), 'wrong');
  assert.strictEqual(post(env, stale), GENERIC);
  assert.strictEqual(post(env, long), GENERIC);
});

test('resend of an accepted id → idempotent ok (duplicate), still a single file', () => {
  const env = ready();
  const body = envelopeFor(command());
  const first = JSON.parse(post(env, body));
  assert.strictEqual(first.ok, true);
  env.clock.now += 30 * 1000;
  const again = JSON.parse(post(env, body));
  assert.strictEqual(again.ok, true);
  assert.strictEqual(again.duplicate, true);
  assert.strictEqual(again.id, first.id);
  assert.strictEqual(again.received_at, first.received_at);
  assert.ok(!('text' in again), 'no text echoed');
  assert.strictEqual(env.filesIn('INBOX_FOLDER_ID').length, 1);
  assert.strictEqual(env.auditRows().slice(-1)[0][3], 'duplicate');
});

test('legacy numeric SEEN_IDS entries are still honoured', () => {
  const env = ready();
  const cmd = command();
  env.store.set('SEEN_IDS', JSON.stringify({ [cmd.id]: env.clock.now }));
  const again = JSON.parse(post(env, envelopeFor(cmd)));
  assert.strictEqual(again.ok, true);
  assert.strictEqual(again.duplicate, true);
  assert.strictEqual(env.filesIn('INBOX_FOLDER_ID').length, 0);
});

test('seen ids are pruned after 15 minutes; an old replay then fails on the clock', () => {
  const env = ready();
  const body = envelopeFor(command());
  post(env, body);
  env.clock.now += 16 * MIN;
  post(env, envelopeFor(command({ created_at: isoPlus8(env.clock.now) })));
  const seen = JSON.parse(env.store.get('SEEN_IDS'));
  assert.strictEqual(Object.keys(seen).length, 1, 'first id pruned');
  assert.strictEqual(post(env, body), '{"ok":false,"error":"clock"}');
});

test('all generic failures are byte-identical', () => {
  const env = ready();
  const bodies = [
    'x',
    JSON.stringify({ payload: 1, sig: 'a' }),
    envelopeFor(command(), 'wrong'),
    envelopeFor(command({ device_id: 'x' })),
    envelopeFor(command({ text: '' })),
  ];
  const results = new Set(bodies.map((b) => post(env, b)));
  assert.deepStrictEqual([...results], [GENERIC]);
});

test('secrets never appear in responses or logs', () => {
  const env = ready();
  const outputs = [post(env, envelopeFor(command())), post(env, 'bad'), post(env, envelopeFor(command(), 'wrong'))];
  const token = env.store.get('PING_TOKEN');
  outputs.push(get(env, { action: 'ping', token }));
  const everything = outputs.join('\n') + env.logs.join('\n') + JSON.stringify(env.auditRows());
  assert.ok(!everything.includes(SECRET));
  assert.ok(!everything.includes(token));
});

// ---- doGet ----
test('ping before any command → nulls', () => {
  const env = ready();
  const token = env.store.get('PING_TOKEN');
  assert.strictEqual(get(env, { action: 'ping', token }), '{"latest_id":null,"latest_at":null}');
});

test('ping returns latest and never lists Drive or the sheet', () => {
  const env = ready();
  const cmd = command();
  post(env, envelopeFor(cmd));
  const token = env.store.get('PING_TOKEN');
  const drive = env.calls.drive;
  const sheet = env.calls.spreadsheet;
  const res = JSON.parse(get(env, { action: 'ping', token }));
  assert.deepStrictEqual(res, { latest_id: cmd.id, latest_at: '2026-12-20T11:43:30+08:00' });
  assert.strictEqual(env.calls.drive, drive, 'no Drive call');
  assert.strictEqual(env.calls.spreadsheet, sheet, 'no Sheet call (pings are not audited)');
});

test('bad / missing token and other requests → generic', () => {
  const env = ready();
  const token = env.store.get('PING_TOKEN');
  const cases = [
    { action: 'ping', token: token.slice(0, -1) },
    { action: 'ping', token: token + 'x' },
    { action: 'ping', token: '' },
    { action: 'ping' },
    { action: 'list', token },
    {},
  ];
  for (const p of cases) assert.strictEqual(get(env, p), GENERIC, JSON.stringify(Object.keys(p)));
  assert.strictEqual(env.gs.doGet(undefined).getContent(), GENERIC);
});

test('ping without a configured token → generic', () => {
  const env = ready();
  env.store.delete('PING_TOKEN');
  assert.strictEqual(get(env, { action: 'ping', token: 'anything' }), GENERIC);
});

// ---- cleanup ----
function seedOld(env) {
  post(env, envelopeFor(command({ created_at: isoPlus8(env.clock.now) })));
  const doneId = env.store.get('DONE_FOLDER_ID');
  const [inboxFile] = env.filesIn('INBOX_FOLDER_ID');
  // Pretend 小蜜 processed it into done/ and a second one is still pending.
  inboxFile.moveTo(env.folders.get(doneId));
  post(env, envelopeFor(command({ created_at: isoPlus8(env.clock.now) })));
}

test('cleanup without Advanced Drive trashes files older than 7 days and prunes audit rows', () => {
  const env = ready();
  seedOld(env);
  env.clock.now += 7 * DAY + MIN;
  post(env, envelopeFor(command({ created_at: isoPlus8(env.clock.now) }))); // fresh one stays
  env.gs.cleanup();
  assert.strictEqual(env.filesIn('INBOX_FOLDER_ID').length, 1);
  assert.strictEqual(env.filesIn('DONE_FOLDER_ID').length, 0);
  const trashed = [...env.files.values()].filter((f) => f._trashed);
  assert.strictEqual(trashed.length, 2);
  assert.ok(trashed.every((f) => !f._deleted), 'trash, not permanent');
  const rows = env.auditRows();
  assert.strictEqual(rows.length, 2, 'header + the fresh row');
  assert.strictEqual(rows[0][0], 'received_at');
  assert.ok(env.logs.some((l) => l.includes('丟垃圾桶 2')));
});

test('cleanup with Advanced Drive removes permanently', () => {
  const env = ready({ advancedDrive: true });
  seedOld(env);
  env.clock.now += 8 * DAY;
  env.gs.cleanup();
  const gone = [...env.files.values()].filter((f) => f._deleted);
  assert.strictEqual(gone.length, 2);
  assert.ok(gone.every((f) => !f._trashed));
  assert.ok(env.logs.some((l) => l.includes('永久刪除 2')));
});

test('cleanup keeps files and rows newer than 7 days', () => {
  const env = ready();
  seedOld(env);
  env.clock.now += 6 * DAY;
  env.gs.cleanup();
  assert.strictEqual(env.filesIn('INBOX_FOLDER_ID').length + env.filesIn('DONE_FOLDER_ID').length, 2);
  assert.strictEqual(env.auditRows().length, 3);
});

test('cleanup handles Date cells (Sheets may convert ISO strings)', () => {
  const env = ready();
  post(env, envelopeFor(command()));
  const rows = env.auditRows();
  rows[1][0] = new Date(Date.parse(rows[1][0]));
  env.clock.now += 8 * DAY;
  env.gs.cleanup();
  assert.strictEqual(env.auditRows().length, 1);
});

// ---- helpers ----
test('helpers: code points, UTF-8 length, Taipei time, constant-time compare', () => {
  const env = createEnv();
  const g = env.gs;
  assert.strictEqual(g.codePointLength_('a中🙂'), 3);
  assert.strictEqual(g.codePointLength_('\ud83d'), 1, 'lone surrogate counts 1 like Java');
  assert.strictEqual(g.utf8Length_('a中🙂'), 1 + 3 + 4);
  assert.strictEqual(g.isoTaipei_(new Date(Date.parse('2026-12-20T16:30:00Z'))), '2026-12-21T00:30:00+08:00');
  assert.strictEqual(g.stampTaipei_(new Date(Date.parse('2026-12-20T16:30:05Z'))), '20261221-003005');
  assert.strictEqual(g.constantTimeEquals_('abc', 'abc'), true);
  assert.strictEqual(g.constantTimeEquals_('abc', 'abd'), false);
  assert.strictEqual(g.constantTimeEquals_('abc', 'ab'), false);
  assert.strictEqual(g.constantTimeEquals_('abc', 'abcd'), false);
  assert.strictEqual(g.constantTimeEquals_('abc', null), false);
  assert.strictEqual(g.bytesToHex_([-1, 0, 15, 16, 127, -128]), 'ff000f107f80');
});

console.log(`\n${passed} passed, ${failures.length} failed`);
if (failures.length) process.exit(1);
