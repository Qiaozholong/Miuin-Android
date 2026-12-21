/**
 * Offline Node ESM tests for assets/history.js.
 * Synthetic data only; no native host, device, network or live user data.
 */
import assert from 'node:assert/strict';

const realSetTimeout = globalThis.setTimeout.bind(globalThis);
const realClearTimeout = globalThis.clearTimeout.bind(globalThis);
const tick = () => new Promise((resolve) => realSetTimeout(resolve, 0));
const HISTORY_URL = new URL('../../assets/history.js', import.meta.url);
const ID_PATTERN = /^history-[A-Za-z0-9-]{1,56}$/;

let importCounter = 0;
async function freshHistory(host) {
  importCounter += 1;
  const win = {};
  if (host !== null && host !== undefined) {
    win.MiuinHost = host;
  }
  globalThis.window = win;
  const url = new URL(HISTORY_URL.href);
  url.searchParams.set('case', String(importCounter));
  return import(url.href);
}

function setHost(host) {
  globalThis.window = host ? { MiuinHost: host } : {};
}

function makeHost(initialStore = '') {
  const host = {
    store: initialStore,
    loadCalls: [],
    saveCalls: [],
    loadHandler: null,
    saveHandler: null,
    historyLoad(id) {
      host.loadCalls.push(id);
      if (host.loadHandler) {
        return host.loadHandler(id);
      }
      globalThis.window.onMiuinHistory(id, { ok: true, value: host.store });
    },
    historySave(id, json) {
      host.saveCalls.push({ id, json });
      if (host.saveHandler) {
        return host.saveHandler(id, json);
      }
      host.store = json;
      globalThis.window.onMiuinHistory(id, { ok: true, value: true });
    }
  };
  return host;
}

function sampleState(title = 'chat', messageText = 'hello') {
  return {
    version: 1,
    activeId: 's1',
    sessions: [
      {
        id: 's1',
        title,
        updatedAt: 1700000000000,
        messages: [{ role: 'user', text: messageText }]
      }
    ]
  };
}

async function expectReject(promise, check) {
  let error = null;
  try {
    await promise;
  } catch (err) {
    error = err;
  }
  assert.ok(error instanceof Error, 'expected a rejection with an Error');
  if (check) {
    check(error);
  }
  return error;
}

function utf8Bytes(text) {
  return new TextEncoder().encode(text).length;
}

const passed = [];
function pass(name) {
  passed.push(name);
  console.log(`PASS ${name}`);
}

async function testEmptyStoreLoad() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  assert.equal(typeof globalThis.window.onMiuinHistory, 'function');
  const state = await mod.loadHistory();
  assert.deepEqual(state, { version: 1, activeId: '', sessions: [] });
  assert.equal(host.loadCalls.length, 1);
  const id = host.loadCalls[0];
  assert.match(id, ID_PATTERN);
  assert.ok(id.length <= 64 && id.startsWith('history-'));
  assert.equal(host.saveCalls.length, 0);
  pass('empty store load returns empty state with valid history- id');
}

async function testLoadValidAndClone() {
  const stored = {
    version: 1,
    activeId: 's2',
    extra: 'ignored',
    sessions: [
      {
        id: 's1',
        title: 'first',
        updatedAt: 100,
        ignored: true,
        messages: [
          { role: 'user', text: '你好' },
          { role: 'assistant', text: '在的' }
        ]
      },
      {
        id: 's2',
        title: 'second',
        updatedAt: 200,
        messages: [{ role: 'assistant', text: 'latest' }]
      }
    ]
  };
  const host = makeHost(JSON.stringify(stored));
  const mod = await freshHistory(host);
  const state = await mod.loadHistory();
  assert.deepEqual(state, {
    version: 1,
    activeId: 's2',
    sessions: [
      {
        id: 's1',
        title: 'first',
        updatedAt: 100,
        messages: [
          { role: 'user', text: '你好' },
          { role: 'assistant', text: '在的' }
        ]
      },
      {
        id: 's2',
        title: 'second',
        updatedAt: 200,
        messages: [{ role: 'assistant', text: 'latest' }]
      }
    ]
  });
  state.sessions[0].messages[0].text = 'mutated';
  state.sessions.length = 0;
  const again = await mod.loadHistory();
  assert.equal(again.sessions.length, 2);
  assert.equal(again.sessions[0].messages[0].text, '你好');
  pass('valid load parses, ignores extra fields, and returns a detached clone');
}

async function testSaveRoundtrip() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const state = sampleState('我的会话', '你好，Miuin');
  assert.equal(host.saveCalls.length, 0);
  const result = await mod.saveHistory(state);
  assert.equal(result, undefined);
  assert.equal(host.saveCalls.length, 1);
  const saved = host.saveCalls[0];
  assert.match(saved.id, ID_PATTERN);
  assert.ok(saved.id.length <= 64);
  assert.equal(saved.id, host.saveCalls[0].id);
  const parsed = JSON.parse(saved.json);
  assert.deepEqual(parsed, state);
  assert.equal(host.store, saved.json);
  const reloaded = await mod.loadHistory();
  assert.deepEqual(reloaded, state);
  pass('save invokes native historySave once and round-trips via load');
}

async function testSaveSnapshotOnCall() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const pending = [];
  host.saveHandler = (id, json) => {
    pending.push({ id, json });
  };
  const state = sampleState('original');
  const promise = mod.saveHistory(state);
  state.sessions[0].title = 'mutated-after-call';
  state.sessions[0].messages[0].text = 'changed';
  assert.equal(pending.length, 1);
  assert.equal(JSON.parse(pending[0].json).sessions[0].title, 'original');
  globalThis.window.onMiuinHistory(pending[0].id, { ok: true, value: true });
  await promise;
  assert.equal(host.saveCalls.length, 1);
  pass('save snapshots state synchronously before queued native write');
}

async function testCoalescedSequentialWrites() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const pending = [];
  host.saveHandler = (id, json) => {
    pending.push({ id, json });
  };

  const p1 = mod.saveHistory(sampleState('s1'));
  assert.equal(pending.length, 1, 'first save starts immediately');
  const p2 = mod.saveHistory(sampleState('s2'));
  const p3 = mod.saveHistory(sampleState('s3'));
  await tick();
  assert.equal(pending.length, 1, 'later saves must wait for the in-flight save');
  assert.equal(JSON.parse(pending[0].json).sessions[0].title, 's1');

  let p1Resolved = false;
  p1.then(() => {
    p1Resolved = true;
  });
  globalThis.window.onMiuinHistory(pending[0].id, { ok: true, value: true });
  await tick();
  assert.equal(p1Resolved, true);
  assert.equal(pending.length, 2, 'coalesced intermediate state into one write');
  assert.equal(JSON.parse(pending[1].json).sessions[0].title, 's3');

  let p2Resolved = false;
  let p3Resolved = false;
  p2.then(() => {
    p2Resolved = true;
  });
  p3.then(() => {
    p3Resolved = true;
  });
  await tick();
  assert.equal(p2Resolved, false, 'coalesced waiters resolve with the superseding write');
  assert.equal(p3Resolved, false);
  globalThis.window.onMiuinHistory(pending[1].id, { ok: true, value: true });
  await Promise.all([p1, p2, p3]);
  assert.equal(host.saveCalls.length, 2);
  assert.equal(pending.length, 2);
  await tick();
  assert.equal(pending.length, 2, 'no extra native write after coalescing');
  pass('writes are sequential and coalesced to the latest state');
}

async function testFirstCoalescedWriteFailure() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const pending = [];
  host.saveHandler = (id, json) => {
    pending.push({ id, json });
  };
  const p1 = mod.saveHistory(sampleState('s1'));
  const p2 = mod.saveHistory(sampleState('s2'));
  const p3 = mod.saveHistory(sampleState('s3'));
  await tick();
  assert.equal(pending.length, 1);
  globalThis.window.onMiuinHistory(pending[0].id, {
    ok: false,
    error: '磁盘空间不足'
  });
  await expectReject(p1, (err) => {
    assert.match(err.message, /保存失败/);
    assert.match(err.message, /磁盘空间不足/);
  });
  await tick();
  assert.equal(pending.length, 2);
  assert.equal(JSON.parse(pending[1].json).sessions[0].title, 's3');
  globalThis.window.onMiuinHistory(pending[1].id, { ok: true, value: true });
  await Promise.all([p2, p3]);
  pass('failed first write rejects its waiters while later coalesced write proceeds');
}

async function testSaveSyncThrowQueueContinues() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  let throwOnce = true;
  host.saveHandler = (id, json) => {
    if (throwOnce) {
      throwOnce = false;
      throw new Error('raw host exception');
    }
    globalThis.window.onMiuinHistory(id, { ok: true, value: true });
  };
  await expectReject(mod.saveHistory(sampleState('bad')), (err) => {
    assert.match(err.message, /保存失败/);
    assert.doesNotMatch(err.message, /raw host exception/);
  });
  await mod.saveHistory(sampleState('good'));
  assert.equal(host.saveCalls.length, 2);
  pass('synchronous host save throw rejects safely and queue keeps working');
}

async function testLoadFailureBlocksOverwrite() {
  const existing = JSON.stringify(sampleState('existing', 'important data'));
  const host = makeHost(existing);
  const mod = await freshHistory(host);
  host.loadHandler = (id) => {
    globalThis.window.onMiuinHistory(id, { ok: false, error: '存储不可用' });
  };
  await expectReject(mod.loadHistory(), (err) => {
    assert.match(err.message, /读取失败/);
    assert.match(err.message, /存储不可用/);
    assert.match(err.message, /已暂停保存/);
  });
  assert.equal(host.store, existing);
  await expectReject(mod.saveHistory(sampleState('new')), (err) => {
    assert.match(err.message, /已暂停保存/);
  });
  assert.equal(host.saveCalls.length, 0);
  assert.equal(host.store, existing);

  host.loadHandler = null;
  const loaded = await mod.loadHistory();
  assert.equal(loaded.sessions[0].messages[0].text, 'important data');
  await mod.saveHistory(sampleState('new'));
  assert.equal(host.saveCalls.length, 1);
  pass('failed load blocks saves until a later load succeeds; existing store untouched');
}

async function testInvalidReadsBlockOverwrite() {
  const cases = [
    { name: 'corrupt json', value: '{"version":1,' },
    {
      name: 'wrong version',
      value: JSON.stringify({ version: 2, activeId: '', sessions: [] })
    },
    {
      name: 'bad activeId type',
      value: JSON.stringify({ version: 1, activeId: 1, sessions: [] })
    },
    {
      name: 'system role',
      value: JSON.stringify({
        version: 1,
        activeId: 's1',
        sessions: [
          {
            id: 's1',
            title: 't',
            updatedAt: 1,
            messages: [{ role: 'system', text: 'secret' }]
          }
        ]
      })
    },
    {
      name: 'non-string message text',
      value: JSON.stringify({
        version: 1,
        activeId: 's1',
        sessions: [
          {
            id: 's1',
            title: 't',
            updatedAt: 1,
            messages: [{ role: 'user', text: 5 }]
          }
        ]
      })
    },
    {
      name: 'missing sessions array',
      value: JSON.stringify({ version: 1, activeId: '', sessions: {} })
    },
    {
      name: 'session id too long',
      value: JSON.stringify({
        version: 1,
        activeId: '',
        sessions: [
          {
            id: 's'.repeat(129),
            title: 't',
            updatedAt: 1,
            messages: []
          }
        ]
      })
    },
    {
      name: 'non-string load value',
      value: 123
    },
    {
      name: 'oversized store',
      value: `{"version":1,"activeId":"","sessions":[],"pad":"${'a'.repeat(
        2 * 1024 * 1024
      )}"}`
    }
  ];
  for (const testCase of cases) {
    const host = makeHost('ORIGINAL');
    const mod = await freshHistory(host);
    host.loadHandler = (id) => {
      globalThis.window.onMiuinHistory(id, { ok: true, value: testCase.value });
    };
    await expectReject(mod.loadHistory(), (err) => {
      assert.match(err.message, /已暂停保存/, `${testCase.name}: ${err.message}`);
    });
    await expectReject(mod.saveHistory(sampleState('overwrite')), (err) => {
      assert.match(err.message, /已暂停保存/);
    });
    assert.equal(host.saveCalls.length, 0, `${testCase.name}: no save attempted`);
    assert.equal(host.store, 'ORIGINAL', `${testCase.name}: store preserved`);
  }
  pass('corrupt, malformed and oversized reads reject and block overwriting saves');
}

async function testCallbackSafety() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const pendingLoads = [];
  host.loadHandler = (id) => {
    pendingLoads.push(id);
  };
  const loadPromise = mod.loadHistory();
  assert.equal(pendingLoads.length, 1);
  assert.doesNotThrow(() => {
    globalThis.window.onMiuinHistory(null, null);
    globalThis.window.onMiuinHistory('', { ok: true, value: '' });
    globalThis.window.onMiuinHistory('history_1', { ok: true, value: '' });
    globalThis.window.onMiuinHistory('not-history', { ok: true, value: '' });
    globalThis.window.onMiuinHistory(pendingLoads[0], undefined);
  });
  await expectReject(loadPromise, (err) => {
    assert.match(err.message, /无效/);
    assert.match(err.message, /已暂停保存/);
  });
  // Late / duplicate callbacks after settle must be ignored without throwing.
  assert.doesNotThrow(() => {
    globalThis.window.onMiuinHistory(pendingLoads[0], { ok: true, value: '' });
    globalThis.window.onMiuinHistory(pendingLoads[0], { ok: false, error: 'late' });
  });

  // Save callback with invalid value rejects safely and queue continues.
  host.loadHandler = null;
  await mod.loadHistory();
  const pendingSaves = [];
  host.saveHandler = (id, json) => {
    pendingSaves.push({ id, json });
  };
  const p1 = mod.saveHistory(sampleState('one'));
  assert.equal(pendingSaves.length, 1);
  globalThis.window.onMiuinHistory(pendingSaves[0].id, { ok: true, value: 'not-true' });
  await expectReject(p1, (err) => {
    assert.match(err.message, /无效/);
  });
  const p2 = mod.saveHistory(sampleState('two'));
  await tick();
  assert.equal(pendingSaves.length, 2);
  globalThis.window.onMiuinHistory(pendingSaves[1].id, { ok: true, value: true });
  await p2;
  // Duplicate late callback for the completed save does not throw or resolve anything.
  assert.doesNotThrow(() => {
    globalThis.window.onMiuinHistory(pendingSaves[1].id, { ok: false, error: 'late' });
  });
  pass('unknown, malformed, duplicate and late callbacks are handled safely');
}

async function testCallbackReinstalledBeforeCall() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  globalThis.window.onMiuinHistory = () => {};
  const state = await mod.loadHistory();
  assert.deepEqual(state, { version: 1, activeId: '', sessions: [] });
  pass('callback receiver is re-installed before each native request');
}

async function testTimeouts() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  host.loadHandler = () => {};
  host.saveHandler = () => {};
  const fastTimers = (fn, ms) =>
    ms >= 10000 ? realSetTimeout(fn, 0) : realSetTimeout(fn, ms);
  globalThis.setTimeout = fastTimers;
  try {
    await expectReject(mod.loadHistory(), (err) => {
      assert.match(err.message, /超时/);
      assert.match(err.message, /已暂停保存/);
    });
  } finally {
    globalThis.setTimeout = realSetTimeout;
  }
  await expectReject(mod.saveHistory(sampleState('blocked')), (err) => {
    assert.match(err.message, /已暂停保存/);
  });

  host.loadHandler = null;
  await mod.loadHistory();
  globalThis.setTimeout = fastTimers;
  try {
    await expectReject(mod.saveHistory(sampleState('slow')), (err) => {
      assert.match(err.message, /超时/);
    });
  } finally {
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearTimeout = realClearTimeout;
  }
  pass('load and save timeouts reject safely; load timeout blocks writes');
}

async function testNoHostMemoryOnly() {
  const warns = [];
  const originalWarn = console.warn;
  console.warn = (...args) => {
    warns.push(args.join(' '));
  };
  try {
    const mod = await freshHistory(null);
    const empty = await mod.loadHistory();
    assert.deepEqual(empty, { version: 1, activeId: '', sessions: [] });
    const state = sampleState('内存会话', '仅内存');
    await mod.saveHistory(state);
    assert.ok(warns.length >= 1, 'memory-only save must warn');
    assert.match(warns[0], /内存/);
    const loaded = await mod.loadHistory();
    assert.deepEqual(loaded, state);
    loaded.sessions[0].title = 'mutated';
    const reloaded = await mod.loadHistory();
    assert.equal(reloaded.sessions[0].title, '内存会话');

    // Host object without history methods also degrades to memory only.
    setHost({ run() {}, linux() {} });
    const second = await freshHistory({ run() {} });
    await second.saveHistory(sampleState('内存二'));
    assert.ok(warns.length >= 2);
    const secondLoaded = await second.loadHistory();
    assert.equal(secondLoaded.sessions[0].title, '内存二');
  } finally {
    console.warn = originalWarn;
  }
  pass('missing host or missing history methods degrade to memory-only with warning');
}

async function testCaps() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const sessions = [];
  for (let i = 0; i < 35; i += 1) {
    const messages = [];
    for (let m = 0; m < 120; m += 1) {
      messages.push({ role: m % 2 === 0 ? 'user' : 'assistant', text: `m${i}-${m}` });
    }
    sessions.push({ id: `s${i}`, title: `title${i}`, updatedAt: i, messages });
  }
  const state = {
    version: 1,
    activeId: 's5',
    sessions: [
      ...sessions,
      // Invalid entries must be filtered defensively:
      { id: '', title: 'bad', updatedAt: 1, messages: [] },
      { id: 'x'.repeat(129), title: 'too-long-id', updatedAt: 1000, messages: [] },
      { id: 's-role', title: 'roles', updatedAt: 999, messages: [{ role: 'system', text: 'x' }, { role: 'tool', text: 'y' }, { role: 'user', text: 3 }, { role: 'assistant', text: 'ok' }] }
    ]
  };
  await mod.saveHistory(state);
  const saved = JSON.parse(host.saveCalls[0].json);
  assert.ok(saved.sessions.length <= 30);
  assert.equal(saved.sessions.length, 30);
  assert.ok(saved.sessions.some((s) => s.id === 's5'), 'active session kept');
  assert.ok(saved.sessions.some((s) => s.id === 's34'), 'newest sessions kept');
  assert.ok(!saved.sessions.some((s) => s.id === 's0'), 'oldest sessions dropped');
  assert.ok(!saved.sessions.some((s) => s.id === ''), 'invalid session dropped');
  assert.ok(!saved.sessions.some((s) => s.id.length > 128), 'over-long session id dropped');
  for (const session of saved.sessions) {
    assert.ok(session.messages.length <= 100);
    for (const message of session.messages) {
      assert.ok(message.role === 'user' || message.role === 'assistant');
      assert.equal(typeof message.text, 'string');
    }
  }
  const s5 = saved.sessions.find((s) => s.id === 's5');
  assert.equal(s5.messages.length, 100);
  assert.equal(s5.messages[0].text, 'm5-20');
  assert.equal(s5.messages[99].text, 'm5-119');
  const roleSession = saved.sessions.find((s) => s.id === 's-role');
  assert.deepEqual(roleSession.messages, [{ role: 'assistant', text: 'ok' }]);
  assert.equal(saved.activeId, 's5');

  // Unknown activeId becomes ''.
  await mod.saveHistory({ version: 1, activeId: 'missing', sessions: [sampleState().sessions[0]] });
  assert.equal(JSON.parse(host.saveCalls[1].json).activeId, '');
  pass('caps to 30 sessions and 100 messages, preserves active, filters invalid roles');
}

async function testSizeBoundTrimming() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  const sessions = [];
  for (let s = 0; s < 5; s += 1) {
    const messages = [];
    for (let m = 0; m < 100; m += 1) {
      const text =
        s === 4 && m === 99
          ? 'latest-active'
          : `${'中'.repeat(1500)}-${s}-${m}`;
      messages.push({ role: m % 2 === 0 ? 'user' : 'assistant', text });
    }
    sessions.push({
      id: `s${s}`,
      title: `会话${s}`,
      updatedAt: s,
      messages
    });
  }
  const state = { version: 1, activeId: 's4', sessions };
  assert.ok(utf8Bytes(JSON.stringify(state)) > 2 * 1024 * 1024);
  await mod.saveHistory(state);
  assert.equal(host.saveCalls.length, 1);
  const json = host.saveCalls[0].json;
  assert.ok(utf8Bytes(json) <= 2 * 1024 * 1024, 'saved JSON within 2 MiB UTF-8');
  const saved = JSON.parse(json);
  assert.ok(saved.sessions.length <= 30);
  for (const session of saved.sessions) {
    assert.ok(session.messages.length <= 100);
  }
  const active = saved.sessions.find((s) => s.id === 's4');
  assert.ok(active, 'active session preserved');
  assert.equal(active.messages[active.messages.length - 1].text, 'latest-active');
  const oldest = saved.sessions.find((s) => s.id === 's0');
  assert.ok(!oldest || oldest.messages.length < 100, 'oldest data trimmed first');
  pass('oversized state is trimmed to the 2 MiB UTF-8 bound keeping active latest');
}

async function testOversizedSingleActiveMessageRejected() {
  const host = makeHost('ORIGINAL');
  const mod = await freshHistory(host);
  host.store = '';
  await mod.loadHistory();
  const huge = {
    version: 1,
    activeId: 's1',
    sessions: [
      {
        id: 's1',
        title: 'huge',
        updatedAt: 1,
        messages: [{ role: 'user', text: 'x'.repeat(2 * 1024 * 1024 + 100) }]
      }
    ]
  };
  await expectReject(mod.saveHistory(huge), (err) => {
    assert.match(err.message, /2 MiB/);
  });
  assert.equal(host.saveCalls.length, 0);
  await mod.saveHistory(sampleState('small'));
  assert.equal(host.saveCalls.length, 1);
  pass('single active message over 2 MiB rejects without writing; queue recovers');
}

async function testSaveBeforeLoadRejected() {
  const host = makeHost('{"version":1,"activeId":"","sessions":[]}');
  const mod = await freshHistory(host);
  await expectReject(mod.saveHistory(sampleState('early')), (err) => {
    assert.match(err.message, /尚未读取/);
  });
  assert.equal(host.saveCalls.length, 0);
  await mod.loadHistory();
  await mod.saveHistory(sampleState('after-load'));
  assert.equal(host.saveCalls.length, 1);
  pass('host-mode save before successful load is refused to protect existing data');
}

async function testConcurrentLoadsOutOfOrder() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  const calls = [];
  host.loadHandler = (id) => {
    calls.push(id);
  };
  const p1 = mod.loadHistory();
  const p2 = mod.loadHistory();
  assert.equal(calls.length, 2);
  assert.notEqual(calls[0], calls[1]);
  for (const id of calls) {
    assert.match(id, ID_PATTERN);
    assert.ok(id.length <= 64);
  }
  const state2 = {
    version: 1,
    activeId: '',
    sessions: [{ id: 'b', title: 'two', updatedAt: 2, messages: [] }]
  };
  const state1 = {
    version: 1,
    activeId: '',
    sessions: [{ id: 'a', title: 'one', updatedAt: 1, messages: [] }]
  };
  globalThis.window.onMiuinHistory(calls[1], { ok: true, value: JSON.stringify(state2) });
  const r2 = await p2;
  assert.deepEqual(r2, state2);
  globalThis.window.onMiuinHistory(calls[0], { ok: true, value: JSON.stringify(state1) });
  const r1 = await p1;
  assert.deepEqual(r1, state1);
  pass('concurrent loads use unique ids and settle out of order independently');
}

async function testNativeErrorMessageSanitized() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  host.loadHandler = (id) => {
    globalThis.window.onMiuinHistory(id, {
      ok: false,
      error: `坏\u0000\n了${'❗'.repeat(500)}`
    });
  };
  const err = await expectReject(mod.loadHistory());
  assert.doesNotMatch(err.message, /[\u0000-\u001F]/);
  assert.ok(err.message.length <= 400);
  pass('native error text is sanitized and length-bounded');
}

async function testInvalidSaveStateRejected() {
  const host = makeHost('');
  const mod = await freshHistory(host);
  await mod.loadHistory();
  await expectReject(mod.saveHistory(null), (err) => {
    assert.match(err.message, /无效/);
  });
  await expectReject(mod.saveHistory({ version: 2, activeId: '', sessions: [] }), (err) => {
    assert.match(err.message, /版本/);
  });
  await expectReject(mod.saveHistory({ version: 1, activeId: '', sessions: 'no' }), (err) => {
    assert.match(err.message, /无效/);
  });
  assert.equal(host.saveCalls.length, 0);
  await mod.saveHistory(sampleState('ok'));
  assert.equal(host.saveCalls.length, 1);
  pass('invalid save state rejects with safe errors and does not write');
}

export async function runHistoryTests() {
  const tests = [
    testEmptyStoreLoad,
    testLoadValidAndClone,
    testSaveRoundtrip,
    testSaveSnapshotOnCall,
    testCoalescedSequentialWrites,
    testFirstCoalescedWriteFailure,
    testSaveSyncThrowQueueContinues,
    testLoadFailureBlocksOverwrite,
    testInvalidReadsBlockOverwrite,
    testCallbackSafety,
    testCallbackReinstalledBeforeCall,
    testTimeouts,
    testNoHostMemoryOnly,
    testCaps,
    testSizeBoundTrimming,
    testOversizedSingleActiveMessageRejected,
    testSaveBeforeLoadRejected,
    testConcurrentLoadsOutOfOrder,
    testNativeErrorMessageSanitized,
    testInvalidSaveStateRejected
  ];
  for (const test of tests) {
    await test();
  }
  return passed;
}

if (import.meta.url === `file:///${process.argv[1].replace(/\\/g, '/')}`) {
  runHistoryTests()
    .then((names) => {
      console.log(`\nALL PASSED: ${names.length} history test groups.`);
    })
    .catch((err) => {
      console.error(err);
      process.exitCode = 1;
    });
}
