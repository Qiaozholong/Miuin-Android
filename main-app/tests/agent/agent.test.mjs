import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import {
  createAgent,
  CSV_SUMMARY_SCRIPT,
  SAMPLE_CSV,
  AGENT_HINTS,
  LIMITS,
  utf8ByteLength
} from '../../assets/agent.js';

/**
 * Simulates the Android isolated JS sandbox:
 * - Enforces code <= 8 KiB, inputJson <= 64 KiB, outputJson <= 64 KiB
 * - Executes code strictly as a function body receiving parsed JSON `input`
 * - Returns JSON round-tripped plain value
 */
function createSyntheticSandbox(hooks = {}) {
  const calls = [];
  async function run(code, input) {
    assert.equal(typeof code, 'string');
    assert.ok(utf8ByteLength(code) <= LIMITS.MAX_CODE_BYTES, 'sandbox code exceeds 8 KiB');

    const inputJson = JSON.stringify(input);
    assert.ok(utf8ByteLength(inputJson) <= LIMITS.MAX_INPUT_BYTES, 'sandbox input exceeds 64 KiB');

    calls.push({ code, input: JSON.parse(inputJson) });

    if (hooks.beforeRun) {
      await hooks.beforeRun({ code, input: JSON.parse(inputJson), callIndex: calls.length });
    }
    if (hooks.overrideReturn) {
      return hooks.overrideReturn({ code, input: JSON.parse(inputJson), callIndex: calls.length });
    }

    const parsedInput = JSON.parse(inputJson);
    const fn = new Function('input', code);
    const result = fn(parsedInput);
    const outputJson = JSON.stringify(result);
    assert.equal(typeof outputJson, 'string', 'sandbox script must return JSON-compatible value');
    assert.ok(utf8ByteLength(outputJson) <= LIMITS.MAX_OUTPUT_BYTES, 'sandbox output exceeds 64 KiB');
    return JSON.parse(outputJson);
  }
  return { run, calls };
}

export async function runAgentTests() {
  const results = [];

  async function test(name, fn) {
    await fn();
    results.push(name);
  }

  await test('agent: static security audit & ES5 compliance & size limits', async () => {
    const codeBytes = utf8ByteLength(CSV_SUMMARY_SCRIPT);
    assert.ok(codeBytes > 0 && codeBytes <= LIMITS.MAX_CODE_BYTES, `CSV_SUMMARY_SCRIPT bytes=${codeBytes}`);

    // Strictly ES5 inside CSV_SUMMARY_SCRIPT
    assert.equal(/\b(?:let|const)\s+/.test(CSV_SUMMARY_SCRIPT), false, 'ES5 script must not use let/const');
    assert.equal(/=>/.test(CSV_SUMMARY_SCRIPT), false, 'ES5 script must not use arrow functions');
    assert.equal(/`/.test(CSV_SUMMARY_SCRIPT), false, 'ES5 script must not use template literals');
    assert.equal(/Number\.isFinite|Object\.assign|\bfor\s*\([^)]*\bof\b/.test(CSV_SUMMARY_SCRIPT), false, 'ES5 script must not use ES6 APIs');
    assert.ok(CSV_SUMMARY_SCRIPT.includes('.map(') && CSV_SUMMARY_SCRIPT.includes('.reduce('), 'ES5 script uses map/reduce');

    // Audit assets/agent.js and assets/core/*.js for forbidden globals/APIs
    const assetsDir = new URL('../../assets/', import.meta.url);
    const coreDir = new URL('../../assets/core/', import.meta.url);
    const filesToAudit = [
      new URL('agent.js', assetsDir),
      ...readdirSync(coreDir)
        .filter((f) => f.endsWith('.js'))
        .map((f) => new URL(f, coreDir))
    ];

    const forbidden = [
      /\beval\s*\(/,
      /\bnew\s+Function\b/,
      /\bfetch\s*\(/,
      /\bXMLHttpRequest\b/,
      /\bWebSocket\b/,
      /\blocalStorage\b/,
      /\bsessionStorage\b/,
      /\bindexedDB\b/,
      /\bconsole\s*\./,
      /\bprocess\.env\b/,
      /from\s+['"]node:/,
      /MIUIN_API_KEY|OPENAI_API_KEY/
    ];

    for (const fileUrl of filesToAudit) {
      const src = readFileSync(fileUrl, 'utf8');
      for (const pattern of forbidden) {
        assert.equal(pattern.test(src), false, `Forbidden pattern ${pattern} matched in ${fileUrl.pathname}`);
      }
    }

    // Validate constructor rejects invalid arguments
    assert.throws(() => createAgent(), TypeError);
    assert.throws(() => createAgent({}), TypeError);
    assert.ok(AGENT_HINTS.commands.length >= 5);
  });

  await test('agent: time query, smile/surprise/wink reactions, in-session name & reset', async () => {
    const sandbox = createSyntheticSandbox();
    const observedTools = [];
    const agent = createAgent({
      run: sandbox.run,
      getHour: () => 21,
      onTool: (e) => observedTools.push(e)
    });

    const rName = await agent.send('叫我小乔', null);
    assert.equal(rName.status, 'ok');
    assert.equal(rName.text, '好呀，小乔。');
    assert.equal('reaction' in rName, false);
    assert.equal('artifact' in rName, false);

    const rTimeWink = await agent.send('我叫什么，现在几点？朝我眨下眼吧', null);
    assert.equal(rTimeWink.status, 'ok');
    assert.equal(rTimeWink.text, '小乔，现在是 21 点。');
    assert.equal(rTimeWink.reaction, 'wink');
    assert.equal('artifact' in rTimeWink, false);
    assert.deepEqual(
      observedTools.map((t) => [t.phase, t.name]),
      [
        ['start', 'request_reaction'],
        ['end', 'request_reaction'],
        ['start', 'get_local_hour'],
        ['end', 'get_local_hour']
      ]
    );
    for (const ev of observedTools) {
      assert.equal(typeof ev.id, 'string');
      assert.ok(ev.id.length > 0);
      assert.equal('args' in ev, false);
      assert.equal('result' in ev, false);
      assert.equal('output' in ev, false);
      assert.equal(typeof ev.summary, 'string');
      if (ev.phase === 'end') {
        assert.equal(typeof ev.ok, 'boolean');
        assert.equal(Number.isInteger(ev.elapsedMs) && ev.elapsedMs >= 0, true);
      }
    }

    const rSmile = await agent.send('笑一笑吧', null);
    assert.equal(rSmile.status, 'ok');
    assert.equal(rSmile.reaction, 'smile');

    const rSurprise = await agent.send('露出惊讶的表情', null);
    assert.equal(rSurprise.status, 'ok');
    assert.equal(rSurprise.reaction, 'surprise');

    assert.equal(sandbox.calls.length, 0);

    // Synchronous boolean reset wipes in-memory name
    assert.strictEqual(agent.reset(), true);
    const rAfterReset = await agent.send('我叫什么', null);
    assert.equal(rAfterReset.status, 'ok');
    assert.match(rAfterReset.text, /不知道/);
  });

  await test('agent: built-in sample CSV summary works with file=null and passes fixed ES5 script', async () => {
    const sandbox = createSyntheticSandbox();
    const tools = [];
    const agent = createAgent({
      run: sandbox.run,
      onTool: (e) => tools.push(e)
    });

    // Asking for file summary when no file is imported guides user without calling run
    const noFileRes = await agent.send('汇总当前 CSV', null);
    assert.equal(noFileRes.status, 'ok');
    assert.match(noFileRes.text, /还没有导入 CSV/);
    assert.match(noFileRes.text, /用示例数据汇总/);
    assert.equal('artifact' in noFileRes, false);
    assert.equal(sandbox.calls.length, 0);

    // Built-in sample trigger runs real sandbox with fixed script + sample input
    const sampleRes = await agent.send(AGENT_HINTS.sampleCommand, null);
    assert.equal(sampleRes.status, 'ok');
    assert.ok(sampleRes.artifact);
    assert.equal(sampleRes.artifact.name, 'summary.json');
    assert.equal(sandbox.calls.length, 1);
    assert.equal(sandbox.calls[0].code, CSV_SUMMARY_SCRIPT);
    assert.deepEqual(sandbox.calls[0].input, {
      name: SAMPLE_CSV.name,
      csv: SAMPLE_CSV.text
    });
    assert.deepEqual(
      tools.map((t) => [t.phase, t.name]),
      [
        ['start', 'summarize_csv'],
        ['end', 'summarize_csv']
      ]
    );
    for (const ev of tools) {
      assert.equal('args' in ev, false);
      assert.equal('result' in ev, false);
      assert.equal(typeof ev.summary, 'string');
    }

    // Also verify UI quick-chip prompts work end-to-end
    const quickSample = await agent.send('汇总示例 CSV', null);
    assert.equal(quickSample.status, 'ok');
    assert.equal(quickSample.artifact.name, 'summary.json');
    assert.equal(JSON.parse(quickSample.artifact.text).source, 'sample');

    const quickTimeWink = await agent.send('现在几点，眨下眼', null);
    assert.equal(quickTimeWink.status, 'ok');
    assert.equal(quickTimeWink.reaction, 'wink');
    assert.match(quickTimeWink.text, /现在是 \d+ 点/);

    const parsed = JSON.parse(sampleRes.artifact.text);
    assert.equal(parsed.source, 'sample');
    assert.equal(parsed.fileName, SAMPLE_CSV.name);
    assert.equal(parsed.rowCount, 4);
    assert.equal(parsed.columnCount, 4);
    assert.equal(parsed.numericColumns.length, 2);
    assert.deepEqual(parsed.numericColumns[0], {
      index: 2,
      name: '数量',
      count: 4,
      emptyCount: 0,
      sum: 8,
      mean: 2,
      min: 1,
      max: 3
    });
    assert.deepEqual(parsed.numericColumns[1], {
      index: 3,
      name: '金额',
      count: 4,
      emptyCount: 0,
      sum: 210,
      mean: 52.5,
      min: 28.5,
      max: 72
    });
  });

  await test('agent: CSV parser handles quotes, commas, escaped quotes, newlines, BOM, empty lines, and never stuffs raw file into session', async () => {
    const sandbox = createSyntheticSandbox();
    const observedArgs = [];
    const agent = createAgent({
      run: sandbox.run,
      onTool: (e) => observedArgs.push(e)
    });

    const sentinel = 'RAW_SECRET_ROW_CONTENT_SHOULD_NEVER_ENTER_SESSION_99182';
    const trickyCsv = [
      '\uFEFFname,note,amount,delta,mixed',
      '',
      `"Item, ""Alpha""",${sentinel},"1,234.50",0.1,100`,
      '   ',
      '"Multi\nLine",ok,"-234.50",0.2,not_a_number',
      'Plain,"with, comma","",0.3,300',
      '',
      '  '
    ].join('\r\n');

    const res = await agent.send('帮我汇总当前 CSV 并微笑', {
      name: 'ledger.csv',
      text: trickyCsv
    });

    assert.equal(res.status, 'ok');
    assert.equal(res.reaction, 'smile');
    assert.ok(res.artifact);
    assert.equal(res.artifact.name, 'summary.json');
    assert.equal(res.text.includes(sentinel), false, 'raw CSV row must not leak into chat text');
    assert.equal(res.artifact.text.includes(sentinel), false, 'raw CSV row must not leak into summary.json');
    assert.equal(JSON.stringify(observedArgs).includes(sentinel), false, 'raw CSV row must not enter tool args');
    assert.equal(sandbox.calls[0].code, CSV_SUMMARY_SCRIPT, 'input must never be concatenated into code');
    assert.equal(sandbox.calls[0].code.includes(sentinel), false);
    assert.equal(sandbox.calls[0].input.csv, trickyCsv);

    const parsed = JSON.parse(res.artifact.text);
    assert.equal(parsed.fileName, 'ledger.csv');
    assert.equal(parsed.rowCount, 3);
    assert.equal(parsed.columnCount, 5);
    assert.equal(parsed.skippedEmptyLines, 4);
    // Only `amount` and `delta` are clean numeric columns (`mixed` has 'not_a_number')
    assert.equal(parsed.numericColumns.length, 2);
    assert.deepEqual(parsed.numericColumns[0], {
      index: 2,
      name: 'amount',
      count: 2,
      emptyCount: 1,
      sum: 1000,
      mean: 500,
      min: -234.5,
      max: 1234.5
    });
    assert.deepEqual(parsed.numericColumns[1], {
      index: 3,
      name: 'delta',
      count: 3,
      emptyCount: 0,
      sum: 0.6,
      mean: 0.2,
      min: 0.1,
      max: 0.3
    });
  });

  await test('agent: empty results (empty file, whitespace-only, header-only, no numeric columns)', async () => {
    const sandbox = createSyntheticSandbox();
    const agent = createAgent({ run: sandbox.run });

    const rEmpty = await agent.send('汇总 CSV', { name: 'empty.csv', text: '' });
    assert.equal(rEmpty.status, 'ok');
    assert.match(rEmpty.text, /空文件/);
    assert.equal('artifact' in rEmpty, false);

    const rBlank = await agent.send('汇总 CSV', { name: 'blank.csv', text: '\r\n   \n\t\n' });
    assert.equal(rBlank.status, 'ok');
    assert.match(rBlank.text, /空文件/);
    assert.equal('artifact' in rBlank, false);

    const rHeaderOnly = await agent.send('汇总 CSV', { name: 'header.csv', text: 'item,price,qty\n' });
    assert.equal(rHeaderOnly.status, 'ok');
    assert.match(rHeaderOnly.text, /只有表头/);
    assert.equal('artifact' in rHeaderOnly, false);

    const rNoNumeric = await agent.send('汇总 CSV', {
      name: 'names.csv',
      text: 'name,city,date\n小乔,上海,2026-12-20\n小夏,北京,2026-12-21'
    });
    assert.equal(rNoNumeric.status, 'ok');
    assert.match(rNoNumeric.text, /没有找到可汇总的数值列/);
    assert.equal('artifact' in rNoNumeric, false);
  });

  await test('agent: invalid CSV quotes, oversized file >64KiB, and bad input validation', async () => {
    const sandbox = createSyntheticSandbox();
    const agent = createAgent({ run: sandbox.run });

    // Unclosed quote in CSV
    const rUnclosed = await agent.send('朝我眨下眼并汇总 CSV', {
      name: 'broken.csv',
      text: 'a,b\n"unclosed,123'
    });
    assert.equal(rUnclosed.status, 'error');
    assert.match(rUnclosed.text, /引号未闭合/);
    assert.equal('reaction' in rUnclosed, false, 'failed turn must not emit reaction');
    assert.equal('artifact' in rUnclosed, false, 'failed turn must not emit artifact');

    // File > 64 KiB UTF-8 rejected before calling run()
    const callsBefore = sandbox.calls.length;
    const hugeCsv = 'a,b\n' + 'x,1\n'.repeat(20000);
    assert.ok(utf8ByteLength(hugeCsv) > LIMITS.MAX_INPUT_BYTES);
    const rHuge = await agent.send('汇总 CSV', { name: 'huge.csv', text: hugeCsv });
    assert.equal(rHuge.status, 'error');
    assert.match(rHuge.text, /64 KiB/);
    assert.equal(sandbox.calls.length, callsBefore, 'oversized file must never reach sandbox run()');
    assert.equal('artifact' in rHuge, false);

    // Invalid file shape & empty text
    assert.equal((await agent.send('   ', null)).status, 'error');
    assert.equal((await agent.send('a'.repeat(LIMITS.MAX_MESSAGE_LENGTH + 1), null)).status, 'error');
    assert.equal((await agent.send('汇总 CSV', { name: 'bad.csv', text: 123 })).status, 'error');

    // Recover cleanly on retry
    const rRetry = await agent.send('汇总 CSV', { name: 'ok.csv', text: 'k,v\na,10\nb,20' });
    assert.equal(rRetry.status, 'ok');
    assert.ok(rRetry.artifact);
  });

  await test('agent: cancel & sandbox failure recovery, post-tool failure produces no reaction or artifact', async () => {
    let mode = 'cancel';
    let clockShouldFail = false;

    const sandbox = createSyntheticSandbox({
      beforeRun: async () => {
        if (mode === 'cancel') {
          const err = new Error('已取消本次运行。');
          err.code = 'CANCELLED';
          err.cancelled = true;
          throw err;
        }
        if (mode === 'timeout') {
          throw new Error('沙盒执行超时');
        }
        if (mode === 'secret_crash') {
          throw new Error('INTERNAL_STACK_SECRET_TOKEN_XYZ');
        }
      },
      overrideReturn: mode === 'malformed' ? () => ({ broken: true }) : null
    });

    const runWithModes = async (code, input) => {
      if (mode === 'malformed') {
        return { ok: true, empty: false, rowCount: -5, numericColumns: 'bad' };
      }
      return sandbox.run(code, input);
    };

    const agent = createAgent({
      run: runWithModes,
      getHour: () => {
        if (clockShouldFail) throw new Error('clock broken');
        return 14;
      }
    });

    const csvFile = { name: 'sales.csv', text: 'item,price\nA,10\nB,30' };

    // 1. Cancel during summarize_csv AFTER request_reaction already ran
    mode = 'cancel';
    const rCancel = await agent.send('朝我眨下眼，顺便汇总当前 CSV', csvFile);
    assert.equal(rCancel.status, 'error');
    assert.match(rCancel.text, /已取消/);
    assert.equal('reaction' in rCancel, false);
    assert.equal('artifact' in rCancel, false);

    // 2. Timeout failure
    mode = 'timeout';
    const rTimeout = await agent.send('微笑并汇总当前 CSV', csvFile);
    assert.equal(rTimeout.status, 'error');
    assert.match(rTimeout.text, /超时/);
    assert.equal('reaction' in rTimeout, false);
    assert.equal('artifact' in rTimeout, false);

    // 3. Untrusted crash message must never leak
    mode = 'secret_crash';
    const rCrash = await agent.send('惊讶并汇总当前 CSV', csvFile);
    assert.equal(rCrash.status, 'error');
    assert.equal(rCrash.text.includes('INTERNAL_STACK_SECRET_TOKEN_XYZ'), false);
    assert.equal('reaction' in rCrash, false);
    assert.equal('artifact' in rCrash, false);

    // 4. Malformed sandbox output
    mode = 'malformed';
    const rBadOut = await agent.send('眨眼并汇总当前 CSV', csvFile);
    assert.equal(rBadOut.status, 'error');
    assert.equal('reaction' in rBadOut, false);
    assert.equal('artifact' in rBadOut, false);

    // 5. Failure in get_local_hour AFTER BOTH request_reaction AND summarize_csv succeeded!
    mode = 'ok';
    clockShouldFail = true;
    const rPostToolFail = await agent.send('现在几点？朝我微笑并汇总当前 CSV', csvFile);
    assert.equal(rPostToolFail.status, 'error');
    assert.equal('reaction' in rPostToolFail, false, 'post-tool failure must suppress staged reaction');
    assert.equal('artifact' in rPostToolFail, false, 'post-tool failure must suppress staged artifact');

    // 6. Retry succeeds completely with reaction, time, and summary.json artifact
    clockShouldFail = false;
    const rRecover = await agent.send('现在几点？朝我微笑并汇总当前 CSV', csvFile);
    assert.equal(rRecover.status, 'ok');
    assert.equal(rRecover.reaction, 'smile');
    assert.ok(rRecover.artifact);
    assert.match(rRecover.text, /现在是 14 点/);
    assert.equal(JSON.parse(rRecover.artifact.text).numericColumns[0].sum, 40);
  });

  await test('agent: concurrent busy lock and concurrent reset safety', async () => {
    let releaseRun;
    let rejectRun;
    let startedResolve;
    const started = new Promise((r) => { startedResolve = r; });

    const sandbox = createSyntheticSandbox({
      beforeRun: async () => {
        startedResolve();
        await new Promise((resolve, reject) => {
          releaseRun = resolve;
          rejectRun = reject;
        });
      }
    });

    const agent = createAgent({ run: sandbox.run, getHour: () => 9 });
    await agent.send('叫我小秋', null);

    const fileA = { name: 'a.csv', text: 'k,v\nx,10\ny,20' };
    const inflight = agent.send('汇总当前 CSV', fileA);
    await started;

    // Concurrent send returns busy with text and no side effects
    const busySend = await agent.send('现在几点？', null);
    assert.equal(busySend.status, 'busy');
    assert.equal(typeof busySend.text, 'string');
    assert.ok(busySend.text.length > 0);
    assert.equal('reaction' in busySend, false);
    assert.equal('artifact' in busySend, false);

    // Concurrent reset synchronously returns false and preserves session state
    assert.strictEqual(agent.reset(), false);

    releaseRun();
    const done = await inflight;
    assert.equal(done.status, 'ok');
    assert.equal(JSON.parse(done.artifact.text).numericColumns[0].sum, 30);

    // Session state survived rejected concurrent reset
    const who = await agent.send('我叫什么', null);
    assert.match(who.text, /小秋/);

    // Idle reset succeeds synchronously
    assert.strictEqual(agent.reset(), true);
    const whoAfter = await agent.send('我叫什么', null);
    assert.match(whoAfter.text, /不知道/);

    // Cancelled inflight releases busy lock so reset succeeds right after
    let started2Resolve;
    const started2 = new Promise((r) => { started2Resolve = r; });
    startedResolve = started2Resolve;
    const inflight2 = agent.send('汇总当前 CSV', fileA);
    await started2;
    assert.strictEqual(agent.reset(), false);
    rejectRun(Object.assign(new Error('已取消'), { code: 'CANCELLED', cancelled: true }));
    const cancelledRes = await inflight2;
    assert.equal(cancelledRes.status, 'error');
    assert.strictEqual(agent.reset(), true);
  });

  await test('agent: switching files and clearing file never leaks stale data', async () => {
    let midFlightHook = null;
    const sandbox = createSyntheticSandbox({
      beforeRun: async () => {
        if (midFlightHook) {
          const fn = midFlightHook;
          midFlightHook = null;
          fn();
        }
      }
    });

    const agent = createAgent({ run: sandbox.run });

    const fileA = { name: 'alpha.csv', text: 'item,val\nA,10\nB,20' };
    const fileB = { name: 'beta.csv', text: 'item,val\nX,100\nY,200\nZ,300' };

    const r1 = await agent.send('汇总当前 CSV', fileA);
    assert.equal(r1.status, 'ok');
    const s1 = JSON.parse(r1.artifact.text);
    assert.equal(s1.fileName, 'alpha.csv');
    assert.equal(s1.rowCount, 2);
    assert.equal(s1.numericColumns[0].sum, 30);
    assert.equal(s1.numericColumns[0].mean, 15);

    // Mutate fileB mid-flight to verify snapshot isolation
    midFlightHook = () => {
      fileB.name = 'mutated.csv';
      fileB.text = 'item,val\nBAD,99999';
    };
    const r2 = await agent.send('汇总当前 CSV', fileB);
    assert.equal(r2.status, 'ok');
    const s2 = JSON.parse(r2.artifact.text);
    assert.equal(s2.fileName, 'beta.csv');
    assert.equal(s2.rowCount, 3);
    assert.equal(s2.numericColumns[0].sum, 600);
    assert.equal(s2.numericColumns[0].mean, 200);

    // Clear file -> must not reuse beta.csv
    const r3 = await agent.send('汇总当前 CSV', null);
    assert.equal(r3.status, 'ok');
    assert.match(r3.text, /还没有导入 CSV/);
    assert.equal('artifact' in r3, false);

    // Sample works right after clearing file
    const r4 = await agent.send('用示例数据汇总', null);
    assert.equal(r4.status, 'ok');
    assert.equal(JSON.parse(r4.artifact.text).source, 'sample');
  });

  await test('agent + bridge.js protocol integration smoke test (with cancel & retry)', async () => {
    const prevWindow = globalThis.window;
    const activeTimers = new Map();
    const cancelledIds = [];
    let delayMs = 0;

    globalThis.window = {
      MiuinHost: {
        run(id, code, inputJson) {
          const exec = () => {
            activeTimers.delete(id);
            try {
              const fn = new Function('input', code);
              const val = fn(JSON.parse(inputJson));
              globalThis.window.onMiuinResult(id, { ok: true, value: JSON.parse(JSON.stringify(val)) });
            } catch {
              globalThis.window.onMiuinResult(id, { ok: false, error: '沙盒执行失败' });
            }
          };
          if (delayMs > 0) {
            activeTimers.set(id, setTimeout(exec, delayMs));
          } else {
            queueMicrotask(exec);
          }
        },
        cancel(id) {
          cancelledIds.push(id);
          const t = activeTimers.get(id);
          if (t) {
            clearTimeout(t);
            activeTimers.delete(id);
          }
        },
        pick() {},
        save() {}
      }
    };

    try {
      const bridge = await import('../../assets/bridge.js');
      const agent = createAgent({ run: bridge.run });

      // Normal run through bridge.js
      const okRes = await agent.send('用示例数据汇总', null);
      assert.equal(okRes.status, 'ok');
      assert.equal(okRes.artifact.name, 'summary.json');
      assert.equal(JSON.parse(okRes.artifact.text).numericColumns[1].sum, 210);

      // Cancel in-flight run through bridge.cancel()
      delayMs = 500;
      const pending = agent.send('朝我眨下眼，用示例数据汇总', null);
      await new Promise((r) => setTimeout(r, 20));
      assert.equal(await bridge.cancel(), true);
      const cancelRes = await pending;
      assert.equal(cancelRes.status, 'error');
      assert.match(cancelRes.text, /已取消/);
      assert.equal('reaction' in cancelRes, false);
      assert.equal('artifact' in cancelRes, false);
      assert.equal(cancelledIds.length, 1);

      // Retry through bridge.js succeeds
      delayMs = 0;
      const retryRes = await agent.send('朝我眨下眼，用示例数据汇总', null);
      assert.equal(retryRes.status, 'ok');
      assert.equal(retryRes.reaction, 'wink');
      assert.ok(retryRes.artifact);
    } finally {
      for (const t of activeTimers.values()) clearTimeout(t);
      if (prevWindow === undefined) {
        delete globalThis.window;
      } else {
        globalThis.window = prevWindow;
      }
    }
  });

  return results;
}
