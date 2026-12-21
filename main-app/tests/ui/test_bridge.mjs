#!/usr/bin/env node
/**
 * Miuin Android 0.9.0-linux-preview02 — Unit Tests for assets/bridge.js (ESM)
 *
 * Verifies:
 * - LIMITS & host capability detection (isHostAvailable / isLinuxAvailable)
 * - linux(command) contract: IDs starting with "linux-" matching ID_PATTERN,
 *   MiuinHost.linux(id, command) invocation, onMiuinResult ok/error handling
 * - Strict command validation: empty, whitespace, non-string, >2048 UTF-8 bytes,
 *   control characters (incl. newline/tab/NUL/ESC/C1/LS/PS), bidi & zero-width overrides
 * - 8 KiB UTF-8 output cap preserving tail & UTF-8 codepoint boundaries
 * - Pending callbacks & cancel() / cancel(id) covering both run and linux
 * - Late callback ignoring, missing host refusal (no forged output), no retry
 */

import assert from 'node:assert/strict';

const ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;

const bridge = await import('../../assets/bridge.js');
const {
  LIMITS,
  utf8ByteLength,
  isHostAvailable,
  isLinuxAvailable,
  validateLinuxCommand,
  run,
  linux,
  pick,
  save,
  cancel,
  getPendingRunCount,
  getPendingLinuxCount,
  getPendingCount,
} = bridge;

const results = [];

async function test(name, fn) {
  await fn();
  results.push(name);
  console.log(`[PASS] ${name}`);
}

function withMockHost(hostObj, fn) {
  const prevWindow = globalThis.window;
  globalThis.window = hostObj === undefined ? {} : { MiuinHost: hostObj };
  return Promise.resolve()
    .then(() => fn())
    .finally(() => {
      if (prevWindow === undefined) {
        delete globalThis.window;
      } else {
        globalThis.window = prevWindow;
      }
    });
}

// 1. Limits & host detection
await test('bridge: LIMITS & host availability detection', async () => {
  assert.equal(LIMITS.CODE_BYTES, 8 * 1024);
  assert.equal(LIMITS.INPUT_BYTES, 64 * 1024);
  assert.equal(LIMITS.OUTPUT_BYTES, 64 * 1024);
  assert.equal(LIMITS.LINUX_COMMAND_BYTES, 2048);
  assert.equal(LIMITS.LINUX_OUTPUT_BYTES, 8 * 1024);
  assert.equal(LIMITS.LINUX_TIMEOUT_SECONDS, 60);
  assert.equal(LIMITS.MAX_ID_LENGTH, 64);

  await withMockHost(undefined, () => {
    assert.equal(isHostAvailable(), false);
    assert.equal(isLinuxAvailable(), false);
  });

  await withMockHost(
    { run() {}, cancel() {}, pick() {}, save() {} },
    () => {
      assert.equal(isHostAvailable(), true);
      assert.equal(isLinuxAvailable(), false);
    }
  );

  await withMockHost(
    { run() {}, linux() {}, cancel() {}, pick() {}, save() {} },
    () => {
      assert.equal(isHostAvailable(), true);
      assert.equal(isLinuxAvailable(), true);
    }
  );
});

// 2. Command validation (empty, length, control chars, bidi/zero-width)
await test('bridge: validateLinuxCommand rejects empty, >2048B UTF-8, controls, bidi & zero-width', async () => {
  // Valid commands
  assert.equal(validateLinuxCommand('uname -m'), 'uname -m');
  assert.equal(validateLinuxCommand('python3 -c "print(6*7)"'), 'python3 -c "print(6*7)"');
  assert.equal(validateLinuxCommand('echo "你好世界"'), 'echo "你好世界"');

  // Exact 2048 bytes ASCII ok; 2049 rejected
  const exactAscii = 'a'.repeat(2048);
  assert.equal(validateLinuxCommand(exactAscii), exactAscii);
  assert.throws(() => validateLinuxCommand('a'.repeat(2049)), /2048/);

  // Multi-byte UTF-8: 682 * 3 = 2046 <= 2048 ok; 683 * 3 = 2049 rejected
  const cjkOk = '中'.repeat(682);
  assert.equal(utf8ByteLength(cjkOk), 2046);
  assert.equal(validateLinuxCommand(cjkOk), cjkOk);
  assert.throws(() => validateLinuxCommand('中'.repeat(683)), /2048/);

  // Non-string & empty / whitespace-only
  for (const bad of [null, undefined, 123, {}, '', '   ', ' ']) {
    assert.throws(() => validateLinuxCommand(bad), /Linux 命令/);
  }

  // Control characters incl. newline, CR, tab, NUL, ESC, DEL, C1, Unicode LS/PS
  const controlPayloads = [
    'uname -m\nid',
    'uname -m\rid',
    'uname\t-m',
    'echo hi\u0000',
    'echo \u001b[31mred',
    'echo \u007f',
    'echo \u0085next',
    'echo \u009bcsi',
    'echo \u2028line',
    'echo \u2029para',
  ];
  for (const payload of controlPayloads) {
    assert.throws(() => validateLinuxCommand(payload), /控制字符|单行/);
  }

  // Bidi overrides, isolates, marks & zero-width characters
  const bidiZeroWidthPayloads = [
    'echo \u202Eabc', // RLO
    'echo \u202Aabc', // LRE
    'echo \u202Babc', // RLE
    'echo \u202Cabc', // PDF
    'echo \u202Dabc', // LRO
    'echo \u2066abc', // LRI
    'echo \u2067abc', // RLI
    'echo \u2068abc', // FSI
    'echo \u2069abc', // PDI
    'echo \u200Bhi',  // ZWSP
    'echo \u200Chi',  // ZWNJ
    'echo \u200Dhi',  // ZWJ
    'echo \u200Ehi',  // LRM
    'echo \u200Fhi',  // RLM
    'echo \uFEFFhi',  // BOM / ZWNBSP
    'echo \u061Chi',  // ALM
    'echo \u00ADhi',  // SOFT HYPHEN
    'echo \u2060hi',  // WORD JOINER
    'echo \u{E0001}hi', // Unicode Tag char
  ];
  for (const payload of bidiZeroWidthPayloads) {
    assert.throws(() => validateLinuxCommand(payload), /双向|零宽/);
  }
});

// 3. Successful linux() call, linux- ID prefix, no retry on error, invalid value rejection
await test('bridge: linux() uses linux- IDs, resolves string output, rejects errors without retry', async () => {
  const calls = [];
  let nextResponse = null;

  await withMockHost(
    {
      run() {},
      pick() {},
      save() {},
      cancel() {},
      linux(id, command) {
        calls.push({ id, command });
        const resp = nextResponse;
        queueMicrotask(() => {
          globalThis.window.onMiuinResult(id, resp);
        });
      },
    },
    async () => {
      nextResponse = { ok: true, value: '42\n[exit code: 0]' };
      const out = await linux('python3 -c "print(6*7)"');
      assert.equal(out, '42\n[exit code: 0]');
      assert.equal(calls.length, 1);
      assert.ok(calls[0].id.startsWith('linux-'), `Expected linux- prefix, got ${calls[0].id}`);
      assert.ok(ID_PATTERN.test(calls[0].id), `ID failed ID_PATTERN: ${calls[0].id}`);
      assert.equal(calls[0].command, 'python3 -c "print(6*7)"');
      assert.equal(getPendingLinuxCount(), 0);

      // Native denial / error -> rejects cleanly and never retries
      nextResponse = { ok: false, error: '用户已拒绝执行该 Linux 命令。' };
      await assert.rejects(() => linux('uname -m'), /用户已拒绝执行/);
      assert.equal(calls.length, 2, 'bridge.linux must never retry failed commands');

      // Invalid non-string value rejected
      nextResponse = { ok: true, value: { bad: true } };
      await assert.rejects(() => linux('uname -m'), /Linux 输出格式无效/);
      assert.equal(getPendingLinuxCount(), 0);
    }
  );
});

// 4. 8 KiB UTF-8 output cap preserves tail and valid UTF-8 boundary
await test('bridge: linux() caps output > 8 KiB UTF-8 while preserving tail & exit code', async () => {
  const tail = '\n最后一行结果\n[exit code: 0]';
  const hugeOutput = '中文日志行0123456789\n'.repeat(600) + tail;
  assert.ok(utf8ByteLength(hugeOutput) > LIMITS.LINUX_OUTPUT_BYTES);

  await withMockHost(
    {
      run() {},
      pick() {},
      save() {},
      cancel() {},
      linux(id) {
        queueMicrotask(() => {
          globalThis.window.onMiuinResult(id, { ok: true, value: hugeOutput });
        });
      },
    },
    async () => {
      const capped = await linux('seq 1 10000');
      assert.ok(
        utf8ByteLength(capped) <= LIMITS.LINUX_OUTPUT_BYTES,
        `Expected <= 8192 bytes, got ${utf8ByteLength(capped)}`
      );
      assert.ok(capped.endsWith(tail), 'Tail including [exit code: 0] must be preserved');
      assert.ok(!capped.includes('\uFFFD'), 'UTF-8 truncation must not split multi-byte characters');
    }
  );
});

// 5. Pending callbacks & cancel() / cancel(id) covering Linux + Run + late callback ignore
await test('bridge: cancel() and cancel(id) cover Linux & run, ignore late callbacks', async () => {
  const startedLinux = [];
  const startedRun = [];
  const cancelledIds = [];

  await withMockHost(
    {
      run(id, code, inputJson) {
        startedRun.push({ id, code, inputJson });
      },
      linux(id, command) {
        startedLinux.push({ id, command });
      },
      cancel(id) {
        cancelledIds.push(id);
      },
      pick() {},
      save() {},
    },
    async () => {
      // Cancel all pending via cancel()
      const pLinux = linux('sleep 30');
      const pRun = run('return 1;', {});
      assert.equal(getPendingLinuxCount(), 1);
      assert.equal(getPendingRunCount(), 1);
      assert.equal(getPendingCount(), 2);

      const didCancel = await cancel();
      assert.equal(didCancel, true);
      assert.equal(getPendingLinuxCount(), 0);
      assert.equal(getPendingRunCount(), 0);
      assert.equal(getPendingCount(), 0);

      const linuxId = startedLinux[0].id;
      const runId = startedRun[0].id;
      assert.ok(cancelledIds.includes(linuxId), 'MiuinHost.cancel must be called for Linux ID');
      assert.ok(cancelledIds.includes(runId), 'MiuinHost.cancel must be called for run ID');

      await assert.rejects(pLinux, (err) => err && err.cancelled === true && err.code === 'CANCELLED');
      await assert.rejects(pRun, (err) => err && err.cancelled === true && err.code === 'CANCELLED');

      // Late callbacks after cancel must be silently ignored
      globalThis.window.onMiuinResult(linuxId, { ok: true, value: 'late\n[exit code: 0]' });
      globalThis.window.onMiuinResult(runId, { ok: true, value: 1 });

      // Cancel specific Linux ID while leaving another pending intact
      const p1 = linux('sleep 10');
      const p2 = linux('sleep 20');
      const id1 = startedLinux[1].id;
      const id2 = startedLinux[2].id;
      assert.equal(getPendingLinuxCount(), 2);

      assert.equal(await cancel(id1), true);
      assert.equal(getPendingLinuxCount(), 1);
      await assert.rejects(p1, (err) => err && err.cancelled === true);

      // Second request still resolves normally
      globalThis.window.onMiuinResult(id2, { ok: true, value: 'done\n[exit code: 0]' });
      assert.equal(await p2, 'done\n[exit code: 0]');
      assert.equal(getPendingLinuxCount(), 0);

      // Cancel when nothing pending returns false
      assert.equal(await cancel(), false);
    }
  );
});

// 6. Missing host / missing MiuinHost.linux / synchronous throw
await test('bridge: missing host or MiuinHost.linux fails cleanly without forging results', async () => {
  await withMockHost(undefined, async () => {
    await assert.rejects(
      () => linux('uname -m'),
      (err) => err && err.code === 'HOST_UNAVAILABLE' && /宿主/.test(err.message)
    );
  });

  await withMockHost(
    { run() {}, cancel() {}, pick() {}, save() {} },
    async () => {
      await assert.rejects(
        () => linux('uname -m'),
        (err) => err && err.code === 'HOST_UNAVAILABLE' && /Linux/.test(err.message)
      );
    }
  );

  await withMockHost(
    {
      run() {},
      cancel() {},
      pick() {},
      save() {},
      linux() {
        throw new Error('bridge crash');
      },
    },
    async () => {
      await assert.rejects(() => linux('uname -m'), /调用宿主 Linux 执行器失败/);
      assert.equal(getPendingLinuxCount(), 0);
    }
  );
});

// 7. Existing pick & save sanity check remains intact
await test('bridge: pick & save remain intact alongside linux', async () => {
  await withMockHost(
    {
      run() {},
      linux() {},
      cancel() {},
      pick(id) {
        queueMicrotask(() =>
          globalThis.window.onMiuinResult(id, { ok: true, value: { name: 'a.csv', text: 'x,1\n' } })
        );
      },
      save(id) {
        queueMicrotask(() => globalThis.window.onMiuinResult(id, { ok: true, value: true }));
      },
    },
    async () => {
      const picked = await pick();
      assert.deepEqual(picked, { name: 'a.csv', text: 'x,1\n' });
      const saved = await save('out.json', '{}');
      assert.equal(saved, true);
    }
  );
});

console.log(`All ${results.length} bridge unit test groups passed!`);
