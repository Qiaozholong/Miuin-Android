import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import {
  createAgent,
  LIMITS,
  utf8ByteLength,
  parseExplicitPythonInput,
  parseExplicitFilesInput,
  parseExplicitLinuxInput,
  AGENT_HINTS
} from '../../assets/agent.js';
import {
  createStore,
  evaluateExpression,
  CALC_MAX_EXPRESSION_CHARS,
  BUDGET_DEFAULTS,
  TOOL_POLICY_MODES,
  clampTimeoutSeconds,
  normalizePolicy,
  resolveTurnBudget,
  validateBudgetOption,
  TOOL_LIMITS,
  TOOL_SCHEMAS,
  validateRelativePath,
  validateTodoItems,
  validateToolArgs,
  validateToolResult
} from '../../assets/core/index.js';

function createStubRun() {
  const calls = [];
  async function run(code, input) {
    calls.push({ code, input });
    const fn = new Function('input', code);
    return JSON.parse(JSON.stringify(fn(JSON.parse(JSON.stringify(input)))));
  }
  return { run, calls };
}

export async function runPreview05Tests() {
  const results = [];
  async function test(name, fn) {
    await fn();
    results.push(name);
  }

  await test('preview05: static audit covers new modules and schema/tool limits', async () => {
    const assetsDir = new URL('../../assets/', import.meta.url);
    const coreDir = new URL('../../assets/core/', import.meta.url);
    const filesToAudit = [
      new URL('agent.js', assetsDir),
      new URL('bridge.js', assetsDir),
      new URL('tools-api.js', assetsDir),
      ...readdirSync(coreDir)
        .filter((f) => f.endsWith('.js'))
        .map((f) => new URL(f, coreDir)),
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
      if (fileUrl.pathname.endsWith('/agent.js') || fileUrl.pathname.includes('/assets/core/')) {
        assert.equal(/\b(?:let|const)\s+/.test(src) && fileUrl.pathname.includes('CSV_SUMMARY_SCRIPT'), false);
      }
    }

    // Contracts/limits
    assert.equal(LIMITS.MAX_MESSAGE_LENGTH, 16000);
    assert.equal(LIMITS.MAX_MODEL_CALLS_PER_TURN, 24);
    assert.equal(LIMITS.MAX_TOOL_CALLS_PER_TURN, 16);
    assert.equal(LIMITS.MAX_LINUX_CALLS_PER_TURN, 16);
    assert.equal(LIMITS.MAX_PYTHON_CODE_BYTES, 12 * 1024);
    assert.equal(LIMITS.MAX_MODEL_MESSAGES, 64);
    assert.equal(BUDGET_DEFAULTS.MAX_MODEL_CALLS, 24);
    assert.equal(BUDGET_DEFAULTS.MAX_TOOL_CALLS, 16);
    assert.equal(BUDGET_DEFAULTS.DEFAULT_TIMEOUT_SECONDS, 60);
    assert.equal(BUDGET_DEFAULTS.MAX_TIMEOUT_SECONDS, 600);
    assert.deepEqual([...TOOL_POLICY_MODES], ['strict', 'disabled', 'readonly', 'standard', 'auto']);

    // 21 schemas (18 preview05 + 3 web tools) + 4 core tools = 25 <= native 32 tool limit.
    const schemaNames = Object.keys(TOOL_SCHEMAS);
    assert.equal(schemaNames.length, 21);
    const totalTools = schemaNames.length + 4;
    assert.ok(totalTools <= 32);
    for (const name of schemaNames) {
      const schema = TOOL_SCHEMAS[name];
      assert.equal(typeof schema.description, 'string');
      assert.ok(schema.description.length > 0 && schema.description.length <= 1000);
      assert.equal(schema.parameters.type, 'object');
      assert.equal(typeof schema.parameters.properties, 'object');
      assert.equal(schema.parameters.additionalProperties, false);
      assert.ok(utf8ByteLength(JSON.stringify(schema)) <= 4096, `schema too large: ${name}`);
    }
    assert.ok(AGENT_HINTS.commands.some((c) => c.text === '/files'));
    assert.ok(AGENT_HINTS.commands.some((c) => c.text.startsWith('/python')));
  });

  await test('preview05: safe calculator evaluates arithmetic, functions, precedence and rejects invalid input', async () => {
    assert.equal(evaluateExpression('6*7'), 42);
    assert.equal(evaluateExpression('(2 + 3) * 4'), 20);
    assert.equal(evaluateExpression('10 - 3 - 2'), 5);
    assert.equal(evaluateExpression('2 + 3 * 4'), 14);
    assert.equal(evaluateExpression('-2^2'), -4);
    assert.equal(evaluateExpression('2^3^2'), 512);
    assert.equal(evaluateExpression('2^-2'), 0.25);
    assert.equal(evaluateExpression('1 / 4'), 0.25);
    assert.equal(evaluateExpression('10 % 3'), 1);
    assert.equal(evaluateExpression('sqrt(16)'), 4);
    assert.equal(evaluateExpression('abs(-3.5)'), 3.5);
    assert.equal(evaluateExpression('round(2.6)'), 3);
    assert.equal(evaluateExpression('floor(2.9)'), 2);
    assert.equal(evaluateExpression('ceil(2.1)'), 3);
    assert.equal(evaluateExpression('pow(2, 10)'), 1024);
    assert.equal(evaluateExpression('min(3, 1, 2)'), 1);
    assert.equal(evaluateExpression('max(3, 1, 2)'), 3);
    assert.ok(Math.abs(evaluateExpression('pi') - Math.PI) < 1e-12);
    assert.ok(Math.abs(evaluateExpression('e') - Math.E) < 1e-12);
    assert.equal(evaluateExpression('1e3 + 2.5e2'), 1250);
    assert.equal(evaluateExpression('.5 * 2'), 1);
    for (const [expr, pattern] of [
      ['1/0', /除数/],
      ['5 % 0', /除数/],
      ['sqrt(-1)', /负数/],
      ['unknown(1)', /不支持/],
      ['foo', /不支持/],
      ['', /不能为空/],
      ['   ', /不能为空/],
      ['(1 + 2', /括号|格式/],
      ['1 +', /格式/],
      ['1 2', /格式/],
      ['1e999', /数字|范围/],
      ['pow(10, 400)', /范围/],
      ['1 + \u0000', /控制/],
    ]) {
      assert.throws(
        () => evaluateExpression(expr),
        (err) => err && err.code && typeof err.safeText === 'string' && pattern.test(err.safeText),
        `expected ${JSON.stringify(expr)} to fail with ${pattern}`
      );
    }
    assert.throws(
      () => evaluateExpression('1+'.repeat(Math.ceil(CALC_MAX_EXPRESSION_CHARS / 2)) + '1'),
      (err) => /过长|复杂/.test(err.safeText)
    );
    assert.throws(() => evaluateExpression(123), (err) => /文本/.test(err.safeText));
  });

  await test('preview05: event/state store is isolated, observable and resets cleanly', async () => {
    const initial = { count: 1, nested: { items: [1] } };
    const store = createStore(initial);
    initial.count = 99;
    assert.deepEqual(store.getState(), { count: 1, nested: { items: [1] } });
    const snapshot = store.getState();
    snapshot.nested.items.push(2);
    assert.deepEqual(store.getState().nested.items, [1]);

    const seen = [];
    const off = store.subscribe((state, previous) => {
      seen.push({ state, previous });
    });
    assert.equal(store.listenerCount(), 1);
    store.setState({ count: 2, nested: { items: [1] } });
    assert.equal(seen.length, 1);
    assert.equal(seen[0].previous.count, 1);
    assert.equal(seen[0].state.count, 2);
    seen[0].state.count = 77;
    assert.equal(store.getState().count, 2);

    store.patch({ count: 3 });
    assert.equal(store.getState().count, 3);
    assert.equal(seen.length, 2);
    store.patch({ extra: true });
    assert.deepEqual(store.getState(), { count: 3, nested: { items: [1] }, extra: true });

    store.subscribe(() => {
      throw new Error('listener boom');
    });
    const next = store.setState((s) => ({ ...s, count: s.count + 1 }));
    assert.equal(next.count, 4);
    assert.equal(seen.length, 4);

    // '__proto__' key is stored as an own property without polluting prototypes.
    store.patch(JSON.parse('{"__proto__":{"polluted":true}}'));
    assert.equal(({}).polluted, undefined);
    assert.equal(Object.prototype.hasOwnProperty.call(store.getState(), '__proto__'), true);

    assert.equal(off(), true);
    assert.equal(off(), false);
    assert.equal(store.listenerCount(), 1);
    store.reset();
    assert.deepEqual(store.getState(), { count: 1, nested: { items: [1] } });
    assert.throws(() => store.setState(null), TypeError);
    assert.throws(() => store.patch([]), TypeError);
    assert.throws(() => store.subscribe('bad'), TypeError);
    assert.throws(() => createStore([]), TypeError);
  });

  await test('preview05: policy normalization and budget resolution lower caps and clamp timeout', async () => {
    assert.throws(() => validateBudgetOption(0, 'x'), TypeError);
    assert.throws(() => validateBudgetOption(-1, 'x'), TypeError);
    assert.throws(() => validateBudgetOption(1.5, 'x'), TypeError);
    assert.throws(() => validateBudgetOption('2', 'x'), TypeError);
    assert.equal(validateBudgetOption(undefined, 'x'), undefined);
    assert.equal(validateBudgetOption(3, 'x'), 3);

    assert.equal(clampTimeoutSeconds(undefined), 60);
    assert.equal(clampTimeoutSeconds('x'), 60);
    assert.equal(clampTimeoutSeconds(0), 1);
    assert.equal(clampTimeoutSeconds(-5), 1);
    assert.equal(clampTimeoutSeconds(61), 61);
    assert.equal(clampTimeoutSeconds(600), 600);
    assert.equal(clampTimeoutSeconds(9999), 600);

    const defaults = normalizePolicy(null);
    assert.deepEqual(defaults, {
      mode: 'strict',
      timeoutSeconds: 60,
      maxModelCalls: 24,
      maxToolCalls: 16,
      grants: {},
      runtimeReady: false,
    });
    const custom = normalizePolicy({
      mode: 'auto',
      timeoutSeconds: 700,
      maxModelCalls: 30,
      maxToolCalls: 4,
      grants: { read_file: 'session', write_file: true, ['bad_key_' + 'x'.repeat(64)]: 'x', 'bad key': true, nested: {} },
      runtimeReady: true,
    });
    assert.equal(custom.mode, 'auto');
    assert.equal(custom.timeoutSeconds, 600);
    assert.equal(custom.maxModelCalls, 24);
    assert.equal(custom.maxToolCalls, 4);
    assert.deepEqual(custom.grants, { read_file: 'session', write_file: true });
    assert.equal(custom.runtimeReady, true);

    const fromPolicy = resolveTurnBudget(custom, {});
    assert.equal(fromPolicy.maxModelCalls, 24);
    assert.equal(fromPolicy.maxToolCalls, 4);
    const lowerOption = resolveTurnBudget(custom, { maxModelCalls: 5, maxToolCalls: 10 });
    assert.equal(lowerOption.maxModelCalls, 5);
    assert.equal(lowerOption.maxToolCalls, 4);
    const lowPolicy = resolveTurnBudget(
      { mode: 'strict', maxModelCalls: 6, maxToolCalls: 2, timeoutSeconds: 30 },
      { maxModelCalls: 100, maxToolCalls: 100 }
    );
    assert.equal(lowPolicy.maxModelCalls, 6);
    assert.equal(lowPolicy.maxToolCalls, 2);
    assert.equal(lowPolicy.timeoutSeconds, 30);
    assert.equal(lowPolicy.mode, 'strict');
  });

  await test('preview05: schema validators enforce paths, sizes, enums and result shapes', async () => {
    assert.deepEqual(validateRelativePath('', { allowRoot: true }), { ok: true, path: '' });
    assert.deepEqual(validateRelativePath('.', { allowRoot: true }), { ok: true, path: '' });
    assert.equal(validateRelativePath('', {}).ok, false);
    assert.equal(validateRelativePath('.', {}).ok, false);
    assert.deepEqual(validateRelativePath('dir/笔记.md', {}), { ok: true, path: 'dir/笔记.md' });
    for (const bad of ['/etc/passwd', '..', '../a', 'a/../b', 'a/./b', 'a//b', 'a/', 'a\\b', 'a\u0000b', 'a\u202Eb', 'a'.repeat(513), 42]) {
      assert.equal(validateRelativePath(bad, { allowRoot: true }).ok, false, `expected bad path ${JSON.stringify(bad)}`);
    }

    assert.deepEqual(validateToolArgs('get_datetime', {}), { ok: true });
    assert.equal(validateToolArgs('get_datetime', { x: 1 }).ok, false);
    assert.equal(validateToolArgs('calculator', { expression: '1+1' }).ok, true);
    assert.equal(validateToolArgs('calculator', { expression: '' }).ok, false);
    assert.equal(validateToolArgs('calculator', { expression: '1'.repeat(TOOL_LIMITS.MAX_CALC_EXPRESSION_CHARS + 1) }).ok, false);
    assert.equal(validateToolArgs('calculator', { expression: '1+1', extra: 1 }).ok, false);

    assert.equal(validateToolArgs('execute_javascript', { code: 'return 1;' }).ok, true);
    assert.equal(validateToolArgs('execute_javascript', { code: 'return 1;', input: { a: 1 } }).ok, true);
    assert.equal(validateToolArgs('execute_javascript', { code: 'x'.repeat(TOOL_LIMITS.MAX_JS_CODE_BYTES + 1) }).ok, false);
    assert.equal(validateToolArgs('execute_javascript', { code: 'x'.repeat(TOOL_LIMITS.MAX_JS_CODE_BYTES) }).ok, true);
    assert.equal(validateToolArgs('execute_javascript', { code: 'return 1;', input: { big: 'x'.repeat(TOOL_LIMITS.MAX_JS_INPUT_BYTES) } }).ok, false);
    const circular = {};
    circular.self = circular;
    assert.equal(validateToolArgs('execute_javascript', { code: 'return 1;', input: circular }).ok, false);

    const validTodo = [{ text: '任务', status: 'pending' }];
    assert.equal(validateToolArgs('todo_list', {}).ok, true);
    assert.equal(validateToolArgs('todo_list', { items: validTodo }).ok, true);
    assert.equal(validateToolArgs('todo_list', { items: [] }).ok, true);
    assert.equal(validateToolArgs('todo_list', { items: [{ text: 'x', status: 'bad' }] }).ok, false);
    assert.equal(validateToolArgs('todo_list', { items: [{ text: ' ', status: 'done' }] }).ok, false);
    assert.equal(validateToolArgs('todo_list', { items: [{ text: 'x', status: 'done', extra: 1 }] }).ok, false);
    assert.equal(validateToolArgs('todo_list', { items: Array.from({ length: 51 }, () => ({ text: 'x', status: 'done' })) }).ok, false);
    assert.equal(validateTodoItems(validTodo).ok, true);
    assert.equal(validateTodoItems('x').ok, false);

    assert.equal(validateToolArgs('ask_user', { question: '选哪个？' }).ok, true);
    assert.equal(validateToolArgs('ask_user', { question: '选哪个？', options: ['A', 'B'] }).ok, true);
    assert.equal(validateToolArgs('ask_user', { question: '' }).ok, false);
    assert.equal(validateToolArgs('ask_user', { question: 'q', options: [] }).ok, true);
    assert.equal(validateToolArgs('ask_user', { question: 'q', options: [''] }).ok, false);
    assert.equal(validateToolArgs('ask_user', { question: 'q', options: Array.from({ length: 9 }, (_, i) => `o${i}`) }).ok, false);
    assert.equal(validateToolArgs('ask_user', { question: 'q'.repeat(501) }).ok, false);

    assert.equal(validateToolArgs('list_directory', { path: '' }).ok, true);
    assert.equal(validateToolArgs('list_directory', { path: '', offset: 0 }).ok, true);
    assert.equal(validateToolArgs('list_directory', { path: '', offset: -1 }).ok, false);
    assert.equal(validateToolArgs('list_directory', { path: '/abs' }).ok, false);
    assert.equal(validateToolArgs('list_directory', {}).ok, false);
    assert.equal(validateToolArgs('read_file', { path: 'a.txt', offset: 0, limit: 1024 }).ok, true);
    assert.equal(validateToolArgs('read_file', { path: 'a.txt', limit: 0 }).ok, false);
    assert.equal(validateToolArgs('read_file', { path: 'a.txt', limit: TOOL_LIMITS.MAX_READ_LIMIT_BYTES + 1 }).ok, false);
    assert.equal(validateToolArgs('read_file', { path: '' }).ok, false);
    assert.equal(validateToolArgs('file_info', { path: '' }).ok, true);
    assert.equal(validateToolArgs('search_files', { path: '', query: 'abc' }).ok, true);
    assert.equal(validateToolArgs('search_files', { path: '', query: '' }).ok, false);
    assert.equal(validateToolArgs('grep', { path: 'dir', query: '中'.repeat(513) }).ok, false);
    assert.equal(validateToolArgs('grep', { path: 'dir', query: 'x' }).ok, true);

    const maxText = 'a'.repeat(TOOL_LIMITS.MAX_WRITE_BYTES);
    assert.equal(validateToolArgs('write_file', { path: 'a.txt', text: maxText }).ok, true);
    assert.equal(validateToolArgs('write_file', { path: 'a.txt', text: maxText + 'a' }).ok, false);
    assert.equal(validateToolArgs('write_file', { path: 'a.txt', text: '' }).ok, true);
    assert.equal(validateToolArgs('write_file', { path: 'a.txt' }).ok, false);
    assert.equal(validateToolArgs('edit_file', { path: 'a.txt', oldText: 'x', newText: 'y' }).ok, true);
    assert.equal(validateToolArgs('edit_file', { path: 'a.txt', oldText: '', newText: 'y' }).ok, false);
    assert.equal(validateToolArgs('edit_file', { path: 'a.txt', oldText: 'x', newText: 'y'.repeat(TOOL_LIMITS.MAX_EDIT_BYTES + 1) }).ok, false);
    assert.equal(validateToolArgs('move_file', { path: 'a', to: 'b' }).ok, true);
    assert.equal(validateToolArgs('move_file', { path: 'a', to: 'a' }).ok, false);
    assert.equal(validateToolArgs('move_file', { path: 'a', to: '../b' }).ok, false);
    assert.equal(validateToolArgs('delete_file', { path: '' }).ok, false);
    assert.equal(validateToolArgs('delete_file', { path: 'a.txt' }).ok, true);
    assert.equal(validateToolArgs('export_file', { path: 'a.txt' }).ok, true);
    assert.equal(validateToolArgs('import_file', {}).ok, true);
    assert.equal(validateToolArgs('import_file', { x: 1 }).ok, false);
    assert.equal(validateToolArgs('get_environment', {}).ok, true);
    assert.equal(validateToolArgs('get_environment', { x: 1 }).ok, false);

    const pyMax = 'x'.repeat(TOOL_LIMITS.MAX_PYTHON_CODE_BYTES);
    assert.equal(validateToolArgs('execute_python', { code: pyMax }).ok, true);
    assert.equal(validateToolArgs('execute_python', { code: pyMax + 'x' }).ok, false);
    assert.equal(validateToolArgs('execute_python', { code: '' }).ok, false);
    assert.equal(validateToolArgs('execute_python', { code: 'print(1)\nprint(2)' }).ok, true);
    assert.equal(validateToolArgs('execute_python', { code: 'print(1)\u0000' }).ok, false);
    assert.equal(validateToolArgs('execute_python', { code: 'print("a\u202Eb")' }).ok, false);
    assert.equal(validateToolArgs('execute_python', { code: 'x', extra: 1 }).ok, false);
    assert.equal(validateToolArgs('unknown_tool', {}).ok, false);
    assert.equal(validateToolArgs('get_datetime', []).ok, false);

    // Result validation/normalization
    assert.deepEqual(
      validateToolResult('list_directory', { entries: [{ name: 'a', path: 'a', type: 'file' }] }),
      { ok: true, value: { entries: [{ name: 'a', path: 'a', type: 'file', size: 0 }] } }
    );
    assert.equal(validateToolResult('list_directory', { entries: [{ name: 'a', path: 'a', type: 'link', size: 1 }] }).ok, false);
    assert.equal(validateToolResult('list_directory', { entries: 'bad' }).ok, false);
    assert.deepEqual(
      validateToolResult('read_file', { text: 'hi' }),
      { ok: true, value: { text: 'hi', size: 2 } }
    );
    assert.equal(validateToolResult('read_file', { text: 1 }).ok, false);
    assert.equal(validateToolResult('file_info', { path: 'a', type: 'dir', size: 0, modifiedMs: 1 }).ok, true);
    assert.equal(validateToolResult('file_info', { path: 'a', type: 'link' }).ok, false);
    assert.deepEqual(
      validateToolResult('grep', { matches: [{ path: 'a', line: 1, text: 'x' }] }),
      { ok: true, value: { matches: [{ path: 'a', line: 1, text: 'x' }], truncated: false } }
    );
    assert.equal(validateToolResult('grep', { matches: [{ path: '', text: 'x' }] }).ok, false);
    assert.equal(validateToolResult('write_file', { path: 'a' }).ok, true);
    assert.equal(validateToolResult('delete_file', { path: 1 }).ok, false);
    assert.deepEqual(
      validateToolResult('execute_python', { output: '42\n[exit code: 0]' }),
      { ok: true, value: { output: '42\n[exit code: 0]', exitCode: 0 } }
    );
    assert.deepEqual(
      validateToolResult('linux_shell', { output: 'x\n[exit code: 2]', exitCode: 2, outputPath: 'logs/1.txt' }),
      { ok: true, value: { output: 'x\n[exit code: 2]', exitCode: 2, outputPath: 'logs/1.txt' } }
    );
    assert.equal(validateToolResult('execute_python', { output: 'no tail' }).ok, false);
    assert.equal(validateToolResult('execute_python', { output: 1 }).ok, false);
    assert.equal(validateToolResult('get_environment', { platform: 'linux' }).ok, true);
    assert.equal(validateToolResult('get_environment', 'bad').ok, false);
    assert.deepEqual(validateToolResult('import_file', { path: 'a', size: 3 }), { ok: true, value: { path: 'a', size: 3 } });
    assert.equal(validateToolResult('import_file', { path: '', size: 3 }).ok, false);
    assert.deepEqual(validateToolResult('export_file', { path: 'a' }), { ok: true, value: { path: 'a' } });
    assert.equal(validateToolResult('export_file', {}).ok, false);
    assert.deepEqual(validateToolResult('ask_user', { answer: '好' }), { ok: true, value: { answer: '好' } });
    assert.equal(validateToolResult('ask_user', { answer: 1 }).ok, false);
    assert.deepEqual(
      validateToolResult('todo_list', { items: validTodo }),
      { ok: true, value: { items: validTodo } }
    );
    assert.equal(validateToolResult('todo_list', { items: [{ text: 'x', status: 'bad' }] }).ok, false);
    assert.equal(validateToolResult('calculator', { expression: '1+1', value: 2 }).ok, true);
    assert.equal(validateToolResult('calculator', { value: Infinity }).ok, false);
  });

  await test('preview05: explicit /python and /files parsers enforce syntax, limits, and relative paths', async () => {
    assert.deepEqual(parseExplicitPythonInput('普通聊天 /python print(1)'), { matched: false });
    assert.deepEqual(parseExplicitPythonInput('/linux uname -m'), { matched: false });
    assert.deepEqual(parseExplicitPythonInput('/files'), { matched: false });
    assert.deepEqual(parseExplicitPythonInput('/python print(1)'), {
      matched: true,
      ok: true,
      code: 'print(1)',
    });
    assert.deepEqual(parseExplicitPythonInput('/python\nprint(1)\nprint(2)\n'), {
      matched: true,
      ok: true,
      code: 'print(1)\nprint(2)\n',
    });
    assert.deepEqual(parseExplicitPythonInput('/python\r\nprint(1)'), {
      matched: true,
      ok: true,
      code: 'print(1)',
    });
    assert.equal(parseExplicitPythonInput('/python\n  print(1)').ok, true);
    for (const bad of ['/python', '/python ', '/python\n   ', '/pythonprint(1)', '/python3 -c "x"', '/PYTHON print(1)', ' /python print(1)', '\u200B/python print(1)', '/python\t', '/python\u00A0print(1)']) {
      const res = parseExplicitPythonInput(bad);
      assert.equal(res.matched, true, `expected candidate for ${JSON.stringify(bad)}`);
      assert.equal(res.ok, false, `expected invalid for ${JSON.stringify(bad)}`);
      assert.equal(typeof res.message, 'string');
    }
    assert.equal(parseExplicitPythonInput('/python print(1)\u0000').ok, false);
    assert.equal(parseExplicitPythonInput('/python print(1)\u202E').ok, false);
    assert.equal(parseExplicitPythonInput('/python print("\uD800")').ok, false);
    const exact = 'a'.repeat(LIMITS.MAX_PYTHON_CODE_BYTES);
    assert.equal(parseExplicitPythonInput(`/python\n${exact}`).ok, true);
    assert.equal(parseExplicitPythonInput(`/python\n${exact}a`).ok, false);
    const cjkExact = '中'.repeat(LIMITS.MAX_PYTHON_CODE_BYTES / 3);
    assert.equal(utf8ByteLength(cjkExact), LIMITS.MAX_PYTHON_CODE_BYTES);
    assert.equal(parseExplicitPythonInput(`/python\n${cjkExact}`).ok, true);
    assert.equal(parseExplicitPythonInput(`/python\n${cjkExact}中`).ok, false);

    assert.deepEqual(parseExplicitFilesInput('普通聊天 /files'), { matched: false });
    assert.deepEqual(parseExplicitFilesInput('/files'), { matched: true, ok: true, path: '' });
    assert.deepEqual(parseExplicitFilesInput('/files '), { matched: true, ok: true, path: '' });
    assert.deepEqual(parseExplicitFilesInput('/files sub/dir'), { matched: true, ok: true, path: 'sub/dir' });
    assert.deepEqual(parseExplicitFilesInput('/files .'), { matched: true, ok: true, path: '' });
    assert.deepEqual(parseExplicitFilesInput('/files  sub'), { matched: true, ok: true, path: 'sub' });
    for (const bad of ['/FILES', ' /files', '/filesx', '/files\tsub', '/files\nsub', '/files ..', '/files /abs', '/files a//b', '/files a\\b', '/files\u202E']) {
      const res = parseExplicitFilesInput(bad);
      assert.equal(res.matched, true, `expected candidate for ${JSON.stringify(bad)}`);
      assert.equal(res.ok, false, `expected invalid for ${JSON.stringify(bad)}`);
    }
    assert.equal(parseExplicitLinuxInput(' /linux uname -m').matched, true);
    assert.equal(parseExplicitLinuxInput('/linux uname -m').ok, true);
    assert.equal(parseExplicitFilesInput('/files ' + 'a'.repeat(513)).ok, false);
  });

  await test('preview05: local get_datetime/calculator/todo_list/execute_javascript work offline without toolClient', async () => {
    const sandbox = createStubRun();
    const events = [];
    let step = 0;
    const captured = [];
    const agent = createAgent({
      run: sandbox.run,
      getNow: () => new Date(2026, 0, 2, 3, 4, 5),
      onTool: (ev) => events.push(JSON.parse(JSON.stringify(ev))),
      model: async ({ messages }) => {
        step += 1;
        captured.push(JSON.parse(JSON.stringify(messages)));
        const toolMsgs = messages.filter((m) => m.role === 'tool');
        if (step === 1) {
          return {
            toolCalls: [
              { id: 'l1', name: 'get_datetime', args: {} },
              { id: 'l2', name: 'calculator', args: { expression: '6 * 7' } },
              { id: 'l3', name: 'todo_list', args: { items: [{ text: '本地任务', status: 'pending' }] } },
              { id: 'l4', name: 'execute_javascript', args: { code: 'return input.v + 1;', input: { v: 41 } } },
            ],
          };
        }
        if (step === 2) {
          assert.equal(toolMsgs.length, 4);
          assert.equal(toolMsgs[0].content.year, 2026);
          assert.equal(toolMsgs[0].content.month, 1);
          assert.equal(toolMsgs[0].content.day, 2);
          assert.equal(toolMsgs[0].content.hour, 3);
          assert.equal(toolMsgs[0].content.minute, 4);
          assert.equal(toolMsgs[0].content.second, 5);
          assert.equal(toolMsgs[1].content.value, 42);
          assert.deepEqual(toolMsgs[2].content, { items: [{ text: '本地任务', status: 'pending' }] });
          assert.equal(toolMsgs[3].content.result, 42);
          return { toolCalls: [{ id: 'l5', name: 'todo_list', args: {} }] };
        }
        assert.deepEqual(toolMsgs[4].content, { items: [{ text: '本地任务', status: 'pending' }] });
        return { text: '本地工具完成。' };
      },
    });
    const res = await agent.send('本地工具');
    assert.equal(res.status, 'ok');
    assert.equal(res.text, '本地工具完成。');
    assert.equal(sandbox.calls.length, 1);
    assert.equal(sandbox.calls[0].code, 'return input.v + 1;');
    assert.deepEqual(sandbox.calls[0].input, { v: 41 });
    const endEvents = events.filter((e) => e.phase === 'end');
    assert.deepEqual(endEvents.map((e) => [e.name, e.ok]), [
      ['get_datetime', true],
      ['calculator', true],
      ['todo_list', true],
      ['execute_javascript', true],
      ['todo_list', true],
    ]);
    // Offline local tools still reject bad calculator expressions recoverably.
    let step2 = 0;
    const recoverAgent = createAgent({
      run: sandbox.run,
      model: async ({ messages }) => {
        step2 += 1;
        if (step2 === 1) {
          return { toolCalls: [{ id: 'bad1', name: 'calculator', args: { expression: '1/0' } }] };
        }
        const toolMsgs = messages.filter((m) => m.role === 'tool');
        if (step2 === 2) {
          assert.equal(toolMsgs[0].isError, true);
          assert.match(toolMsgs[0].content.error.message, /除数/);
          return { toolCalls: [{ id: 'good1', name: 'calculator', args: { expression: '8*8' } }] };
        }
        assert.equal(toolMsgs[1].isError, false);
        assert.equal(toolMsgs[1].content.value, 64);
        return { text: '计算已修正。' };
      },
    });
    const res2 = await recoverAgent.send('计算');
    assert.equal(res2.status, 'ok');
    assert.equal(res2.text, '计算已修正。');
  });

  await test('preview05: hydrated history excludes deterministic /python and /files pairs', async () => {
    const sandbox = createStubRun();
    const captured = [];
    const agent = createAgent({
      run: sandbox.run,
      history: [
        { role: 'user', text: '/python\nprint(1)' },
        { role: 'assistant', text: 'Python 代码执行完成（退出码 0）：\n1\n[exit code: 0]' },
        { role: 'user', text: '/files' },
        { role: 'assistant', text: '工作区目录 /workspace：\n[文件] a.txt（1 B）' },
        { role: 'user', text: '/files ..' },
        { role: 'assistant', text: '路径不能包含空段。' },
        { role: 'user', text: '普通问题' },
        { role: 'assistant', text: '普通回答' },
      ],
      model: async ({ messages }) => {
        captured.push(JSON.parse(JSON.stringify(messages)));
        return { text: '好的' };
      },
    });
    assert.equal((await agent.send('现在的问题')).status, 'ok');
    const prior = captured[0].slice(1, captured[0].length - 1);
    assert.deepEqual(prior, [
      { role: 'user', content: '普通问题' },
      { role: 'assistant', content: '普通回答' },
    ]);
  });

  return results;
}
