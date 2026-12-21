import assert from 'node:assert/strict';
import {
  createSession,
  createToolRegistry,
  STATUS,
  ERROR_CODE
} from '../../assets/core/index.js';

export async function runCoreTests() {
  const results = [];

  async function test(name, fn) {
    await fn();
    results.push(name);
  }

  await test('core: tool registry descriptors hide execute/validate and validate args', async () => {
    let executed = 0;
    const registry = createToolRegistry([
      {
        name: 'echo_num',
        description: 'Echo a positive number',
        parameters: {
          type: 'object',
          properties: { n: { type: 'number' } },
          required: ['n'],
          additionalProperties: false
        },
        validate: (args) => Object.keys(args).length === 1 && typeof args.n === 'number' && args.n > 0,
        execute: ({ n }) => {
          executed += 1;
          return { n };
        }
      }
    ]);

    const described = registry.describe();
    assert.equal(described.length, 1);
    assert.deepEqual(Object.keys(described[0]).sort(), ['description', 'name', 'parameters']);
    assert.equal(registry.validateArgs(registry.get('echo_num'), { n: 5 }).ok, true);
    assert.equal(registry.validateArgs(registry.get('echo_num'), { n: -1 }).ok, false);
    assert.equal(registry.validateArgs(registry.get('echo_num'), { n: 5, extra: true }).ok, false);
    assert.equal(executed, 0);
  });

  await test('core: session enforces arg validation, beforeTool rejection, and history pairing', async () => {
    let execCount = 0;
    let callIdx = 0;
    const session = createSession({
      system: 'sys',
      tools: [
        {
          name: 'only_ok',
          description: 'accepts flag=true',
          parameters: { type: 'object', properties: { flag: { type: 'boolean' } } },
          validate: (args) => args.flag === true,
          execute: () => {
            execCount += 1;
            return { done: true };
          }
        }
      ],
      beforeTool: (ctx) => {
        if (ctx.id === 'c_reject') return { allow: false, reason: 'denied' };
        return { allow: true };
      },
      model: ({ messages }) => {
        callIdx += 1;
        if (callIdx === 1) {
          return {
            toolCalls: [
              { id: 'c_bad_args', name: 'only_ok', args: { flag: false } },
              { id: 'c_unknown', name: 'missing_tool', args: {} },
              { id: 'c_reject', name: 'only_ok', args: { flag: true } },
              { id: 'c_ok', name: 'only_ok', args: { flag: true } }
            ]
          };
        }
        const toolMsgs = messages.filter((m) => m.role === 'tool');
        assert.equal(toolMsgs.length, 4);
        assert.equal(toolMsgs[0].isError, true);
        assert.equal(toolMsgs[0].content.error.code, ERROR_CODE.INVALID_TOOL_ARGS);
        assert.equal(toolMsgs[1].isError, true);
        assert.equal(toolMsgs[1].content.error.code, ERROR_CODE.UNKNOWN_TOOL);
        assert.equal(toolMsgs[2].isError, true);
        assert.equal(toolMsgs[2].content.error.code, ERROR_CODE.TOOL_REJECTED);
        assert.equal(toolMsgs[3].isError, false);
        assert.deepEqual(toolMsgs[3].content, { done: true });
        return { text: 'checked' };
      }
    });

    const out = await session.send('run checks');
    assert.equal(out.status, STATUS.OK);
    assert.equal(out.text, 'checked');
    assert.equal(execCount, 1);

    const hist = session.history();
    assert.equal(hist[0].role, 'system');
    hist.push({ role: 'user', content: 'tampered' });
    assert.equal(session.history().length, hist.length - 1);
  });

  await test('core: post-tool model failure/protocol error/limit never commits draftTurn', async () => {
    for (const mode of ['throw', 'protocol', 'limit']) {
      let step = 0;
      const session = createSession({
        maxModelCalls: 2,
        tools: [
          {
            name: 'ping',
            description: 'ping',
            validate: () => true,
            execute: () => ({ pong: 1 })
          }
        ],
        model: () => {
          step += 1;
          if (step === 1) {
            return { toolCalls: [{ id: 'p1', name: 'ping', args: {} }] };
          }
          if (mode === 'throw') throw new Error('post-tool boom');
          if (mode === 'protocol') return { text: '   ' };
          return { toolCalls: [{ id: 'p2', name: 'ping', args: {} }] };
        }
      });

      const res = await session.send('hello');
      assert.notEqual(res.status, STATUS.OK);
      assert.equal(session.history().length, 0);
      assert.equal(session.isBusy(), false);
    }
  });

  await test('core: maxTurns rolling window and busy lock on send/reset', async () => {
    let release;
    const gate = new Promise((r) => { release = r; });
    const session = createSession({
      maxTurns: 2,
      model: async ({ messages }) => {
        const last = messages[messages.length - 1].content;
        if (last === 'hold') await gate;
        return { text: `echo:${last}` };
      }
    });

    await session.send('t1');
    await session.send('t2');
    await session.send('t3');
    const userContents = session.history().filter((m) => m.role === 'user').map((m) => m.content);
    assert.deepEqual(userContents, ['t2', 't3']);

    const pending = session.send('hold');
    assert.equal(session.isBusy(), true);
    assert.equal((await session.send('parallel')).status, STATUS.BUSY);
    assert.equal(session.reset().status, STATUS.BUSY);

    release();
    assert.equal((await pending).status, STATUS.OK);
    assert.equal(session.reset().status, STATUS.OK);
    assert.equal(session.history().length, 0);
  });

  await test('core: rejects overlong tool call ids early (native protocol compatibility)', async () => {
    let executed = 0;
    const session = createSession({
      tools: [
        {
          name: 'ping',
          description: 'ping',
          validate: () => true,
          execute: () => {
            executed += 1;
            return { pong: 1 };
          }
        }
      ],
      model: () => ({
        toolCalls: [{ id: 'x'.repeat(65), name: 'ping', args: {} }]
      })
    });
    const res = await session.send('hello');
    assert.equal(res.status, STATUS.PROTOCOL_ERROR);
    assert.equal(res.error.code, ERROR_CODE.INVALID_TOOL_BATCH);
    assert.equal(executed, 0);
    assert.equal(session.history().length, 0);
  });

  return results;
}
