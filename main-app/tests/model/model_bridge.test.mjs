/**
 * Node tests for preview03 model bridge + injected model adapter integration.
 * Uses only synthetic offline responses; no network or real model API is used.
 */
import assert from 'node:assert/strict';

let passed = 0;
function pass(name) {
  passed += 1;
  console.log(`PASS ${name}`);
}

function installIncoming(raw) {
  const b64 = Buffer.from(JSON.stringify(raw), 'utf8').toString('base64');
  window.__incoming.push(Buffer.from(b64, 'base64').toString('utf8'));
}

async function run() {
  // Minimal browser-like globals for bridge.js
  globalThis.window = {};
  const bridge = await import('../../assets/bridge.js');
  const agentMod = await import('../../assets/agent.js');

  let hostCalls = [];
  let hostImpl = null;
  window.MiuinHost = {
    run(id, code, input) {},
    linux(id, command) {},
    cancel(id) {
      hostCalls.push({ method: 'cancel', id });
      if (hostImpl && hostImpl.cancel) hostImpl.cancel(id);
    },
    pick(id) {},
    save(id, name, text) {},
    runtimeStatus(id) {
      hostCalls.push({ method: 'runtimeStatus', id });
      if (hostImpl && hostImpl.runtimeStatus) hostImpl.runtimeStatus(id);
    },
    modelStatus(id) {
      hostCalls.push({ method: 'modelStatus', id });
      if (hostImpl && hostImpl.modelStatus) hostImpl.modelStatus(id);
    },
    modelAsk(id, requestJson) {
      hostCalls.push({ method: 'modelAsk', id, requestJson });
      if (hostImpl && hostImpl.modelAsk) hostImpl.modelAsk(id, requestJson);
    },
    modelCancel(id) {
      hostCalls.push({ method: 'modelCancel', id });
    },
    openSettings() {},
    openRuntime() {},
  };

  // 1. askModel streaming deltas + done response
  hostImpl = {
    modelAsk(id, requestJson) {
      const sent = JSON.parse(requestJson);
      assert.equal(sent.messages[0].content, 'hello');
      assert.equal(sent.tools[0].name, 'request_reaction');
      window.onMiuinModelEvent(id, { type: 'delta', text: '你' });
      window.onMiuinModelEvent(id, { type: 'delta', text: '好' });
      window.onMiuinModelEvent(id, {
        type: 'done',
        response: {
          text: '你好',
          toolCalls: [{ id: 'c1', name: 'request_reaction', args: { kind: 'smile' } }],
          usage: { inputTokens: 1, outputTokens: 2, complete: true },
        },
      });
      // Late events after done must be ignored.
      window.onMiuinModelEvent(id, { type: 'delta', text: 'late' });
    },
  };
  const deltas = [];
  const resp = await bridge.askModel(
    [{ role: 'user', content: 'hello' }],
    [{ name: 'request_reaction', description: 'r', parameters: { type: 'object', properties: {} } }],
    (ev) => deltas.push(ev.text)
  );
  assert.deepEqual(deltas, ['你', '好']);
  assert.equal(resp.text, '你好');
  assert.equal(resp.toolCalls[0].args.kind, 'smile');
  const askCall = hostCalls.find((c) => c.method === 'modelAsk');
  assert.ok(askCall.id.startsWith('model-'));
  assert.ok(!/api[_-]?key|authorization|bearer/i.test(askCall.requestJson));
  pass('askModel streams deltas and resolves native done response without credentials');

  // 2. error and cancelled events
  hostImpl = {
    modelAsk(id) {
      window.onMiuinModelEvent(id, { type: 'error', error: '模型服务鉴权失败' });
    },
  };
  await assert.rejects(
    () => bridge.askModel([{ role: 'user', content: 'x' }], [], null),
    /鉴权失败/
  );
  hostImpl = {
    modelAsk(id) {
      window.onMiuinModelEvent(id, { type: 'cancelled', error: '已取消本次模型请求。' });
    },
  };
  await bridge.askModel([{ role: 'user', content: 'x' }], [], null).then(
    () => assert.fail('must reject'),
    (err) => {
      assert.equal(err.code, 'CANCELLED');
      assert.equal(err.cancelled, true);
    }
  );
  pass('askModel propagates sanitized error and cancelled events');

  // 3. cancel() routes model ids and rejects pending promise
  hostImpl = {
    modelAsk() {
      // never responds; wait for cancel
    },
  };
  const p = bridge.askModel([{ role: 'user', content: 'hold' }], [], null);
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(await bridge.cancel(), true);
  await p.then(
    () => assert.fail('must reject on cancel'),
    (err) => {
      assert.equal(err.cancelled, true);
      assert.match(err.message, /取消/);
    }
  );
  const cancelCall = hostCalls.find((c) => c.method === 'cancel');
  assert.ok(cancelCall && cancelCall.id.startsWith('model-'));
  pass('cancel() forwards model- ids to host and settles pending promise');

  // 4. runtimeStatus / modelStatus bridge
  hostImpl = {
    runtimeStatus(id) {
      window.onMiuinResult(id, {
        ok: true,
        value: { state: 'not_installed', installed: false, ready: false, message: '未安装 Miuin Runtime' },
      });
    },
    modelStatus(id) {
      window.onMiuinResult(id, {
        ok: true,
        value: { ready: false, enabled: false, hasKey: false, model: '', host: '' },
      });
    },
  };
  const rs = await bridge.runtimeStatus();
  assert.equal(rs.state, 'not_installed');
  assert.equal(rs.ready, false);
  const ms = await bridge.modelStatus();
  assert.equal(ms.ready, false);
  assert.equal(Object.prototype.hasOwnProperty.call(ms, 'apiKey'), false);
  pass('runtimeStatus/modelStatus bridge responses have no secrets');

  // 5. oversized model request rejected locally
  const before = hostCalls.length;
  const huge = 'x'.repeat(300 * 1024);
  await assert.rejects(
    () => bridge.askModel([{ role: 'user', content: huge }], [], null),
    /256 KiB/
  );
  assert.equal(hostCalls.length, before);
  pass('oversized model request rejected before crossing bridge');

  // 6. missing host method fails cleanly
  const savedHost = window.MiuinHost;
  window.MiuinHost = { run() {}, linux() {}, cancel() {}, pick() {}, save() {} };
  await assert.rejects(() => bridge.askModel([{ role: 'user', content: 'x' }], [], null), /宿主/);
  window.MiuinHost = savedHost;
  pass('missing host model method fails closed');

  // 7. injected model adapter executes tool calls via Harness
  const modelCalls = [];
  const modelAdapter = async ({ messages, tools }) => {
    modelCalls.push({ messages, tools });
    const toolResults = messages.filter((m) => m.role === 'tool');
    if (toolResults.length === 0) {
      return {
        toolCalls: [{ id: 'r1', name: 'request_reaction', args: { kind: 'smile' } }],
        text: '',
      };
    }
    return { text: '好的，已经微笑。' };
  };
  const runFn = async () => {
    throw new Error('sandbox should not be called');
  };
  const agent = agentMod.createAgent({ run: runFn, model: modelAdapter });
  const out = await agent.send('笑一笑');
  assert.equal(out.status, 'ok');
  assert.equal(out.text, '好的，已经微笑。');
  assert.equal(out.reaction, 'smile');
  assert.equal(modelCalls.length, 2);
  assert.equal(modelCalls[0].tools.some((t) => t.name === 'request_reaction'), true);
  pass('createAgent injected model adapter drives Harness tool execution');

  // 8. model-initiated linux_shell still goes through the single linux runner + no replay
  let linuxCalls = 0;
  const modelAdapter2 = async ({ messages }) => {
    const results = messages.filter((m) => m.role === 'tool');
    if (results.length === 0) {
      return {
        text: '',
        toolCalls: [{ id: 'l1', name: 'linux_shell', args: { command: 'uname -m' } }],
      };
    }
    return { text: '完成：' + JSON.stringify(results[0].content) };
  };
  const agent2 = agentMod.createAgent({
    run: runFn,
    linux: async (cmd) => {
      linuxCalls += 1;
      assert.equal(cmd, 'uname -m');
      return 'aarch64\n[exit code: 0]';
    },
    model: modelAdapter2,
  });
  const out2 = await agent2.send('检查架构');
  assert.equal(out2.status, 'ok');
  assert.equal(linuxCalls, 1);
  assert.match(out2.text, /aarch64/);
  pass('model tool call to linux_shell executes exactly once via approved pipeline');

  // 9. native model adapter via bridge: second request contains tool result, no credentials
  hostImpl = {
    modelAsk(id, requestJson) {
      const req = JSON.parse(requestJson);
      const toolMsgs = req.messages.filter((m) => m.role === 'tool');
      if (toolMsgs.length === 0) {
        window.onMiuinModelEvent(id, {
          type: 'done',
          response: {
            text: '',
            toolCalls: [{ id: 'h1', name: 'get_local_hour', args: {} }],
            usage: { inputTokens: 2, outputTokens: 1, complete: true },
          },
        });
      } else {
        window.onMiuinModelEvent(id, {
          type: 'done',
          response: {
            text: `现在是 ${toolMsgs[0].content.hour} 点`,
            toolCalls: [],
            usage: { inputTokens: 4, outputTokens: 2, complete: true },
          },
        });
      }
    },
  };
  let sawAuthLike = false;
  const nativeAdapter = async ({ messages, tools }) => {
    return bridge.askModel(messages, tools, null);
  };
  const agent3 = agentMod.createAgent({
    run: runFn,
    model: nativeAdapter,
    getHour: () => 9,
  });
  const out3 = await agent3.send('现在几点？');
  assert.equal(out3.status, 'ok');
  assert.match(out3.text, /9/);
  for (const c of hostCalls.filter((x) => x.method === 'modelAsk')) {
    if (/api[_-]?key|authorization|bearer|secret/i.test(c.requestJson)) {
      sawAuthLike = true;
    }
  }
  assert.equal(sawAuthLike, false);
  pass('native model bridge adapter round-trips tool results without credentials');

  // 10. explicit /linux is deterministic even when a model adapter is active
  let modelAdapterCalls = 0;
  let explicitLinuxCalls = 0;
  const agent4 = agentMod.createAgent({
    run: runFn,
    linux: async (cmd) => {
      explicitLinuxCalls += 1;
      assert.equal(cmd, 'uname -m');
      return 'aarch64\n[exit code: 0]';
    },
    model: async () => {
      modelAdapterCalls += 1;
      return { text: 'model should not be used for /linux' };
    },
  });
  const out4 = await agent4.send('/linux uname -m');
  assert.equal(out4.status, 'ok');
  assert.equal(modelAdapterCalls, 0);
  assert.equal(explicitLinuxCalls, 1);
  assert.match(out4.text, /aarch64/);
  pass('explicit /linux bypasses model adapter and runs deterministic tool path');

  console.log(`\nALL MODEL BRIDGE/NODE TESTS PASSED: ${passed} groups`);
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
