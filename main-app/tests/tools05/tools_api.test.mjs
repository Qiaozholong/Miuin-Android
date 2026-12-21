import assert from 'node:assert/strict';
import { createToolClient, TOOL_CLIENT_LIMITS, validateSessionId, validateToolName } from '../../assets/tools-api.js';
import * as bridge from '../../assets/bridge.js';
import { createMockHost } from './mock_host.mjs';

async function withHost(host, fn) {
  const prevWindow = globalThis.window;
  globalThis.window = host === undefined ? {} : { MiuinHost: host };
  try {
    return await fn();
  } finally {
    if (prevWindow === undefined) delete globalThis.window;
    else globalThis.window = prevWindow;
  }
}

export async function runToolsApiTests() {
  const results = [];
  async function test(name, fn) {
    await fn();
    results.push(name);
  }

  await test('tools-api: exports, argument/session validation and size limits reject locally without host calls', async () => {
    assert.equal(typeof createToolClient, 'function');
    assert.throws(() => createToolClient(), TypeError);
    assert.throws(() => createToolClient('bad'), TypeError);
    assert.equal(TOOL_CLIENT_LIMITS.MAX_SESSION_ID_CHARS, 96);
    assert.equal(validateSessionId('sess-1'), true);
    assert.equal(validateSessionId(''), false);
    assert.equal(validateSessionId('a b'), false);
    assert.equal(validateSessionId('a'.repeat(97)), false);
    assert.equal(validateSessionId('a'.repeat(96)), true);
    assert.equal(validateToolName('list_directory'), true);
    assert.equal(validateToolName('Bad'), false);
    assert.equal(validateToolName(''), false);

    let hostCalls = 0;
    await withHost(
      {
        toolRequest() {
          hostCalls += 1;
        },
        cancel() {},
      },
      async () => {
        let session = 'draft';
        const client = createToolClient(() => session);
        assert.equal(typeof client.call, 'function');
        assert.equal(typeof client.cancel, 'function');
        assert.equal(typeof client.policy, 'function');
        assert.equal(typeof client.subscribe, 'function');

        await assert.rejects(() => client.call('Bad Tool', {}), /工具名称无效/);
        await assert.rejects(() => client.call('list_directory', null), /工具参数格式无效/);
        await assert.rejects(() => client.call('list_directory', []), /工具参数格式无效/);
        // circular args cannot serialize
        const circular = {};
        circular.self = circular;
        await assert.rejects(() => client.call('list_directory', circular), /无法序列化/);
        // oversized args rejected before crossing bridge
        const huge = { path: '', text: 'a'.repeat(TOOL_CLIENT_LIMITS.MAX_TOOL_ARGS_BYTES) };
        await assert.rejects(() => client.call('write_file', huge), /256 KiB/);
        // invalid session ids rejected locally
        for (const bad of ['', 'a'.repeat(97), 'bad id', 'bad/id']) {
          session = bad;
          await assert.rejects(() => client.call('list_directory', { path: '' }), /会话编号无效/);
        }
        session = 'valid_1';
        await assert.rejects(() => createToolClient(() => { throw new Error('boom'); }).call('list_directory', { path: '' }), /无法确定当前会话编号/);
        assert.equal(hostCalls, 0, 'invalid calls must never reach the host');
      }
    );
  });

  await test('tools-api: routes by name with tool- IDs, sessionId, JSON args and resolves object values', async () => {
    const mock = createMockHost({
      files: { 'notes.txt': 'hello\nworld' },
      handlers: {
        future_tool: () => ({ accepted: true }),
      },
    });
    await withHost(mock.host, async () => {
      const client = createToolClient(() => 'sess-42');
      const res = await client.call('list_directory', { path: '' });
      assert.equal(Array.isArray(res.entries), true);
      assert.equal(res.entries[0].path, 'notes.txt');
      assert.equal(mock.calls.length, 1);
      const call = mock.calls[0];
      assert.equal(call.sessionId, 'sess-42');
      assert.equal(call.tool, 'list_directory');
      assert.equal(call.argsJson, '{"path":""}');
      assert.ok(/^tool-[A-Za-z0-9_-]+$/.test(call.id));
      assert.ok(call.id.length <= 64);

      // Any valid tool name routes by name without a JS allowlist switch.
      const read = await client.call('read_file', { path: 'notes.txt' });
      assert.equal(read.text, 'hello\nworld');
      assert.equal(mock.calls[1].tool, 'read_file');

      // Unknown but well-formed tool names still route by name (native decides).
      const unknown = await client.call('future_tool', { a: 1 });
      assert.deepEqual(unknown, { accepted: true });
      assert.equal(mock.calls[2].tool, 'future_tool');

      // session_changed action is routed with the current session id and empty args.
      const changed = await client.call('session_changed', {});
      assert.deepEqual(changed, {});
      assert.equal(mock.calls[3].tool, 'session_changed');
      assert.equal(mock.calls[3].sessionId, 'sess-42');
      assert.equal(mock.calls[3].argsJson, '{}');
    });
  });

  await test('tools-api: policy()/manage_policy normalize policy and emit cloned policy events', async () => {
    const rawPolicy = {
      mode: 'standard',
      timeoutSeconds: 120,
      maxModelCalls: 8,
      maxToolCalls: 6,
      grants: { read_file: 'session', write_file: true },
      runtimeReady: true,
      extra: 'ignored',
    };
    const mock = createMockHost({ policy: rawPolicy });
    await withHost(mock.host, async () => {
      const client = createToolClient(() => 'sess-p');
      const events = [];
      const unsubscribe = client.subscribe((ev) => events.push(ev));
      const policy = await client.policy();
      assert.deepEqual(policy, {
        mode: 'standard',
        timeoutSeconds: 120,
        maxModelCalls: 8,
        maxToolCalls: 6,
        grants: { read_file: 'session', write_file: true },
        runtimeReady: true,
      });
      assert.equal(mock.calls[0].tool, 'tool_policy');
      assert.equal(events.length, 1);
      assert.equal(events[0].type, 'policy');
      assert.equal(events[0].sessionId, 'sess-p');
      assert.deepEqual(events[0].policy, policy);

      // Mutating a delivered event must not mutate client/other events.
      events[0].policy.mode = 'auto';
      events[0].policy.grants.read_file = 'mutated';
      const managed = await client.call('manage_policy', {});
      assert.equal(managed.mode, 'standard');
      assert.equal(events.length, 2);
      assert.equal(events[1].policy.mode, 'standard');
      assert.equal(events[1].policy.grants.read_file, 'session');

      // Listener exceptions are isolated.
      client.subscribe(() => {
        throw new Error('listener boom');
      });
      const third = await client.policy();
      assert.equal(third.mode, 'standard');
      assert.equal(events.length, 3);
      assert.equal(unsubscribe(), true);
      assert.equal(unsubscribe(), false);
      await client.policy();
      assert.equal(events.length, 3);
      assert.throws(() => client.subscribe(null), TypeError);
    });

    // Invalid/missing fields normalize to strict defaults and clamped timeout.
    const weird = createMockHost({
      handlers: {
        tool_policy: () => ({
          mode: 'bogus',
          timeoutSeconds: 9000,
          maxModelCalls: 999,
          maxToolCalls: 999,
          grants: { 'bad key': true, ok: { nested: true }, allowed: 'permanent' },
          runtimeReady: 'yes',
        }),
      },
    });
    await withHost(weird.host, async () => {
      const client = createToolClient(() => 'sess-w');
      const p = await client.policy();
      assert.equal(p.mode, 'strict');
      assert.equal(p.timeoutSeconds, 600);
      assert.equal(p.maxModelCalls, 24);
      assert.equal(p.maxToolCalls, 16);
      assert.deepEqual(p.grants, { allowed: 'permanent' });
      assert.equal(p.runtimeReady, false);
    });
  });

  await test('tools-api: errors reject safely, never retry, and sanitize unsafe native text', async () => {
    let calls = 0;
    const mock = createMockHost({
      handlers: {
        list_directory() {
          calls += 1;
          return { __response: { ok: false, error: '你已拒绝本次工具操作，未执行任何操作。' } };
        },
        read_file() {
          calls += 1;
          return { __response: { ok: false, error: 'SECRET sk-live-123456 Bearer abc https://evil.example {"raw":1}' } };
        },
        grep() {
          calls += 1;
          return { __response: { ok: true, value: 'not-an-object' } };
        },
        search_files() {
          calls += 1;
          return { __response: { ok: false, error: '第一行\n第二行 sk-secret' } };
        },
        file_info() {
          calls += 1;
          throw new Error('handler throws');
        },
        write_file() {
          calls += 1;
          return { __response: { ok: false, error: '写入失败 RAW_FILE_SENTINEL_1234' } };
        },
      },
    });
    await withHost(mock.host, async () => {
      const client = createToolClient(() => 'sess-e');
      await assert.rejects(
        () => client.call('list_directory', { path: '' }),
        (err) => /拒绝/.test(err.message) && err.code !== 'CANCELLED'
      );
      assert.equal(calls, 1, 'denied call must not be retried');

      let unsafeErr = null;
      await client.call('read_file', { path: 'a.txt' }).catch((err) => {
        unsafeErr = err;
      });
      assert.ok(unsafeErr);
      assert.equal(unsafeErr.message, '工具调用未完成，请稍后重试。');
      assert.equal(unsafeErr.message.includes('sk-live'), false);
      assert.equal(calls, 2);

      await assert.rejects(() => client.call('grep', { path: '', query: 'x' }), /结果格式|无效/);
      assert.equal(calls, 3);

      let multiLineErr = null;
      await client.call('search_files', { path: '', query: 'x' }).catch((err) => {
        multiLineErr = err;
      });
      assert.equal(multiLineErr.message, '工具调用未完成，请稍后重试。');
      assert.equal(calls, 4);

      const before = mock.calls.length;
      await assert.rejects(() => client.call('file_info', { path: 'a' }), /宿主内部错误|工具调用未完成/);
      assert.equal(mock.calls.length, before + 1);

      let sentinelErr = null;
      await client.call('write_file', { path: 'a.txt', text: 'x' }).catch((err) => {
        sentinelErr = err;
      });
      assert.equal(sentinelErr.message, '工具调用未完成，请稍后重试。');
      assert.equal(sentinelErr.message.includes('RAW_FILE_SENTINEL'), false);

      // Missing host fails closed with safe message and no retry.
      await withHost(undefined, async () => {
        await assert.rejects(
          () => client.call('list_directory', { path: '' }),
          (err) => err.code === 'HOST_UNAVAILABLE' && /宿主/.test(err.message)
        );
      });
    });

    // Synchronous throw from host.toolRequest is converted to a safe rejection.
    await withHost(
      {
        toolRequest() {
          throw new Error('boom raw stack sk-secret');
        },
        cancel() {},
      },
      async () => {
        const client = createToolClient(() => 'sess-throw');
        await assert.rejects(
          () => client.call('list_directory', { path: '' }),
          /调用宿主工具服务失败|工具调用未完成/
        );
      }
    );
  });

  await test('tools-api: cancel() aborts active tool requests, ignores late callbacks, and never retries', async () => {
    const mock = createMockHost({
      handlers: {
        read_file: () => ({ __pending: true }),
        list_directory: () => ({ __pending: true }),
      },
    });
    await withHost(mock.host, async () => {
      const client = createToolClient(() => 'sess-c');
      assert.equal(client.cancel(), false);
      const p1 = client.call('read_file', { path: 'a.txt' });
      await Promise.resolve();
      assert.equal(mock.calls.length, 1);
      const id1 = mock.calls[0].id;
      assert.equal(client.cancel(), true);
      assert.deepEqual(mock.cancelled, [id1]);
      await assert.rejects(p1, (err) => err.cancelled === true && err.code === 'CANCELLED' && /取消/.test(err.message));
      assert.equal(client.cancel(), false);

      // Late host callback after cancellation must be ignored.
      mock.calls[0].respond({ ok: true, value: { text: 'late' } });

      // Multiple active requests are all cancelled.
      const p2 = client.call('read_file', { path: 'b.txt' });
      const p3 = client.call('list_directory', { path: '' });
      await Promise.resolve();
      assert.equal(client.cancel(), true);
      await assert.rejects(p2, (err) => err.cancelled === true);
      await assert.rejects(p3, (err) => err.cancelled === true);
      assert.equal(mock.cancelled.length, 3);
      assert.equal(mock.calls.length, 3, 'cancelled calls must never be retried');
    });
  });

  await test('tools-api: todo_list is JS-local, session-scoped, validated and observable', async () => {
    const mock = createMockHost();
    await withHost(mock.host, async () => {
      let session = 'sess-a';
      const client = createToolClient(() => session);
      const events = [];
      const off = client.subscribe((ev) => events.push(ev));

      const initial = await client.call('todo_list', {});
      assert.deepEqual(initial, { items: [] });
      assert.equal(mock.calls.length, 0, 'todo_list must not reach native host');

      const items = [
        { text: '读取笔记', status: 'doing' },
        { text: '写总结', status: 'pending' },
      ];
      const updated = await client.call('todo_list', { items });
      assert.deepEqual(updated, { items });
      assert.equal(events.length, 1);
      assert.equal(events[0].type, 'todos');
      assert.equal(events[0].sessionId, 'sess-a');
      assert.deepEqual(events[0].items, items);
      assert.equal(mock.calls.length, 0);

      // Returned/listener items are clones.
      updated.items[0].text = 'mutated';
      const reread = await client.call('todo_list', {});
      assert.equal(reread.items[0].text, '读取笔记');
      assert.equal(events[0].items[1].status, 'pending');

      // Scoped per session.
      session = 'sess-b';
      assert.deepEqual(await client.call('todo_list', {}), { items: [] });
      await client.call('todo_list', { items: [{ text: 'B 任务', status: 'done' }] });
      assert.equal(events.length, 2);
      assert.equal(events[1].sessionId, 'sess-b');
      session = 'sess-a';
      assert.deepEqual((await client.call('todo_list', {})).items, items);

      // Validation failures reject without mutating or emitting.
      const beforeEvents = events.length;
      const badPayloads = [
        { items: 'bad' },
        { items: [{ text: '', status: 'pending' }] },
        { items: [{ text: 'x', status: 'unknown' }] },
        { items: [{ text: 'x', status: 'done', extra: 1 }] },
        { items: Array.from({ length: 51 }, (_, i) => ({ text: `t${i}`, status: 'pending' })) },
        { items: [], extra: true },
      ];
      for (const bad of badPayloads) {
        await assert.rejects(() => client.call('todo_list', bad), /待办事项|参数/);
      }
      assert.equal(events.length, beforeEvents);
      assert.deepEqual((await client.call('todo_list', {})).items, items);

      // Clear list emits empty event.
      await client.call('todo_list', { items: [] });
      assert.equal(events.length, beforeEvents + 1);
      assert.deepEqual(events[events.length - 1].items, []);

      off();
      await client.call('todo_list', { items: [{ text: '静默', status: 'pending' }] });
      assert.equal(events.length, beforeEvents + 1);
    });
  });

  await test('tools-api: bridge toolRequest helpers validate IDs/session, count pending tools and cancel', async () => {
    assert.equal(typeof bridge.createToolCallId, 'function');
    assert.equal(typeof bridge.toolCall, 'function');
    assert.equal(typeof bridge.cancelToolCall, 'function');
    assert.equal(typeof bridge.getPendingToolCount, 'function');
    assert.equal(typeof bridge.isToolRequestAvailable, 'function');
    assert.equal(bridge.isToolAvailable(), bridge.isToolRequestAvailable());

    const id = bridge.createToolCallId();
    assert.ok(/^tool-[A-Za-z0-9_-]{1,59}$/.test(id));
    assert.ok(id.length <= 64);

    await withHost(undefined, async () => {
      assert.equal(bridge.isToolRequestAvailable(), false);
      await assert.rejects(() => bridge.toolCall('sess', 'list_directory', '{}'), /宿主/);
    });

    let release;
    const pendingHosts = [];
    await withHost(
      {
        toolRequest(id, sessionId, tool, argsJson) {
          pendingHosts.push({ id, sessionId, tool, argsJson });
        },
        cancel(id) {
          this.lastCancelled = id;
        },
      },
      async () => {
        assert.equal(bridge.isToolRequestAvailable(), true);
        await assert.rejects(() => bridge.toolCall('', 'list_directory', '{}'), /会话编号无效/);
        await assert.rejects(() => bridge.toolCall('a'.repeat(97), 'list_directory', '{}'), /会话编号无效/);
        await assert.rejects(() => bridge.toolCall('sess', 'Bad', '{}'), /工具名称无效/);
        await assert.rejects(() => bridge.toolCall('sess', 'list_directory', {}), /工具参数格式无效/);
        await assert.rejects(() => bridge.toolCall('sess', 'list_directory', '{}', 'run-1'), /内部请求编号/);

        const p = bridge.toolCall('sess', 'list_directory', '{"path":""}', id);
        assert.equal(bridge.getPendingToolCount(), 1);
        assert.equal(pendingHosts.length, 1);
        assert.equal(pendingHosts[0].id, id);
        assert.equal(await bridge.cancelToolCall('run-1'), false);
        assert.equal(await bridge.cancelToolCall(id), true);
        assert.equal(bridge.getPendingToolCount(), 0);
        await assert.rejects(p, (err) => err.cancelled === true && err.code === 'CANCELLED');

        // Generic bridge.cancel() also cancels pending tool calls.
        const p2 = bridge.toolCall('sess', 'read_file', '{"path":"a"}');
        assert.equal(bridge.getPendingToolCount(), 1);
        assert.equal(await bridge.cancel(), true);
        await assert.rejects(p2, (err) => err.cancelled === true);
        assert.equal(bridge.getPendingToolCount(), 0);

        // Late callback after cancel ignored.
        if (typeof window.onMiuinResult === 'function') {
          window.onMiuinResult(pendingHosts[0].id, { ok: true, value: { entries: [] } });
        }
        release = true;
        assert.equal(release, true);
      }
    );
  });

  return results;
}
