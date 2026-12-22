/**
 * Miuin Android 0.9.0-preview06 — Agent Core, Tool Dispatch, Context Domain, CSV & Explicit Local Commands (ESM)
 *
 * Contract:
 *   createAgent({
 *     run, linux?, model?, history?, onTool?, toolClient?, getHour?, getNow?,
 *     maxModelCalls?, maxToolCalls?, preferences?, runtimeReady?, webEnabled?, onSources?
 *   }) -> { send(text, file), reset() }
 *   - run(code, input): async (string, unknown) => parsed JSON value (isolated Rhino sandbox; throws on error/cancel)
 *   - linux(command): optional legacy async (string) => string (used only when toolClient is absent)
 *   - toolClient: optional createToolClient(...) instance; when provided host/web tools route through it
 *   - model({messages, tools}): optional async adapter (native bridge.askModel or offline Mock)
 *   - history: optional flat visible { role: 'user'|'assistant', text: string }[] prior completed pairs
 *   - preferences: optional flat effective preferences object per contract
 *   - runtimeReady: optional boolean reflecting offline Linux Runtime availability
 *   - webEnabled: optional boolean enabling web_search, web_fetch and download_file registration
 *   - onSources(sources): optional callback receiving validated [{ url, title }] arrays from web results
 *   - onTool({ phase, id, name, ok?, elapsedMs?, summary?, details? }): safe tool activity observer
 *   - file: null | { name: string, text: string }
 *   - send(text, file): async =>
 *       { status: 'ok', text, reaction?: 'wink'|'smile'|'surprise', artifact?: { name, text } }
 *       | { status: 'busy'|'error', text }
 *   - reset(): sync => boolean
 *
 * Security & Scope Guarantees:
 *   - Standard ESM with zero persistent storage and zero logging.
 *   - Default offline Mock model; optional native-provided model/tool adapters may be injected
 *     (credentials never enter this module; only structured messages/tools/results cross).
 *   - Never evaluates scripts in the WebView; CSV/JS scripts go through the isolated sandbox `run(code, input)`.
 *   - Explicit `/linux`, `/python` and `/files` are deterministic local paths: never model-driven,
 *     never retried, never entered into model history.
 *   - Model-proposed tools are validated locally and gated by native policy/approval; denial/cancel/timeout
 *     and policy/host failures are terminal. No automatic retries or duplicate side effects.
 *   - Default budgets: 24 model calls and 16 execution tool calls per turn (lower caps configurable);
 *     policy timeout defaults to 60s and is bounded to 600s by native policy.
 *   - Tool inputs/results may cross to the model provider only through the injected model adapter;
 *     raw files are never persisted into model history and onTool details never include raw content/secrets.
 *   - Errors are mapped to fixed safe Chinese actionable messages; raw provider content/secrets are never echoed.
 */

import {
  createSession,
  STATUS,
  isPlainObject,
  deepClone,
  utf8ByteLength,
  evaluateExpression,
  resolveTurnBudget,
  validateBudgetOption,
  TOOL_SCHEMAS,
  TOOL_LIMITS,
  validateRelativePath,
  validateWebUrl,
  validateTodoItems,
  validateToolArgs,
  validateToolResult,
  normalizePreferences,
  buildSystemPrompt,
  buildContextMessages
} from './core/index.js';

export { utf8ByteLength };

export const LIMITS = Object.freeze({
  MAX_CODE_BYTES: 8 * 1024,          // 8 KiB UTF-8
  MAX_INPUT_BYTES: 64 * 1024,        // 64 KiB UTF-8
  MAX_OUTPUT_BYTES: 64 * 1024,       // 64 KiB UTF-8
  MAX_MESSAGE_LENGTH: 16000,
  MAX_LINUX_COMMAND_BYTES: 2048,     // 2 KiB UTF-8
  MAX_LINUX_OUTPUT_BYTES: 8 * 1024,  // 8 KiB UTF-8
  MAX_MODEL_CALLS_PER_TURN: 24,      // default bounded multi-step model budget
  MAX_TOOL_CALLS_PER_TURN: 16,       // default execution tool calls per turn
  MAX_LINUX_CALLS_PER_TURN: 16,      // legacy alias for the shared execution budget
  MAX_MODEL_MESSAGES: 64,            // native model request message ceiling
  MAX_PYTHON_CODE_BYTES: 12 * 1024,  // 12 KiB UTF-8 explicit /python and execute_python
  MAX_FILES_PATH_CHARS: 512,
  MAX_HISTORY_PAIRS: 8,              // restored prior visible pairs
  MAX_HISTORY_MESSAGE_BYTES: 8 * 1024,
  MAX_HISTORY_TEXT_CHARS: 8000,
  MAX_HISTORY_BYTES: 64 * 1024       // total model-visible history budget
});

export const REACTION_KINDS = Object.freeze(['wink', 'smile', 'surprise']);

export const SAMPLE_CSV = Object.freeze({
  name: 'sample-expenses.csv',
  text: [
    '项目,分类,数量,金额',
    '"文具, 笔记本",日常,3,45.5',
    '"咖啡, 拿铁",饮品,2,64',
    '零食礼包,零食,1,28.5',
    '"收纳盒, 桌面款",日常,2,72'
  ].join('\n')
});

export const AGENT_HINTS = Object.freeze({
  welcomeText:
    '嗨，我是 Miuin（离线尝鲜版）。可以问我现在几点、让我微笑/惊讶/眨眼，导入 CSV 后发「汇总当前 CSV」，没文件也能发「用示例数据汇总」；发送「/linux 单行命令」「/python 代码」「/files [路径]」可在不调用模型的情况下列出工作区或执行本地命令。',
  placeholder: '试试说：现在几点 / /files / /linux uname -m / 汇总当前 CSV',
  sampleFileName: SAMPLE_CSV.name,
  sampleCommand: '用示例数据汇总',
  fileSummaryCommand: '汇总当前 CSV',
  linuxCommandPrefix: '/linux',
  pythonCommandPrefix: '/python',
  filesCommandPrefix: '/files',
  commands: Object.freeze([
    Object.freeze({ label: '问时间', text: '现在几点？', description: '调用 get_local_hour 读取本机小时' }),
    Object.freeze({ label: '微笑', text: '笑一笑吧', description: '调用 request_reaction(smile)' }),
    Object.freeze({ label: '惊讶', text: '露出惊讶的表情', description: '调用 request_reaction(surprise)' }),
    Object.freeze({ label: '眨眼', text: '朝我眨下眼吧', description: '调用 request_reaction(wink)' }),
    Object.freeze({ label: '汇总已导入 CSV', text: '汇总当前 CSV', description: '在隔离沙盒汇总当前导入 CSV 的数值列并生成 summary.json' }),
    Object.freeze({ label: '无文件体验示例', text: '用示例数据汇总', description: '使用内置示例 CSV 在沙盒跑通数值汇总并生成 summary.json' }),
    Object.freeze({ label: 'Linux 系统架构', text: '/linux uname -m', description: '调用 linux_shell 执行显式单行 Linux 命令（需原生确认）' }),
    Object.freeze({ label: '列出工作区文件', text: '/files', description: '显式本地命令：列出工作区根目录（无需模型调用）' }),
    Object.freeze({ label: 'Python 自检', text: '/python\nprint(6 * 7)', description: '显式本地命令：执行多行 Python 代码（需原生确认，无需模型调用）' })
  ])
});

// Dynamic system prompts are built per session/turn via core/context.js buildSystemPrompt().

/**
 * Fixed trusted ES5 function body executed by the isolated JS sandbox.
 * Parameter `input` is the parsed JSON value: { name: string, csv: string }.
 * Must explicitly return a JSON-compatible plain object.
 * Strictly ES5 (var / function / Array.prototype.map & reduce), <= 8 KiB UTF-8.
 */
export const CSV_SUMMARY_SCRIPT = [
  "'use strict';",
  "if (!input || typeof input !== 'object' || typeof input.csv !== 'string') {",
  "  return { ok: false, code: 'INVALID_INPUT', error: '缺少有效的 CSV 文本输入。' };",
  '}',
  "var rawName = typeof input.name === 'string' ? input.name.trim() : '';",
  "var fileName = rawName ? rawName.slice(0, 128) : 'data.csv';",
  'var text = input.csv;',
  'if (text.length > 0 && text.charCodeAt(0) === 0xFEFF) {',
  '  text = text.slice(1);',
  '}',
  'var rows = [];',
  'var skippedEmptyLines = 0;',
  'var row = [];',
  "var field = '';",
  'var inQuotes = false;',
  'var fieldQuoted = false;',
  'var rowHasQuote = false;',
  'var atFieldStart = true;',
  'var hasRowActivity = false;',
  'var i = 0;',
  'var len = text.length;',
  'function finishRow() {',
  '  row.push(field);',
  "  if (row.length === 1 && !rowHasQuote && row[0].trim() === '') {",
  '    skippedEmptyLines += 1;',
  '  } else {',
  '    rows.push(row);',
  '  }',
  '  row = [];',
  "  field = '';",
  '  fieldQuoted = false;',
  '  rowHasQuote = false;',
  '  atFieldStart = true;',
  '  hasRowActivity = false;',
  '}',
  'while (i < len) {',
  '  var ch = text.charAt(i);',
  '  if (inQuotes) {',
  "    if (ch === '\"') {",
  "      if (i + 1 < len && text.charAt(i + 1) === '\"') {",
  "        field += '\"';",
  '        i += 2;',
  '        continue;',
  '      }',
  '      inQuotes = false;',
  '      i += 1;',
  '      while (i < len) {',
  '        var ws = text.charAt(i);',
  "        if (ws === ' ' || ws === '\\t') {",
  '          i += 1;',
  '          continue;',
  '        }',
  '        break;',
  '      }',
  '      if (i < len) {',
  '        var sep = text.charAt(i);',
  "        if (sep !== ',' && sep !== '\\n' && sep !== '\\r') {",
  "          return { ok: false, code: 'INVALID_QUOTE', error: 'CSV 引号后存在非法字符。' };",
  '        }',
  '      }',
  '      continue;',
  '    }',
  '    field += ch;',
  '    i += 1;',
  '    continue;',
  '  }',
  "  if (!fieldQuoted && ch === '\"' && (atFieldStart || field.trim() === '')) {",
  "    field = '';",
  '    inQuotes = true;',
  '    fieldQuoted = true;',
  '    rowHasQuote = true;',
  '    atFieldStart = false;',
  '    hasRowActivity = true;',
  '    i += 1;',
  '    continue;',
  '  }',
  "  if (ch === ',') {",
  '    row.push(field);',
  "    field = '';",
  '    fieldQuoted = false;',
  '    atFieldStart = true;',
  '    hasRowActivity = true;',
  '    i += 1;',
  '    continue;',
  '  }',
  "  if (ch === '\\r' || ch === '\\n') {",
  "    if (ch === '\\r' && i + 1 < len && text.charAt(i + 1) === '\\n') {",
  '      i += 2;',
  '    } else {',
  '      i += 1;',
  '    }',
  "    if (!hasRowActivity && row.length === 0 && field === '') {",
  '      skippedEmptyLines += 1;',
  '    } else {',
  '      finishRow();',
  '    }',
  '    continue;',
  '  }',
  "  if (ch === '\"') {",
  "    return { ok: false, code: 'INVALID_QUOTE', error: 'CSV 字段中出现未转义引号。' };",
  '  }',
  '  field += ch;',
  '  atFieldStart = false;',
  '  hasRowActivity = true;',
  '  i += 1;',
  '}',
  'if (inQuotes) {',
  "  return { ok: false, code: 'UNCLOSED_QUOTE', error: 'CSV 引号未闭合。' };",
  '}',
  'if (hasRowActivity) {',
  '  finishRow();',
  '}',
  'if (rows.length === 0) {',
  '  return {',
  '    ok: true,',
  '    empty: true,',
  "    emptyReason: 'empty_file',",
  '    fileName: fileName,',
  '    rowCount: 0,',
  '    columnCount: 0,',
  '    skippedEmptyLines: skippedEmptyLines,',
  '    truncated: false,',
  '    numericColumns: []',
  '  };',
  '}',
  'var MAX_COLUMNS = 200;',
  'var rawColCount = rows.reduce(function (acc, r) {',
  '  return r.length > acc ? r.length : acc;',
  '}, 0);',
  'var truncated = rawColCount > MAX_COLUMNS;',
  'var colCount = truncated ? MAX_COLUMNS : rawColCount;',
  'var headerRow = rows[0];',
  'var headers = [];',
  'for (var h = 0; h < colCount; h += 1) {',
  "  var rawH = h < headerRow.length ? String(headerRow[h]).trim() : '';",
  "  headers.push(rawH ? rawH.slice(0, 80) : 'column_' + (h + 1));",
  '}',
  'var dataRows = rows.slice(1);',
  'if (dataRows.length === 0) {',
  '  return {',
  '    ok: true,',
  '    empty: true,',
  "    emptyReason: 'no_data_rows',",
  '    fileName: fileName,',
  '    rowCount: 0,',
  '    columnCount: colCount,',
  '    skippedEmptyLines: skippedEmptyLines,',
  '    truncated: truncated,',
  '    numericColumns: []',
  '  };',
  '}',
  'var NUM_PLAIN = /^[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?$/;',
  'var NUM_COMMA = /^[+-]?\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?$/;',
  'function parseNum(raw) {',
  '  var s = String(raw).trim();',
  '  if (!s) return null;',
  '  var norm = s;',
  '  if (NUM_COMMA.test(s)) {',
  "    norm = s.replace(/,/g, '');",
  '  } else if (!NUM_PLAIN.test(s)) {',
  '    return false;',
  '  }',
  '  var n = Number(norm);',
  "  if (typeof n !== 'number' || !isFinite(n)) return false;",
  '  return n;',
  '}',
  'function roundNum(n) {',
  "  if (typeof n !== 'number' || !isFinite(n)) return 0;",
  '  var r = Number(n.toPrecision(12));',
  '  return r === 0 ? 0 : r;',
  '}',
  'var numericColumns = [];',
  'for (var c = 0; c < colCount; c += 1) {',
  '  var parsedCol = dataRows.map(function (r) {',
  "    return parseNum(c < r.length ? r[c] : '');",
  '  });',
  '  var values = [];',
  '  var emptyCount = 0;',
  '  var nonNumericCount = 0;',
  '  for (var ri = 0; ri < parsedCol.length; ri += 1) {',
  '    var cell = parsedCol[ri];',
  '    if (cell === null) {',
  '      emptyCount += 1;',
  '    } else if (cell === false) {',
  '      nonNumericCount += 1;',
  '    } else {',
  '      values.push(cell);',
  '    }',
  '  }',
  '  if (values.length > 0 && nonNumericCount === 0) {',
  '    var sum = values.reduce(function (acc, v) { return acc + v; }, 0);',
  '    var min = values.reduce(function (acc, v) { return v < acc ? v : acc; }, values[0]);',
  '    var max = values.reduce(function (acc, v) { return v > acc ? v : acc; }, values[0]);',
  '    var mean = sum / values.length;',
  '    if (!isFinite(sum) || !isFinite(mean)) {',
  "      return { ok: false, code: 'NUMERIC_OVERFLOW', error: '数值列求和超出范围。' };",
  '    }',
  '    numericColumns.push({',
  '      index: c,',
  '      name: headers[c],',
  '      count: values.length,',
  '      emptyCount: emptyCount,',
  '      sum: roundNum(sum),',
  '      mean: roundNum(mean),',
  '      min: roundNum(min),',
  '      max: roundNum(max)',
  '    });',
  '  }',
  '}',
  'if (numericColumns.length === 0) {',
  '  return {',
  '    ok: true,',
  '    empty: true,',
  "    emptyReason: 'no_numeric_columns',",
  '    fileName: fileName,',
  '    rowCount: dataRows.length,',
  '    columnCount: colCount,',
  '    skippedEmptyLines: skippedEmptyLines,',
  '    truncated: truncated,',
  '    numericColumns: []',
  '  };',
  '}',
  'return {',
  '  ok: true,',
  '  empty: false,',
  '  fileName: fileName,',
  '  rowCount: dataRows.length,',
  '  columnCount: colCount,',
  '  skippedEmptyLines: skippedEmptyLines,',
  '  truncated: truncated,',
  '  numericColumns: numericColumns',
  '};'
].join('\n');

function isNonNegSafeInt(v) {
  return typeof v === 'number' && Number.isSafeInteger(v) && v >= 0;
}

function isFiniteNum(v) {
  return typeof v === 'number' && Number.isFinite(v);
}

function sanitizeDisplayName(name) {
  const s = typeof name === 'string' ? name.trim().replace(/[\r\n\t\u0000-\u001f]/g, ' ') : '';
  return s ? s.slice(0, 64) : 'data.csv';
}

function classifyFailure(err, budget) {
  if (err && typeof err === 'object' && typeof err.safeText === 'string') {
    return err.safeText;
  }
  const code = err && typeof err === 'object' && typeof err.code === 'string' ? err.code : '';
  const msg = err && typeof err === 'object' && typeof err.message === 'string' ? err.message : '';

  if ((err && err.cancelled === true) || code === 'CANCELLED' || /取消|cancel|abort/i.test(msg)) {
    return '本次本地计算已取消，可以重新发送。';
  }
  if (code === 'TIMEOUT' || /超时|timeout/i.test(msg)) {
    return '本地计算超时，请重试或换一个更小的 CSV 文件。';
  }
  if (code === 'HOST_UNAVAILABLE' || /宿主/.test(msg)) {
    return '当前未连接到本地沙盒环境，暂时无法汇总 CSV。';
  }
  if (code === 'INPUT_TOO_LARGE' || /64\s*KiB/i.test(msg)) {
    return '输入数据超过 64 KiB 限制，请换一个更小的 CSV 文件再试。';
  }
  if (code === 'OUTPUT_TOO_LARGE') {
    return '汇总结果超过 64 KiB 限制，请减少列数后重试。';
  }
  if (code === 'UNCLOSED_QUOTE') {
    return 'CSV 引号未闭合，请检查文件格式后重试。';
  }
  if (code === 'INVALID_QUOTE') {
    return 'CSV 引号格式无效，请检查文件格式后重试。';
  }
  if (code === 'NUMERIC_OVERFLOW') {
    return 'CSV 中存在超出计算范围的超大数值，无法完成汇总。';
  }
  if (code === 'INVALID_SANDBOX_OUTPUT') {
    return '沙盒返回的结果格式无效，请重试。';
  }
  if (code === 'INVALID_FILE') {
    return '当前文件不可用，请重新导入 CSV 后重试。';
  }
  if (code === 'MODEL_CALL_LIMIT' || code === 'TOOL_BUDGET_EXCEEDED' || code === 'BUDGET_EXCEEDED') {
    return modelBudgetMessage(budget);
  }
  const httpStatus = extractHttpStatus(err);
  if (httpStatus !== null) {
    return httpStatusMessage(httpStatus);
  }
  if (code === 'INVALID_PROTOCOL' || code === 'INVALID_RESPONSE') {
    return '返回结果格式无效，请重试。';
  }
  if (/TLS|SSL|证书|握手/i.test(msg)) {
    return '安全连接（TLS）校验失败，请检查网络与证书。';
  }
  if (/鉴权|认证|API Key|unauthorized|forbidden/i.test(msg)) {
    return '服务鉴权失败，请检查设置中的凭据与权限。';
  }
  if (/quota|额度|配额|余额|限流|rate limit|too many requests/i.test(msg)) {
    return '服务额度不足或请求过于频繁，请稍后重试。';
  }
  return '本次本地处理失败，请稍后重试。';
}

function makeControlledError(code, safeText) {
  const err = new Error(safeText);
  err.code = code;
  err.safeText = safeText;
  return err;
}

function validateSandboxOutput(raw) {
  if (!isPlainObject(raw) || typeof raw.ok !== 'boolean') {
    throw makeControlledError('INVALID_SANDBOX_OUTPUT', '沙盒返回的结果格式无效，请重试。');
  }

  if (!raw.ok) {
    const code = typeof raw.code === 'string' ? raw.code : 'CSV_PARSE_ERROR';
    throw makeControlledError(code, classifyFailure({ code }));
  }

  if (
    typeof raw.empty !== 'boolean' ||
    typeof raw.fileName !== 'string' ||
    !isNonNegSafeInt(raw.rowCount) ||
    !isNonNegSafeInt(raw.columnCount) ||
    !isNonNegSafeInt(raw.skippedEmptyLines) ||
    !Array.isArray(raw.numericColumns)
  ) {
    throw makeControlledError('INVALID_SANDBOX_OUTPUT', '沙盒返回的结果格式无效，请重试。');
  }

  const normalizedCols = [];
  for (let i = 0; i < raw.numericColumns.length; i += 1) {
    const col = raw.numericColumns[i];
    if (
      !isPlainObject(col) ||
      typeof col.name !== 'string' ||
      !isNonNegSafeInt(col.index) ||
      !isNonNegSafeInt(col.count) ||
      col.count < 1 ||
      !isNonNegSafeInt(col.emptyCount) ||
      !isFiniteNum(col.sum) ||
      !isFiniteNum(col.mean) ||
      !isFiniteNum(col.min) ||
      !isFiniteNum(col.max)
    ) {
      throw makeControlledError('INVALID_SANDBOX_OUTPUT', '沙盒返回的结果格式无效，请重试。');
    }
    normalizedCols.push({
      index: col.index,
      name: col.name,
      count: col.count,
      emptyCount: col.emptyCount,
      sum: col.sum,
      mean: col.mean,
      min: col.min,
      max: col.max
    });
  }

  const empty = raw.empty || normalizedCols.length === 0;
  const emptyReason = empty
    ? (typeof raw.emptyReason === 'string' ? raw.emptyReason : 'no_numeric_columns')
    : null;

  return {
    empty,
    emptyReason,
    fileName: sanitizeDisplayName(raw.fileName),
    rowCount: raw.rowCount,
    columnCount: raw.columnCount,
    skippedEmptyLines: raw.skippedEmptyLines,
    truncated: Boolean(raw.truncated),
    numericColumns: normalizedCols
  };
}

function extractAddressName(text) {
  const match = text.match(/(?:^|[，。！？,!?\s])(?:以后)?(?:请)?(?:改口)?叫我\s*([^，。！？,!?\s]{1,20})/u);
  return match ? match[1] : null;
}

function detectReactionKind(text) {
  const candidates = [];
  const winkMatch = text.match(/眨|wink/i);
  if (winkMatch) candidates.push({ kind: 'wink', index: winkMatch.index });

  if (!/别笑|不要笑|不好笑|没笑/u.test(text)) {
    const smileMatch = text.match(/微笑|笑|smile/i);
    if (smileMatch) candidates.push({ kind: 'smile', index: smileMatch.index });
  }

  const surpriseMatch = text.match(/惊讶|吃惊|惊呆|吓一跳|惊|surprise/i);
  if (surpriseMatch) candidates.push({ kind: 'surprise', index: surpriseMatch.index });

  if (candidates.length === 0) return null;
  candidates.sort((a, b) => a.index - b.index);
  return candidates[0].kind;
}

function detectCsvIntent(text) {
  const trimmed = text.trim();
  const exactSample = /^(?:示例|示例数据|示例\s*csv|试用示例|体验示例|sample(?:\s*csv)?)$/i.test(trimmed);
  const mentionsSample = /(?:示例|样例|内置|演示|体验|试用|sample)/i.test(text);
  const mentionsCsvAction = /(?:csv|汇总|统计|分析|数据|表格|合计|总计|求和|均值|平均|summary|数值|试|体验|跑|算|看)/i.test(text);

  if (exactSample || (mentionsSample && mentionsCsvAction)) {
    return 'sample';
  }

  const asksFileSummary =
    /(?:汇总|统计|合计|总计|求和|均值|平均|summary|csv|数值列)/i.test(text) ||
    /(?:分析|计算|算一下|处理).*(?:文件|表格|数据)/u.test(text);

  if (asksFileSummary) {
    return 'file';
  }

  return null;
}

function detectTimeIntent(text, csvIntent) {
  if (/几点|报时|适合休息|休息/u.test(text)) {
    return true;
  }
  if (!csvIntent && /时间|小时/u.test(text)) {
    return true;
  }
  return false;
}

function formatSummaryText(summary) {
  const label = summary.source === 'sample'
    ? `内置示例「${summary.fileName}」`
    : `「${summary.fileName}」`;

  if (summary.empty) {
    if (summary.emptyReason === 'empty_file') {
      return `${label}是空文件，没有可汇总的数据，未生成 summary.json。`;
    }
    if (summary.emptyReason === 'no_data_rows') {
      return `${label}只有表头（${summary.columnCount} 列），没有数据行，未生成 summary.json。`;
    }
    return `${label}共有 ${summary.rowCount} 行、${summary.columnCount} 列，但没有找到可汇总的数值列，未生成 summary.json。`;
  }

  const maxDisplayCols = 5;
  const shown = summary.numericColumns.slice(0, maxDisplayCols).map((col) => {
    const emptyNote = col.emptyCount > 0 ? `，空值 ${col.emptyCount}` : '';
    return `${col.name}（${col.count} 项${emptyNote}，合计 ${col.sum}，均值 ${col.mean}）`;
  });
  const moreNote =
    summary.numericColumns.length > maxDisplayCols
      ? ` 等共 ${summary.numericColumns.length} 个数值列`
      : '';
  const skipNote = summary.skippedEmptyLines > 0 ? `，已跳过 ${summary.skippedEmptyLines} 个空行` : '';
  const truncNote = summary.truncated ? '（列数超过上限，仅统计前 200 列）' : '';

  return `已完成${label}数值列汇总（共 ${summary.rowCount} 行，${summary.numericColumns.length} 个数值列${skipNote}）${truncNote}：${shown.join('；')}${moreNote}。已生成 summary.json。`;
}

const LINUX_PREFIX = '/linux';
const PYTHON_PREFIX = '/python';
const FILES_PREFIX = '/files';
const LINUX_TRUNCATE_PREFIX = '...（输出已截断，仅保留尾部）\n';
const LINUX_LEADING_NOISE_RE = /^[\s\u0000-\u001F\u007F-\u009F\u00AD\u034F\u061C\u180E\u200B-\u200F\u2028-\u202E\u2060-\u2069\uFEFF\uFFF9-\uFFFB]$/;
const LINUX_CONTROL_CHAR_RE = /[\u0000-\u001F\u007F-\u009F\u2028\u2029]/;
const LINUX_BIDI_ZERO_WIDTH_RE = /[\u00AD\u034F\u061C\u180E\u200B-\u200F\u202A-\u202E\u2060-\u2069\uFEFF\uFFF9-\uFFFB]/;
const PYTHON_CONTROL_CHAR_RE = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F-\u009F\u2028\u2029]/;
const EXIT_CODE_TAIL_RE = /(?:^|\r?\n)\[exit code:\s*(-?\d+)\]\s*$/;

function hasLoneSurrogate(str) {
  for (let i = 0; i < str.length; i += 1) {
    const code = str.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      if (i + 1 >= str.length) return true;
      const next = str.charCodeAt(i + 1);
      if (next < 0xdc00 || next > 0xdfff) return true;
      i += 1;
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      return true;
    }
  }
  return false;
}

function isCommandCandidate(text, prefix) {
  if (typeof text !== 'string') return false;
  let i = 0;
  while (i < text.length && LINUX_LEADING_NOISE_RE.test(text.charAt(i))) {
    i += 1;
  }
  return text.slice(i, i + prefix.length).toLowerCase() === prefix;
}

function isLinuxCandidate(text) {
  return isCommandCandidate(text, LINUX_PREFIX);
}

function isPythonCandidate(text) {
  return isCommandCandidate(text, PYTHON_PREFIX);
}

function isFilesCandidate(text) {
  return isCommandCandidate(text, FILES_PREFIX);
}

function isExplicitCommandText(text) {
  return isLinuxCandidate(text) || isPythonCandidate(text) || isFilesCandidate(text);
}

/**
 * Validates a single-line Linux command against shared contract limits and character rules.
 * @param {unknown} command
 * @returns {{ ok: true, command: string } | { ok: false, code: string, message: string }}
 */
export function validateLinuxCommand(command) {
  if (typeof command !== 'string') {
    return {
      ok: false,
      code: 'INVALID_LINUX_COMMAND',
      message: 'Linux 命令必须是文本，请使用 "/linux <单行命令>"。'
    };
  }
  if (command.length > LIMITS.MAX_LINUX_COMMAND_BYTES) {
    return {
      ok: false,
      code: 'LINUX_COMMAND_TOO_LARGE',
      message: `Linux 命令超过 ${LIMITS.MAX_LINUX_COMMAND_BYTES} 字节 UTF-8 上限，请缩短后重试。`
    };
  }
  if (LINUX_CONTROL_CHAR_RE.test(command)) {
    return {
      ok: false,
      code: 'INVALID_LINUX_CONTROL_CHAR',
      message: 'Linux 命令不能包含换行或控制字符，仅支持单行命令。'
    };
  }
  if (LINUX_BIDI_ZERO_WIDTH_RE.test(command) || hasLoneSurrogate(command)) {
    return {
      ok: false,
      code: 'INVALID_LINUX_INVISIBLE_CHAR',
      message: 'Linux 命令包含禁止的双向控制或零宽隐藏字符，已拒绝执行。'
    };
  }
  if (utf8ByteLength(command) > LIMITS.MAX_LINUX_COMMAND_BYTES) {
    return {
      ok: false,
      code: 'LINUX_COMMAND_TOO_LARGE',
      message: `Linux 命令超过 ${LIMITS.MAX_LINUX_COMMAND_BYTES} 字节 UTF-8 上限，请缩短后重试。`
    };
  }
  const normalized = command.trim();
  if (normalized.length === 0) {
    return {
      ok: false,
      code: 'EMPTY_LINUX_COMMAND',
      message: 'Linux 命令不能为空，请使用 "/linux <单行命令>"（例如 /linux uname -m）。'
    };
  }
  return { ok: true, command: normalized };
}

/**
 * Parses explicit `/linux <single-line command>` input before any fuzzy intent parsing.
 * @param {unknown} text
 * @returns {{ matched: false } | { matched: true, ok: true, command: string } | { matched: true, ok: false, code: string, message: string }}
 */
export function parseExplicitLinuxInput(text) {
  if (typeof text !== 'string' || !isLinuxCandidate(text)) {
    return { matched: false };
  }

  if (!text.startsWith(LINUX_PREFIX)) {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_LINUX_SYNTAX',
      message: 'Linux 命令必须以小写 "/linux " 开头，不能包含前导空白、隐藏字符或大小写变体。'
    };
  }

  if (text.length === LINUX_PREFIX.length) {
    return {
      matched: true,
      ok: false,
      code: 'EMPTY_LINUX_COMMAND',
      message: 'Linux 命令不能为空，请使用 "/linux <单行命令>"（例如 /linux uname -m）。'
    };
  }

  if (text.charCodeAt(LINUX_PREFIX.length) !== 0x20) {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_LINUX_SYNTAX',
      message: 'Linux 命令格式无效："/linux" 后必须紧跟 ASCII 空格和单行命令（例如 /linux uname -m）。'
    };
  }

  const rawCommand = text.slice(LINUX_PREFIX.length + 1);
  const check = validateLinuxCommand(rawCommand);
  if (!check.ok) {
    return {
      matched: true,
      ok: false,
      code: check.code,
      message: check.message
    };
  }

  return {
    matched: true,
    ok: true,
    command: check.command
  };
}

/**
 * Parses explicit `/python <multiline code>` input. Deterministic local path, never model-driven.
 * @param {unknown} text
 * @returns {{ matched: false } | { matched: true, ok: true, code: string } | { matched: true, ok: false, code: string, message: string }}
 */
export function parseExplicitPythonInput(text) {
  if (typeof text !== 'string' || !isPythonCandidate(text)) {
    return { matched: false };
  }
  if (!text.startsWith(PYTHON_PREFIX)) {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_PYTHON_SYNTAX',
      message: 'Python 命令必须以小写 "/python" 开头，不能包含前导空白、隐藏字符或大小写变体。'
    };
  }
  if (text.length === PYTHON_PREFIX.length) {
    return {
      matched: true,
      ok: false,
      code: 'EMPTY_PYTHON_CODE',
      message: 'Python 代码不能为空，请使用 "/python <多行代码>"。'
    };
  }
  const next = text.charAt(PYTHON_PREFIX.length);
  let codeStart;
  if (next === '\r' && text.charAt(PYTHON_PREFIX.length + 1) === '\n') {
    codeStart = PYTHON_PREFIX.length + 2;
  } else if (next === ' ' || next === '\t' || next === '\n' || next === '\r') {
    codeStart = PYTHON_PREFIX.length + 1;
  } else {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_PYTHON_SYNTAX',
      message: '"/python" 后必须紧跟空格或换行和 Python 代码。'
    };
  }
  const code = text.slice(codeStart);
  if (code.trim().length === 0) {
    return {
      matched: true,
      ok: false,
      code: 'EMPTY_PYTHON_CODE',
      message: 'Python 代码不能为空，请使用 "/python <多行代码>"。'
    };
  }
  if (
    PYTHON_CONTROL_CHAR_RE.test(code) ||
    LINUX_BIDI_ZERO_WIDTH_RE.test(code) ||
    hasLoneSurrogate(code)
  ) {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_PYTHON_CHARS',
      message: 'Python 代码包含禁止的控制字符或隐藏字符。'
    };
  }
  if (utf8ByteLength(code) > LIMITS.MAX_PYTHON_CODE_BYTES) {
    return {
      matched: true,
      ok: false,
      code: 'PYTHON_CODE_TOO_LARGE',
      message: `Python 代码超过 ${LIMITS.MAX_PYTHON_CODE_BYTES / 1024} KiB UTF-8 上限，请缩短后重试。`
    };
  }
  return { matched: true, ok: true, code };
}

/**
 * Parses explicit `/files [relative path]` input. Root "" lists /workspace.
 * @param {unknown} text
 * @returns {{ matched: false } | { matched: true, ok: true, path: string } | { matched: true, ok: false, code: string, message: string }}
 */
export function parseExplicitFilesInput(text) {
  if (typeof text !== 'string' || !isFilesCandidate(text)) {
    return { matched: false };
  }
  if (!text.startsWith(FILES_PREFIX)) {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_FILES_SYNTAX',
      message: '文件列表命令必须以小写 "/files" 开头，不能包含前导空白、隐藏字符或大小写变体。'
    };
  }
  if (text.length === FILES_PREFIX.length) {
    return { matched: true, ok: true, path: '' };
  }
  if (text.charAt(FILES_PREFIX.length) !== ' ') {
    return {
      matched: true,
      ok: false,
      code: 'INVALID_FILES_SYNTAX',
      message: '"/files" 后只能跟 ASCII 空格和相对路径（例如 /files 或 /files notes）。'
    };
  }
  const rawPath = text.slice(FILES_PREFIX.length + 1).trim();
  if (rawPath.length === 0) {
    return { matched: true, ok: true, path: '' };
  }
  const check = validateRelativePath(rawPath, { allowRoot: true });
  if (!check.ok) {
    return { matched: true, ok: false, code: check.code, message: check.message };
  }
  return { matched: true, ok: true, path: check.path };
}

function tailSliceByUtf8Bytes(text, maxBytes) {
  if (maxBytes <= 0) return '';
  let used = 0;
  let startIdx = text.length;
  for (let i = text.length - 1; i >= 0; i -= 1) {
    const code = text.charCodeAt(i);
    let cpStart = i;
    let charBytes = 3;
    if (code >= 0xdc00 && code <= 0xdfff && i - 1 >= 0) {
      const high = text.charCodeAt(i - 1);
      if (high >= 0xd800 && high <= 0xdbff) {
        cpStart = i - 1;
        charBytes = 4;
      }
    } else if (code <= 0x7f) {
      charBytes = 1;
    } else if (code <= 0x7ff) {
      charBytes = 2;
    }
    if (used + charBytes > maxBytes) {
      break;
    }
    used += charBytes;
    startIdx = cpStart;
    i = cpStart;
  }
  return text.slice(startIdx);
}

/**
 * Caps Linux command output to maxBytes UTF-8 while preserving the tail (including exit status)
 * and never splitting UTF-16 surrogate pairs.
 * @param {string} rawOutput
 * @param {number} [maxBytes]
 * @returns {{ text: string, truncated: boolean }}
 */
export function capLinuxOutputTail(rawOutput, maxBytes = LIMITS.MAX_LINUX_OUTPUT_BYTES) {
  const text = String(rawOutput);
  if (utf8ByteLength(text) <= maxBytes) {
    return { text, truncated: false };
  }

  const prefixBytes = utf8ByteLength(LINUX_TRUNCATE_PREFIX);
  const usePrefix = prefixBytes < maxBytes;
  const budget = usePrefix ? maxBytes - prefixBytes : maxBytes;

  return {
    text: (usePrefix ? LINUX_TRUNCATE_PREFIX : '') + tailSliceByUtf8Bytes(text, budget),
    truncated: true
  };
}

function classifyLinuxFailure(err) {
  if (err && typeof err === 'object' && typeof err.safeText === 'string') {
    return err.safeText;
  }
  const code = err && typeof err === 'object' && typeof err.code === 'string' ? err.code : '';
  const msg = err && typeof err === 'object' && typeof err.message === 'string' ? err.message : '';

  if (/无法显示原生审批弹窗/.test(msg)) {
    return '无法显示原生 Linux 审批弹窗，已拒绝本次命令，未运行任何命令。';
  }
  if (/未处于前台|前台活跃状态/.test(msg)) {
    return '应用当前不在前台，已拒绝 Linux 命令审批，未运行任何命令。';
  }
  if (
    code === 'DENIED' ||
    code === 'USER_DENIED' ||
    code === 'PERMISSION_DENIED' ||
    /拒绝|未批准|不同意|denied|declined|reject/i.test(msg)
  ) {
    return '你已拒绝本次 Linux 命令执行，未运行任何命令。';
  }
  if ((err && err.cancelled === true) || code === 'CANCELLED' || /取消|cancel|abort/i.test(msg)) {
    return '本次 Linux 命令已取消，可以重新发送。';
  }
  if (code === 'TIMEOUT' || /超时|timeout|timed out/i.test(msg)) {
    return 'Linux 命令执行超时（上限 60 秒），已终止，请重试。';
  }
  // Preserve sanitized native host diagnostics (Runtime / approval / Linux host messages)
  // only when they pass the strict safe-diagnostic whitelist.
  const hostDiag = getSafeHostDiagnostic(err);
  if (hostDiag) {
    return hostDiag.slice(0, MAX_HOST_DIAG_LENGTH);
  }
  if (
    code === 'HOST_UNAVAILABLE' ||
    code === 'LINUX_UNAVAILABLE' ||
    /宿主|未启用|不可用|未安装|rootfs|not installed|unavailable/i.test(msg)
  ) {
    return '当前未连接到本地 Linux 环境或环境尚未就绪，暂时无法执行命令。';
  }
  if (code === 'BUSY' || /忙|正在运行|busy|already running/i.test(msg)) {
    return '当前已有 Linux 命令正在运行，请等待完成或先取消后再试。';
  }
  if (
    code === 'INVALID_COMMAND' ||
    code === 'INVALID_LINUX_COMMAND' ||
    code === 'INVALID_LINUX_CONTROL_CHAR' ||
    code === 'INVALID_LINUX_INVISIBLE_CHAR' ||
    code === 'LINUX_COMMAND_TOO_LARGE' ||
    code === 'EMPTY_LINUX_COMMAND' ||
    /2048|控制字符|换行|零宽|双向|bidi|不能为空|非法命令/i.test(msg)
  ) {
    return 'Linux 命令格式无效或超出 2048 字节限制，请检查后重试。';
  }
  if (code === 'INVALID_LINUX_OUTPUT') {
    return 'Linux 执行返回了无效的结果格式，请重试。';
  }
  return '本次 Linux 命令执行失败，请稍后重试。';
}

function parseLinuxOutput(rawOutput) {
  if (typeof rawOutput !== 'string') {
    throw makeControlledError('INVALID_LINUX_OUTPUT', 'Linux 执行返回了无效的结果格式，请重试。');
  }

  const capped = capLinuxOutputTail(rawOutput, LIMITS.MAX_LINUX_OUTPUT_BYTES);
  const match = capped.text.match(EXIT_CODE_TAIL_RE);
  if (match) {
    const parsedCode = Number(match[1]);
    const exitCode = Number.isSafeInteger(parsedCode) ? parsedCode : null;
    const body = capped.text.slice(0, match.index).replace(/\r?\n$/, '');
    return {
      output: capped.text,
      body,
      exitCode,
      truncated: capped.truncated
    };
  }

  return {
    output: capped.text,
    body: capped.text,
    exitCode: null,
    truncated: capped.truncated
  };
}

function formatExecutionReply(label, result) {
  const exitCode = typeof result.exitCode === 'number' ? result.exitCode : null;
  const output = typeof result.output === 'string' ? result.output : '';
  const body = typeof result.body === 'string' ? result.body : '';
  const savedPath = typeof result.outputPath === 'string'
    ? sanitizeDetailText(result.outputPath).slice(0, 120)
    : '';
  const savedNote = savedPath ? `，完整输出见 ${savedPath}` : '';

  let header;
  if (exitCode === 0) {
    if (body.length === 0) {
      return `${label}执行完成（退出码 0${savedNote}，无输出）。\n[exit code: 0]`;
    }
    header = `${label}执行完成（退出码 0${savedNote}）：\n`;
  } else if (exitCode !== null) {
    if (body.length === 0) {
      return `${label}执行结束，返回非零退出码 ${exitCode}${savedNote}（无输出）。\n[exit code: ${exitCode}]`;
    }
    header = `${label}执行结束，返回非零退出码 ${exitCode}${savedNote}：\n`;
  } else {
    if (output.trim().length === 0) {
      return `${label}执行完成（无输出）。`;
    }
    header = `${label}执行完成${savedNote ? `（完整输出见 ${savedPath}）` : ''}：\n`;
  }

  const combined = header + output;
  if (utf8ByteLength(combined) <= LIMITS.MAX_LINUX_OUTPUT_BYTES) {
    return combined;
  }

  const headerBytes = utf8ByteLength(header);
  const prefixBytes = utf8ByteLength(LINUX_TRUNCATE_PREFIX);
  const tailBudget = Math.max(0, LIMITS.MAX_LINUX_OUTPUT_BYTES - headerBytes - prefixBytes);
  const stripped = output.startsWith(LINUX_TRUNCATE_PREFIX)
    ? output.slice(LINUX_TRUNCATE_PREFIX.length)
    : output;
  return header + LINUX_TRUNCATE_PREFIX + tailSliceByUtf8Bytes(stripped, tailBudget);
}

function formatLinuxReply(result) {
  return formatExecutionReply('Linux 命令', result);
}

function sanitizeDetailText(text) {
  if (typeof text !== 'string') return '';
  const cleaned = text
    .replace(/[\u0000-\u001F\u007F-\u009F\u2028\u2029]/g, ' ')
    .replace(LINUX_BIDI_ZERO_WIDTH_RE, '')
    .trim();
  return cleaned.slice(0, 160);
}

/**
 * Normalizes a native execution tool result ({ output, exitCode, outputPath? }) to the
 * internal reply shape capped at 8 KiB while preserving the exit status tail.
 */
function normalizeExecutionResult(raw) {
  if (!isPlainObject(raw) || typeof raw.output !== 'string') {
    const err = makeControlledError('INVALID_TOOL_RESULT', '工具返回了无效的结果格式，请重试。');
    err.terminal = true;
    throw err;
  }
  let exitCode = typeof raw.exitCode === 'number' && Number.isInteger(raw.exitCode) ? raw.exitCode : null;
  let outputText = raw.output;
  const tail = outputText.match(EXIT_CODE_TAIL_RE);
  if (exitCode === null && tail) {
    exitCode = Number(tail[1]);
  }
  if (exitCode === null) {
    const err = makeControlledError('INVALID_TOOL_RESULT', '工具返回了无效的结果格式，请重试。');
    err.terminal = true;
    throw err;
  }
  if (!tail) {
    outputText = outputText + (outputText.endsWith('\n') ? '' : '\n') + `[exit code: ${exitCode}]`;
  }
  const parsed = parseLinuxOutput(outputText);
  const normalized = {
    output: parsed.output,
    body: parsed.body,
    exitCode,
    truncated: parsed.truncated
  };
  if (typeof raw.outputPath === 'string' && raw.outputPath.length > 0) {
    normalized.outputPath = raw.outputPath;
  }
  return normalized;
}

function formatFilesReply(path, result) {
  const displayPath = path ? `/workspace/${sanitizeDetailText(path)}` : '/workspace';
  const entries = Array.isArray(result.entries) ? result.entries : [];
  if (entries.length === 0) {
    return `工作区目录 ${displayPath} 为空。`;
  }
  const lines = [`工作区目录 ${displayPath}：`];
  for (const entry of entries) {
    const kind = entry.type === 'dir' ? '[目录]' : '[文件]';
    const entryPath = sanitizeDetailText(entry.path || entry.name);
    if (entry.type === 'file') {
      const size = typeof entry.size === 'number' && Number.isFinite(entry.size) ? entry.size : 0;
      lines.push(`${kind} ${entryPath}（${size} B）`);
    } else {
      lines.push(`${kind} ${entryPath}`);
    }
  }
  if (typeof result.nextOffset === 'number') {
    lines.push(`下一页偏移：${result.nextOffset}`);
  }
  const text = lines.join('\n');
  const capped = capLinuxOutputTail(text, LIMITS.MAX_LINUX_OUTPUT_BYTES);
  return capped.text;
}

const MAX_HOST_DIAG_LENGTH = 300;
const ALLOWED_DIAG_WORDS = new Set([
  'miuin', 'runtime', 'api', 'key', 'base', 'url', 'http', 'https',
  'tls', 'ssl', 'json', 'utf', 'kib', 'linux', 'mock', 'sse',
  'deepseek', 'openai', 'binder', 'dev', 'id', 'v', 'ok'
]);
const SAFE_HOST_DIAG_PREFIX_RE =
  /^(?:模型(?:配置无效|名称无效|请求|服务|工具|输出|返回|流式|响应|鉴权|配额|额度|限流|连接|网络|TLS|超时)|尚未启用或未配置模型服务|已有模型请求正在进行|读取已保存的 API Key 失败|无法解析模型服务主机名|无法连接模型服务|无法绑定 Miuin Runtime|无法读取模型|读取模型设置状态失败|Miuin Runtime|已安装的 Miuin Runtime|未安装 Miuin Runtime|连接 Miuin Runtime|与 Miuin Runtime|离线 Linux|Linux |应用未处于前台活跃状态|上一条 Linux 命令|已有 Linux 命令|无法显示原生审批弹窗|用户已拒绝执行该 Linux 命令|已取消|无法启动 Linux 后台执行任务)/;
const SECRET_OR_RAW_RE =
  /sk-[A-Za-z0-9_-]{4,}|Bearer\s+\S|Authorization\s*[:=]|api[_-]?key\s*[:=]|https?:\/\/|\{[^{}]*\}|`/i;

function getErrorMessageField(err) {
  if (typeof err === 'string') return err;
  if (err && typeof err === 'object') {
    if (typeof err.message === 'string') return err.message;
    if (typeof err.error === 'string') return err.error;
    if (isPlainObject(err.error) && typeof err.error.message === 'string') return err.error.message;
  }
  return '';
}

/**
 * Returns a sanitized native host diagnostic only when it matches the strict Chinese
 * host message whitelist and contains no raw provider content, URLs, JSON, or secrets.
 */
function getSafeHostDiagnostic(err) {
  const raw = getErrorMessageField(err);
  if (typeof raw !== 'string') return '';
  const s = raw.trim();
  if (!s || s.length > MAX_HOST_DIAG_LENGTH) return '';
  if (/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F\u2028\u2029]/.test(s)) return '';
  if (/[\r\n]/.test(s)) return '';
  if (SECRET_OR_RAW_RE.test(s)) return '';
  if (!/[\u4e00-\u9fff]/.test(s)) return '';
  if (!SAFE_HOST_DIAG_PREFIX_RE.test(s)) return '';
  const words = s.match(/[A-Za-z][A-Za-z0-9_-]*/g) || [];
  for (let i = 0; i < words.length; i += 1) {
    if (!ALLOWED_DIAG_WORDS.has(words[i].toLowerCase())) return '';
  }
  return s;
}

function extractHttpStatus(err) {
  const candidates = [];
  if (err && typeof err === 'object') {
    candidates.push(err.status, err.statusCode, err.httpStatus, err.httpCode);
    if (typeof err.code === 'number') candidates.push(err.code);
    if (isPlainObject(err.error)) {
      candidates.push(err.error.status, err.error.statusCode, err.error.httpStatus);
    }
    if (isPlainObject(err.response)) {
      candidates.push(err.response.status, err.response.statusCode);
    }
    if (isPlainObject(err.cause)) {
      candidates.push(err.cause.status, err.cause.statusCode);
    }
    if (typeof err.code === 'string') {
      const codeMatch =
        err.code.match(/^(?:HTTP|STATUS)[_-]?(\d{3})$/i) ||
        err.code.match(/(?:^|[_-])(?:HTTP|STATUS)[_-]?(\d{3})$/i);
      if (codeMatch) candidates.push(Number(codeMatch[1]));
    }
  }
  for (let i = 0; i < candidates.length; i += 1) {
    const c = candidates[i];
    if (typeof c === 'number' && Number.isInteger(c) && c >= 100 && c <= 599) return c;
    if (typeof c === 'string' && /^\d{3}$/.test(c)) {
      const n = Number(c);
      if (n >= 100 && n <= 599) return n;
    }
  }
  const raw = getErrorMessageField(err);
  if (typeof raw === 'string') {
    const match =
      raw.match(/HTTP[\s_-]*(\d{3})/i) ||
      raw.match(/状态码[\s:：]*(\d{3})/) ||
      raw.match(/status[\s:：]*(\d{3})/i) ||
      raw.match(/error[\s:：]*([1-5]\d{2})\b/i) ||
      raw.match(/\(([1-5]\d{2})\)/) ||
      raw.match(/^\s*([1-5]\d{2})(?:\D|$)/);
    if (match) {
      const n = Number(match[1]);
      if (n >= 100 && n <= 599) return n;
    }
  }
  return null;
}

function httpStatusMessage(status) {
  if (status >= 300 && status < 400) {
    return `模型服务返回重定向（HTTP ${status}），已拒绝跟随以保护凭据。`;
  }
  if (status === 401 || status === 403) {
    return `模型服务鉴权失败（HTTP ${status}），请在设置中检查 API Key 与模型权限。`;
  }
  if (status === 404) {
    return '模型服务端点不存在（HTTP 404），请检查 Base URL 与模型名称。';
  }
  if (status === 408 || status === 504 || status === 524) {
    return `模型服务响应超时（HTTP ${status}），请稍后重试。`;
  }
  if (status === 429) {
    return '模型服务请求受限或额度不足（HTTP 429），请检查账户额度或稍后重试。';
  }
  if (status === 400 || status === 413 || status === 422) {
    return `模型请求参数无效（HTTP ${status}），请检查模型名称与设置。`;
  }
  if (status >= 500) {
    return `模型服务暂时不可用（HTTP ${status}），请稍后重试。`;
  }
  return `模型服务返回错误（HTTP ${status}），请检查模型设置后重试。`;
}

function modelBudgetMessage(budget) {
  const maxModelCalls = budget && typeof budget.maxModelCalls === 'number'
    ? budget.maxModelCalls
    : LIMITS.MAX_MODEL_CALLS_PER_TURN;
  const maxToolCalls = budget && typeof budget.maxToolCalls === 'number'
    ? budget.maxToolCalls
    : LIMITS.MAX_TOOL_CALLS_PER_TURN;
  return `本轮工具调用次数已达上限（最多 ${maxModelCalls} 次模型调用、${maxToolCalls} 次工具执行），请简化任务后重试。`;
}

function toolBudgetMessage(budget) {
  const maxToolCalls = budget && typeof budget.maxToolCalls === 'number'
    ? budget.maxToolCalls
    : LIMITS.MAX_TOOL_CALLS_PER_TURN;
  return `本轮最多执行 ${maxToolCalls} 次工具操作，已达到上限，请简化任务后重试。`;
}

function linuxUnavailableMessage() {
  return '当前环境未启用本地 Linux 命令执行能力，暂时无法运行 /linux 命令。';
}

function pythonUnavailableMessage() {
  return '当前环境未连接工具服务或 Runtime 尚未就绪，暂时无法运行 /python 命令。';
}

function filesUnavailableMessage() {
  return '当前环境未连接工具服务或 Runtime 尚未就绪，暂时无法查看工作区文件。';
}

function toolServiceUnavailableMessage() {
  return '当前未连接到工具服务或 Runtime 尚未就绪，暂时无法使用工作区工具。';
}

function askUnavailableMessage() {
  return '当前未连接到 Android 宿主环境，无法向用户提问。';
}

function safUnavailableMessage() {
  return '当前未连接到 Android 宿主环境，无法打开系统文件选择器。';
}

function webUnavailableMessage() {
  return '当前未连接到工具服务，暂时无法使用联网工具。';
}

function duplicateLinuxMessage() {
  return '同一轮对话中不允许重复执行相同的 Linux 命令，已拒绝重复请求。';
}

function duplicateActionMessage() {
  return '同一轮对话中不允许重复执行相同的操作，已拒绝重复请求。';
}

function getSafeToolDiagnostic(err) {
  const raw = err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText
    ? err.safeText
    : getErrorMessageField(err);
  if (typeof raw !== 'string') return '';
  const s = raw.trim();
  if (!s || s.length > MAX_HOST_DIAG_LENGTH) return '';
  if (/[\u0000-\u001F\u007F\u2028\u2029]/.test(s)) return '';
  if (SECRET_OR_RAW_RE.test(s)) return '';
  const tokens = s.match(/[A-Za-z][A-Za-z0-9_-]*/g) || [];
  for (const token of tokens) {
    if (token.length > 32) return '';
    if (token.length >= 8 && (/[0-9]/.test(token) || /^[A-Z_-]+$/.test(token))) return '';
    if (token.length >= 12 && token.split('_').length >= 3) return '';
  }
  if (!/[\u4e00-\u9fff]/.test(s)) return '';
  return s;
}

/**
 * Classifies a rejected tool client call into terminal (cancel/deny/timeout/host/policy)
 * or recoverable (validation/file errors the model may correct within budgets).
 */
function classifyToolClientFailure(err) {
  const code = err && typeof err === 'object' && typeof err.code === 'string'
    ? err.code.toUpperCase()
    : '';
  const rawMsg = err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText
    ? err.safeText
    : getErrorMessageField(err);
  const safe = getSafeToolDiagnostic(err);
  if (
    (err && err.cancelled === true) ||
    code === 'CANCELLED' ||
    code === 'CANCELED' ||
    code === 'ABORTED' ||
    /取消|已停止|cancel|abort/i.test(rawMsg)
  ) {
    return { terminal: true, code: 'CANCELLED', text: '本次工具操作已取消，可以重新发送。' };
  }
  if (
    code === 'DENIED' ||
    code === 'USER_DENIED' ||
    code === 'PERMISSION_DENIED' ||
    /拒绝|未批准|不同意|denied|declined|reject/i.test(rawMsg)
  ) {
    return {
      terminal: true,
      code: 'DENIED',
      text: safe && /拒绝|未批准/.test(safe) ? safe : '你已拒绝本次工具操作，未执行任何操作。'
    };
  }
  if (/未处于前台|前台活跃状态/.test(rawMsg)) {
    return {
      terminal: true,
      code: 'FOREGROUND',
      text: '应用当前不在前台，已拒绝本次工具操作，未运行任何操作。'
    };
  }
  if (code === 'TIMEOUT' || /超时|timeout|timed out/i.test(rawMsg)) {
    return { terminal: true, code: 'TIMEOUT', text: '工具执行超时，已终止，请重试。' };
  }
  if (
    code === 'HOST_UNAVAILABLE' ||
    code === 'UNAVAILABLE' ||
    code === 'RUNTIME_UNAVAILABLE' ||
    /宿主|未连接|未安装|尚未就绪|升级|协议版本|进程已退出|工具服务|Runtime /i.test(rawMsg)
  ) {
    return {
      terminal: true,
      code: 'HOST_UNAVAILABLE',
      text: safe || toolServiceUnavailableMessage()
    };
  }
  if (code === 'BUSY' || /正在运行|busy|already running/i.test(rawMsg)) {
    return {
      terminal: true,
      code: 'BUSY',
      text: '当前已有工具操作正在运行，请等待完成或先取消后再试。'
    };
  }
  if (
    code === 'POLICY_DENIED' ||
    code === 'MODE_DENIED' ||
    code === 'READONLY' ||
    code === 'DISABLED' ||
    code === 'WEB_DISABLED' ||
    /只读|已禁用|禁用模式|不允许|权限|禁止|阻止|blocked/i.test(rawMsg) ||
    /联网.*(?:未开启|已关闭|禁用)/.test(rawMsg)
  ) {
    return {
      terminal: true,
      code: 'POLICY',
      text: safe || '当前工具策略不允许该操作，已拒绝本次工具操作。'
    };
  }
  return {
    terminal: false,
    code: code || 'TOOL_FAILED',
    text: safe || '工具操作未完成，请稍后重试。'
  };
}

function classifyModelFailure(err, budget) {
  if (err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText) {
    return err.safeText;
  }
  const code = err && typeof err === 'object' && typeof err.code === 'string'
    ? err.code.toUpperCase()
    : '';
  const rawMsg = getErrorMessageField(err);
  const status = extractHttpStatus(err);
  const hostDiag = getSafeHostDiagnostic(err);
  if (hostDiag && (status === null || hostDiag.includes(String(status)))) {
    return hostDiag;
  }

  if (
    (err && err.cancelled === true) ||
    code === 'CANCELLED' ||
    code === 'CANCELED' ||
    code === 'ABORTED' ||
    code === 'ABORT_ERR' ||
    /取消|cancel|abort/i.test(rawMsg)
  ) {
    return '已取消本次模型请求，可以重新发送。';
  }
  if (status !== null) {
    return httpStatusMessage(status);
  }
  if (
    code === 'MODEL_CALL_LIMIT' ||
    code === 'TOOL_BUDGET_EXCEEDED' ||
    code === 'BUDGET_EXCEEDED' ||
    code === 'LIMIT_EXCEEDED'
  ) {
    return modelBudgetMessage(budget);
  }
  if (
    code === 'INVALID_RESPONSE' ||
    code === 'INVALID_TOOL_BATCH' ||
    code === 'BATCH_LIMIT_EXCEEDED' ||
    code === 'DUPLICATE_TOOL_CALL_ID' ||
    code === 'PROTOCOL_ERROR' ||
    code === 'INVALID_PROTOCOL' ||
    code === 'MODEL_PROTOCOL_ERROR'
  ) {
    return '模型返回了无效的响应或工具调用格式，请重试或检查模型设置。';
  }
  if (code === 'MODEL_REQUEST_TOO_LARGE' || /256\s*KiB/i.test(rawMsg)) {
    return '模型请求内容无效或超过 256 KiB 限制，请精简对话后重试。';
  }
  if (code === 'INVALID_MODEL_REQUEST') {
    return '模型请求内容或消息格式无效，请重试。';
  }
  if (
    code === 'TIMEOUT' ||
    code === 'ETIMEDOUT' ||
    code === 'ESOCKETTIMEDOUT' ||
    code === 'ECONNABORTED' ||
    /超时|timeout|timed out/i.test(rawMsg)
  ) {
    return '模型服务响应超时，请稍后重试。';
  }
  if (
    code === 'CERT_HAS_EXPIRED' ||
    code === 'UNABLE_TO_VERIFY_LEAF_SIGNATURE' ||
    code === 'DEPTH_ZERO_SELF_SIGNED_CERT' ||
    code === 'ERR_TLS_CERT_ALTNAME_INVALID' ||
    /TLS|SSL|certificate|证书|握手/i.test(rawMsg)
  ) {
    return '模型服务 TLS 校验失败，请检查证书与服务地址。';
  }
  if (
    code === 'UNAUTHORIZED' ||
    code === 'FORBIDDEN' ||
    code === 'UNAUTHENTICATED' ||
    code === 'PERMISSION_DENIED' ||
    code === 'INVALID_API_KEY' ||
    /鉴权|认证|API Key|unauthorized|forbidden|权限|invalid api key|authentication|auth failed|bad credentials/i.test(rawMsg)
  ) {
    return '模型服务鉴权失败，请在设置中检查 API Key 与模型权限。';
  }
  if (
    code === 'INSUFFICIENT_QUOTA' ||
    code === 'QUOTA_EXCEEDED' ||
    code === 'RATE_LIMIT' ||
    code === 'RATE_LIMITED' ||
    /额度|配额|余额|quota|rate limit|too many requests|限流/i.test(rawMsg)
  ) {
    return '模型服务额度不足或请求过于频繁（配额/限流），请检查账户额度或稍后重试。';
  }
  if (
    /model call limit|tool call limit|budget exceeded|工具.*(?:上限|预算)|调用.*(?:上限|次数)|次数.*上限/i.test(rawMsg)
  ) {
    return modelBudgetMessage(budget);
  }
  if (
    code === 'HOST_UNAVAILABLE' ||
    code === 'ENOTFOUND' ||
    code === 'EAI_AGAIN' ||
    code === 'ECONNREFUSED' ||
    code === 'ECONNRESET' ||
    code === 'NETWORK_ERROR' ||
    /无法连接|无法解析|主机名|网络连接|network|connection refused|socket hang up|fetch failed/i.test(rawMsg)
  ) {
    return '无法连接模型服务，请检查网络与 Base URL 或主机名。';
  }
  if (/invalid response|empty response|unexpected token|invalid json|json parse|parse error|protocol|无效的响应|响应格式|工具调用格式/i.test(rawMsg)) {
    return '模型返回了无效的响应或工具调用格式，请重试或检查模型设置。';
  }
  return '模型请求失败，请稍后重试或检查模型设置。';
}

function classifySessionOutcome(outcome, usingModel, budget) {
  const code =
    outcome && outcome.error && typeof outcome.error.code === 'string'
      ? outcome.error.code
      : '';
  if (outcome && outcome.status === STATUS.LIMIT) {
    return modelBudgetMessage(budget);
  }
  if (outcome && outcome.status === STATUS.PROTOCOL_ERROR) {
    return usingModel
      ? '模型返回了无效的响应或工具调用格式，请重试或检查模型设置。'
      : '本轮处理返回了无效的格式，请稍后重试。';
  }
  if (outcome && outcome.status === STATUS.MODEL_ERROR) {
    if (usingModel) {
      return classifyModelFailure({ code: code || 'MODEL_FAILED' }, budget);
    }
    return '本次本地处理失败，请稍后重试。';
  }
  if (code === 'MODEL_CALL_LIMIT') {
    return modelBudgetMessage(budget);
  }
  if (
    code === 'INVALID_RESPONSE' ||
    code === 'INVALID_TOOL_BATCH' ||
    code === 'BATCH_LIMIT_EXCEEDED' ||
    code === 'DUPLICATE_TOOL_CALL_ID'
  ) {
    return usingModel
      ? '模型返回了无效的响应或工具调用格式，请重试或检查模型设置。'
      : '本轮处理返回了无效的格式，请稍后重试。';
  }
  if (code === 'INVALID_INPUT') {
    return '请输入有效的消息内容。';
  }
  if (code === 'UNKNOWN_TOOL' || code === 'INVALID_TOOL_ARGS' || code === 'TOOL_REJECTED') {
    return '工具调用未通过校验或被拒绝，请调整后重试。';
  }
  if (code === 'TOOL_EXECUTION_ERROR') {
    return '工具执行失败，请稍后重试。';
  }
  if (usingModel) {
    return '模型请求失败，请稍后重试或检查模型设置。';
  }
  return '本次本地处理失败，请稍后重试。';
}

function prefixSliceByUtf8Bytes(text, maxBytes) {
  if (maxBytes <= 0) return '';
  let used = 0;
  let out = '';
  let i = 0;
  while (i < text.length) {
    const code = text.charCodeAt(i);
    let charBytes = 3;
    let step = 1;
    if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        charBytes = 4;
        step = 2;
      }
    } else if (code <= 0x7f) {
      charBytes = 1;
    } else if (code <= 0x7ff) {
      charBytes = 2;
    }
    if (used + charBytes > maxBytes) break;
    used += charBytes;
    out += text.slice(i, i + step);
    i += step;
  }
  return out;
}

function sanitizeHistoryText(raw) {
  if (typeof raw !== 'string') return '';
  let text = raw;
  if (text.length > LIMITS.MAX_HISTORY_TEXT_CHARS) {
    let cut = LIMITS.MAX_HISTORY_TEXT_CHARS;
    const last = text.charCodeAt(cut - 1);
    if (last >= 0xd800 && last <= 0xdbff) cut -= 1;
    text = text.slice(0, cut);
  }
  if (utf8ByteLength(text) > LIMITS.MAX_HISTORY_MESSAGE_BYTES) {
    text = prefixSliceByUtf8Bytes(text, LIMITS.MAX_HISTORY_MESSAGE_BYTES);
  }
  return text;
}

function isDeterministicHistoryPair(userText, assistantText) {
  if (typeof userText !== 'string' || typeof assistantText !== 'string') return true;
  if (parseExplicitLinuxInput(userText).matched) return true;
  if (parseExplicitPythonInput(userText).matched) return true;
  if (parseExplicitFilesInput(userText).matched) return true;
  if (/\[exit code:\s*-?\d+\]\s*$/.test(assistantText)) return true;
  if (/^Linux 命令执行/.test(assistantText.trim())) return true;
  if (/^Python 代码执行/.test(assistantText.trim())) return true;
  if (/^工作区目录 /.test(assistantText.trim())) return true;
  return false;
}

/**
 * Parses flat visible history into completed user/assistant text pairs.
 * Ignores system/tool roles, malformed entries, raw attachment fields, /linux pairs,
 * and deterministic Linux output pairs. Restores only the most recent 8 pairs within bounds.
 */
function hydrateHistoryPairs(history) {
  if (!Array.isArray(history)) return [];
  const pairs = [];
  let pendingUser = null;
  for (let i = 0; i < history.length; i += 1) {
    const entry = history[i];
    if (!isPlainObject(entry)) continue;
    const role = entry.role;
    // Never hydrate system/tool or arbitrary roles; raw file fields are ignored entirely.
    if (role !== 'user' && role !== 'assistant') continue;
    const text = sanitizeHistoryText(entry.text);
    if (!text || text.trim().length === 0) {
      if (role === 'user') pendingUser = null;
      continue;
    }
    if (role === 'user') {
      pendingUser = text;
      continue;
    }
    if (pendingUser === null) continue;
    const userText = pendingUser;
    pendingUser = null;
    if (isDeterministicHistoryPair(userText, text)) continue;
    pairs.push({ user: userText, assistant: text });
  }
  const recent = pairs.slice(-LIMITS.MAX_HISTORY_PAIRS);
  const selected = [];
  let totalBytes = 0;
  for (let i = recent.length - 1; i >= 0; i -= 1) {
    const pair = recent[i];
    const bytes = utf8ByteLength(pair.user) + utf8ByteLength(pair.assistant);
    if (totalBytes + bytes > LIMITS.MAX_HISTORY_BYTES) break;
    totalBytes += bytes;
    selected.push(pair);
  }
  selected.reverse();
  return selected;
}

function toolStartSummary(name) {
  if (name === 'request_reaction') return '准备暂存表情建议';
  if (name === 'summarize_csv') return '准备在隔离沙盒汇总 CSV 数值列';
  if (name === 'get_local_hour') return '准备读取本机小时';
  if (name === 'linux_shell') return '准备请求原生确认并执行 Linux 命令';
  if (name === 'get_datetime') return '准备读取本机日期时间';
  if (name === 'calculator') return '准备计算表达式';
  if (name === 'execute_javascript') return '准备在隔离沙盒执行脚本';
  if (name === 'todo_list') return '准备读取或更新待办事项';
  if (name === 'ask_user') return '准备向你提问';
  if (name === 'list_directory') return '准备读取工作区目录';
  if (name === 'read_file') return '准备读取工作区文件';
  if (name === 'file_info') return '准备读取文件信息';
  if (name === 'search_files') return '准备搜索工作区文件';
  if (name === 'grep') return '准备搜索工作区文件内容';
  if (name === 'write_file') return '准备请求确认并写入文件';
  if (name === 'edit_file') return '准备请求确认并编辑文件';
  if (name === 'move_file') return '准备请求确认并移动文件';
  if (name === 'delete_file') return '准备请求确认并删除文件';
  if (name === 'execute_python') return '准备请求确认并执行 Python 代码';
  if (name === 'get_environment') return '准备读取工作区环境';
  if (name === 'import_file') return '准备通过系统选择器导入文件';
  if (name === 'export_file') return '准备通过系统选择器导出文件';
  if (name === 'web_search') return '准备联网搜索公开网页';
  if (name === 'web_fetch') return '准备读取指定网页正文';
  if (name === 'download_file') return '准备请求确认并下载文件到工作区';
  return '准备执行工具';
}

function toolEndSummary(name, ok) {
  if (name === 'request_reaction') return ok ? '已暂存表情建议' : '表情建议未完成';
  if (name === 'summarize_csv') return ok ? 'CSV 数值列汇总完成' : 'CSV 汇总未完成';
  if (name === 'get_local_hour') return ok ? '已读取本机小时' : '读取本机小时失败';
  if (name === 'linux_shell') return ok ? 'Linux 命令执行完成' : 'Linux 命令未完成';
  if (name === 'get_datetime') return ok ? '已读取本机日期时间' : '读取本机日期时间失败';
  if (name === 'calculator') return ok ? '表达式计算完成' : '表达式计算未完成';
  if (name === 'execute_javascript') return ok ? '脚本执行完成' : '脚本执行未完成';
  if (name === 'todo_list') return ok ? '待办事项已更新' : '待办事项未完成';
  if (name === 'ask_user') return ok ? '已收到用户回答' : '用户提问未完成';
  if (name === 'list_directory') return ok ? '已读取工作区目录' : '读取工作区目录未完成';
  if (name === 'read_file') return ok ? '已读取工作区文件' : '读取工作区文件未完成';
  if (name === 'file_info') return ok ? '已读取文件信息' : '读取文件信息未完成';
  if (name === 'search_files') return ok ? '文件搜索完成' : '文件搜索未完成';
  if (name === 'grep') return ok ? '内容搜索完成' : '内容搜索未完成';
  if (name === 'write_file') return ok ? '文件写入完成' : '文件写入未完成';
  if (name === 'edit_file') return ok ? '文件编辑完成' : '文件编辑未完成';
  if (name === 'move_file') return ok ? '文件移动完成' : '文件移动未完成';
  if (name === 'delete_file') return ok ? '文件删除完成' : '文件删除未完成';
  if (name === 'execute_python') return ok ? 'Python 代码执行完成' : 'Python 代码执行未完成';
  if (name === 'get_environment') return ok ? '已读取工作区环境' : '读取工作区环境未完成';
  if (name === 'import_file') return ok ? '文件导入完成' : '文件导入未完成';
  if (name === 'export_file') return ok ? '文件导出完成' : '文件导出未完成';
  if (name === 'web_search') return ok ? '联网搜索完成' : '联网搜索未完成';
  if (name === 'web_fetch') return ok ? '网页正文读取完成' : '网页读取未完成';
  if (name === 'download_file') return ok ? '文件下载完成' : '文件下载未完成';
  return ok ? '工具执行完成' : '工具执行未完成';
}

const TOOL_CLIENT_NAMES = Object.freeze([
  'list_directory',
  'read_file',
  'file_info',
  'search_files',
  'grep',
  'write_file',
  'edit_file',
  'move_file',
  'delete_file',
  'execute_python',
  'linux_shell',
  'get_environment',
  'ask_user',
  'import_file',
  'export_file',
  'web_search',
  'web_fetch',
  'download_file'
]);
const TOOL_CLIENT_REQUIRED = new Set(TOOL_CLIENT_NAMES);
const EXECUTION_TOOL_NAMES = new Set([...TOOL_CLIENT_NAMES, 'execute_javascript']);
const SIDE_EFFECT_TOOL_NAMES = new Set([
  'write_file',
  'edit_file',
  'move_file',
  'delete_file',
  'execute_python',
  'linux_shell',
  'execute_javascript',
  'download_file'
]);

function stableStringify(value) {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return '[' + value.map((item) => stableStringify(item)).join(',') + ']';
  }
  const keys = Object.keys(value).sort();
  return '{' + keys.map((key) => JSON.stringify(key) + ':' + stableStringify(value[key])).join(',') + '}';
}

function actionSignature(name, args) {
  let serialized;
  try {
    serialized = stableStringify(args);
  } catch (_) {
    serialized = '';
  }
  return `${name}:${serialized}`;
}

function toolEndDetails(ctx) {
  const name = ctx.name;
  const args = isPlainObject(ctx.args) ? ctx.args : {};
  const result = isPlainObject(ctx.result) ? ctx.result : {};
  const ok = Boolean(ctx.ok);
  if (name === 'linux_shell' || name === 'execute_python') {
    if (ok && typeof result.exitCode === 'number') return `退出码 ${result.exitCode}`;
    return ok ? '执行完成' : '执行未完成';
  }
  if (name === 'execute_javascript') {
    return ok ? '已返回脚本结果' : '脚本未完成';
  }
  if (name === 'calculator') {
    return ok ? '已求值' : '计算未完成';
  }
  if (name === 'get_datetime' || name === 'get_local_hour') {
    return ok ? '已读取本机时间' : '读取时间失败';
  }
  if (name === 'list_directory') {
    const count = Array.isArray(result.entries) ? result.entries.length : 0;
    const pathText = typeof args.path === 'string' && args.path ? sanitizeDetailText(args.path).slice(0, 80) : '/workspace';
    return ok ? `目录 ${pathText}，共 ${count} 项` : `目录 ${pathText}`;
  }
  if (name === 'read_file' || name === 'file_info' || name === 'write_file' || name === 'edit_file' || name === 'delete_file' || name === 'export_file') {
    const pathText = typeof args.path === 'string' ? sanitizeDetailText(args.path).slice(0, 100) : '';
    return pathText ? `路径 ${pathText}` : '';
  }
  if (name === 'move_file') {
    const from = typeof args.path === 'string' ? sanitizeDetailText(args.path).slice(0, 80) : '';
    const to = typeof args.to === 'string' ? sanitizeDetailText(args.to).slice(0, 80) : '';
    return from || to ? `路径 ${from} → ${to}` : '';
  }
  if (name === 'search_files' || name === 'grep') {
    const count = Array.isArray(result.matches) ? result.matches.length : 0;
    return ok ? `找到 ${count} 项` : '搜索未完成';
  }
  if (name === 'todo_list') {
    const count = Array.isArray(result.items) ? result.items.length : 0;
    return `共 ${count} 项待办`;
  }
  if (name === 'ask_user') {
    return ok ? '已收到回答' : '等待用户回答未完成';
  }
  if (name === 'get_environment') {
    return ok ? '已读取环境信息' : '读取环境未完成';
  }
  if (name === 'import_file') {
    if (ok && typeof result.size === 'number') return `已导入 ${result.size} 字节`;
    return ok ? '已导入文件' : '导入未完成';
  }
  if (name === 'web_search') {
    const count = Array.isArray(result.results) ? result.results.length : 0;
    return ok ? `找到 ${count} 条网页结果` : '联网搜索未完成';
  }
  if (name === 'web_fetch') {
    let hostLabel = '';
    if (typeof result.url === 'string') {
      try {
        hostLabel = sanitizeDetailText(new URL(result.url).hostname).slice(0, 80);
      } catch (_) {
        hostLabel = '';
      }
    }
    if (!ok) return '网页读取未完成';
    const trunc = result.truncated === true ? '（已截断）' : '';
    return hostLabel ? `已读取 ${hostLabel}${trunc}` : `已读取网页正文${trunc}`;
  }
  if (name === 'download_file') {
    const pathText = typeof result.path === 'string' && result.path
      ? sanitizeDetailText(result.path).slice(0, 80)
      : (typeof args.path === 'string' ? sanitizeDetailText(args.path).slice(0, 80) : '');
    const sizeText = ok && typeof result.size === 'number' ? `（${result.size} 字节）` : '';
    if (pathText) return `路径 ${pathText}${sizeText}`;
    return ok ? '文件下载完成' : '文件下载未完成';
  }
  return '';
}

function nowMs() {
  if (typeof performance !== 'undefined' && performance && typeof performance.now === 'function') {
    return performance.now();
  }
  return Date.now();
}

/**
 * Creates an offline Miuin agent backed by miuin-harness `createSession`.
 *
 * @param {object} options
 * @param {(code: string, input: unknown) => Promise<unknown>} options.run
 * @param {(command: string) => Promise<string>} [options.linux] Optional Linux command runner
 * @param {(request: { messages: Array<object>, tools: Array<object> }) => Promise<object>} [options.model] Optional model adapter
 * @param {Array<{ role: 'user'|'assistant', text: string }>} [options.history] Optional flat visible prior completed pairs
 * @param {() => number} [options.getHour] Optional deterministic clock for tests
 * @param {(event: { phase: 'start'|'end', id: string, name: string, ok?: boolean, elapsedMs?: number, summary?: string }) => void} [options.onTool] Optional safe tool activity observer
 * @returns {{ send: (text: string, file?: null | { name: string, text: string }) => Promise<object>, reset: () => boolean }}
 */
export function createAgent(options) {
  if (!isPlainObject(options) || typeof options.run !== 'function') {
    throw new TypeError('createAgent requires an options object with a "run" function');
  }
  if (options.linux !== undefined && options.linux !== null && typeof options.linux !== 'function') {
    throw new TypeError('"linux" must be a function when provided');
  }
  if (options.getHour !== undefined && typeof options.getHour !== 'function') {
    throw new TypeError('"getHour" must be a function when provided');
  }
  if (options.onTool !== undefined && typeof options.onTool !== 'function') {
    throw new TypeError('"onTool" must be a function when provided');
  }
  if (options.model !== undefined && options.model !== null && typeof options.model !== 'function') {
    throw new TypeError('"model" must be a function when provided');
  }
  if (options.history !== undefined && options.history !== null && !Array.isArray(options.history)) {
    throw new TypeError('"history" must be an array when provided');
  }
  if (
    options.toolClient !== undefined &&
    options.toolClient !== null &&
    (typeof options.toolClient !== 'object' || typeof options.toolClient.call !== 'function')
  ) {
    throw new TypeError('"toolClient" must be an object with a "call" function when provided');
  }
  if (options.getNow !== undefined && typeof options.getNow !== 'function') {
    throw new TypeError('"getNow" must be a function when provided');
  }
  if (
    options.preferences !== undefined &&
    options.preferences !== null &&
    !isPlainObject(options.preferences)
  ) {
    throw new TypeError('"preferences" must be a plain object when provided');
  }
  if (options.runtimeReady !== undefined && typeof options.runtimeReady !== 'boolean') {
    throw new TypeError('"runtimeReady" must be a boolean when provided');
  }
  if (options.webEnabled !== undefined && typeof options.webEnabled !== 'boolean') {
    throw new TypeError('"webEnabled" must be a boolean when provided');
  }
  if (options.onSources !== undefined && typeof options.onSources !== 'function') {
    throw new TypeError('"onSources" must be a function when provided');
  }
  const configuredMaxModelCalls = validateBudgetOption(options.maxModelCalls, 'maxModelCalls');
  const configuredMaxToolCalls = validateBudgetOption(
    options.maxToolCalls !== undefined ? options.maxToolCalls : options.maxExecutionCalls,
    'maxToolCalls'
  );

  const runSandbox = options.run;
  const linuxRunner = typeof options.linux === 'function' ? options.linux : null;
  const toolClient =
    options.toolClient &&
    typeof options.toolClient === 'object' &&
    typeof options.toolClient.call === 'function'
      ? options.toolClient
      : null;
  const getHour = options.getHour ?? (() => new Date().getHours());
  const getNow = options.getNow ?? (() => new Date());
  const onTool = options.onTool;
  const onSources = options.onSources;
  const hasCustomPreferences = isPlainObject(options.preferences);
  const agentPreferences = normalizePreferences(options.preferences);
  const hasExplicitRuntimeReady = typeof options.runtimeReady === 'boolean';
  let effectiveRuntimeReady = hasExplicitRuntimeReady ? options.runtimeReady : false;
  const nativeWeb = options.nativeWeb === true;
  const webEnabled = !nativeWeb && options.webEnabled === true;
  const usingInjectedModel = typeof options.model === 'function';
  const modelAdapter = usingInjectedModel ? options.model : offlineMockModel;
  const budgetOptions = {
    maxModelCalls: configuredMaxModelCalls,
    maxToolCalls: configuredMaxToolCalls
  };

  // Ephemeral single-turn state; never persisted and always cleared in finally.
  let turn = null;
  let explicitCommandSeq = 0;
  let localTodos = [];
  const modelHistory = [];
  const indexedHistory = [];
  let nextHistoryIndex = 0;
  const toolTimers = new Map();

  function hasToolClient() {
    return toolClient !== null && typeof toolClient.call === 'function';
  }

  function sanitizeSourceTitle(rawTitle, url) {
    const cleaned = sanitizeDetailText(typeof rawTitle === 'string' ? rawTitle : '');
    if (cleaned.length > 0) return cleaned;
    try {
      const host = new URL(url).hostname;
      if (host) return host;
    } catch (_) {
      // Fallback to validated url string below.
    }
    return url.slice(0, 160);
  }

  function recordValidatedSources(entries) {
    if (!turn || !Array.isArray(entries) || entries.length === 0) return;
    let changed = false;
    for (let i = 0; i < entries.length; i += 1) {
      const entry = entries[i];
      if (!isPlainObject(entry)) continue;
      const urlCheck = validateWebUrl(entry.url);
      if (!urlCheck.ok) continue;
      const url = urlCheck.url;
      const rawTitle = sanitizeDetailText(typeof entry.title === 'string' ? entry.title : '');
      const title = sanitizeSourceTitle(rawTitle, url);
      const existing = turn.sources.find((s) => s.url === url);
      if (existing) {
        if (rawTitle && existing.title !== rawTitle) {
          existing.title = rawTitle;
          changed = true;
        }
        continue;
      }
      if (turn.sources.length >= 32) break;
      turn.sources.push({ url, title });
      changed = true;
    }
    if (changed && turn.sources.length > 0 && typeof onSources === 'function') {
      try {
        onSources(deepClone(turn.sources));
      } catch (_) {
        // Source observers must never break agent execution.
      }
    }
  }

  function emitToolEvent(event) {
    if (typeof onTool !== 'function') return;
    const safe = {
      phase: event.phase,
      id: event.id,
      name: event.name,
      summary: event.summary
    };
    if (event.phase === 'end') {
      safe.ok = Boolean(event.ok);
      safe.elapsedMs = typeof event.elapsedMs === 'number' && event.elapsedMs >= 0
        ? Math.round(event.elapsedMs)
        : 0;
      if (typeof event.details === 'string' && event.details.trim().length > 0) {
        safe.details = sanitizeDetailText(event.details).slice(0, 160);
      }
    }
    try {
      onTool(safe);
    } catch (_) {
      // Tool observers must never break agent execution.
    }
  }

  function emitDeniedTool(ctx, summary) {
    emitToolEvent({
      phase: 'start',
      id: ctx.id,
      name: ctx.name,
      summary: toolStartSummary(ctx.name)
    });
    emitToolEvent({
      phase: 'end',
      id: ctx.id,
      name: ctx.name,
      ok: false,
      elapsedMs: 0,
      summary: summary || toolEndSummary(ctx.name, false)
    });
  }

  function startToolTimer(ctx) {
    toolTimers.set(ctx.id, nowMs());
  }

  function finishToolTimer(id) {
    const startedAt = toolTimers.get(id);
    toolTimers.delete(id);
    if (typeof startedAt !== 'number') return 0;
    const elapsed = nowMs() - startedAt;
    return elapsed > 0 ? Math.round(elapsed) : 0;
  }

  function trimModelHistory() {
    const maxMessages = LIMITS.MAX_HISTORY_PAIRS * 2;
    while (modelHistory.length > maxMessages) {
      modelHistory.splice(0, modelHistory.length - maxMessages);
    }
    let totalBytes = 0;
    for (let i = 0; i < modelHistory.length; i += 1) {
      totalBytes += utf8ByteLength(modelHistory[i].content);
    }
    while (modelHistory.length > 2 && totalBytes > LIMITS.MAX_HISTORY_BYTES) {
      const removed = modelHistory.splice(0, 2);
      totalBytes -= utf8ByteLength(removed[0].content) + utf8ByteLength(removed[1].content);
    }
  }

  function appendModelPair(userText, assistantText) {
    const user = sanitizeHistoryText(userText);
    const assistant = sanitizeHistoryText(assistantText);
    if (!user || user.trim().length === 0) return;
    if (!assistant || assistant.trim().length === 0) return;
    modelHistory.push({ role: 'user', content: user });
    modelHistory.push({ role: 'assistant', content: assistant });
    trimModelHistory();
    if (hasCustomPreferences) {
      indexedHistory.push({ index: nextHistoryIndex, role: 'user', text: user });
      nextHistoryIndex += 1;
      indexedHistory.push({ index: nextHistoryIndex, role: 'assistant', text: assistant });
      nextHistoryIndex += 1;
    }
  }

  function currentSystemPrompt() {
    return buildSystemPrompt(hasCustomPreferences ? agentPreferences : null, {
      runtimeReady: effectiveRuntimeReady,
      webEnabled, nativeWeb
    });
  }

  function buildModelMessages(rawMessages) {
    let lastUserIndex = -1;
    if (Array.isArray(rawMessages)) {
      for (let i = rawMessages.length - 1; i >= 0; i -= 1) {
        if (rawMessages[i] && rawMessages[i].role === 'user') {
          lastUserIndex = i;
          break;
        }
      }
    }
    const currentTurn =
      lastUserIndex >= 0 && Array.isArray(rawMessages)
        ? rawMessages.slice(lastUserIndex).map((m) => deepClone(m))
        : [];

    if (hasCustomPreferences) {
      const built = buildContextMessages(indexedHistory, agentPreferences, {
        runtimeReady: effectiveRuntimeReady,
        webEnabled, nativeWeb,
        currentTurn,
        maxMessages: LIMITS.MAX_MODEL_MESSAGES,
        maxHistoryBytes: LIMITS.MAX_HISTORY_BYTES
      });
      return built.messages;
    }

    const out = [{ role: 'system', content: currentSystemPrompt() }];
    // Prior completed turns are projected to visible user/assistant text only.
    // No system/tool roles, tool calls, tool output, /linux output, deterministic
    // actions, or raw file contents are ever replayed into model history.
    for (let i = 0; i < modelHistory.length; i += 1) {
      out.push({ role: modelHistory[i].role, content: modelHistory[i].content });
    }
    for (let i = 0; i < currentTurn.length; i += 1) {
      out.push(currentTurn[i]);
    }
    if (out.length > LIMITS.MAX_MODEL_MESSAGES) {
      // Keep leading system/history plus the current user turn, dropping oldest
      // complete current-turn assistant+tool groups so tool-call pairing stays valid.
      let currentUserIndex = -1;
      for (let i = out.length - 1; i >= 0; i -= 1) {
        if (out[i] && out[i].role === 'user') {
          currentUserIndex = i;
          break;
        }
      }
      if (currentUserIndex >= 0) {
        const head = out.slice(0, currentUserIndex + 1);
        const tail = out.slice(currentUserIndex + 1);
        const groups = [];
        let i = 0;
        while (i < tail.length) {
          const message = tail[i];
          if (message && message.role === 'assistant') {
            const group = [message];
            i += 1;
            while (i < tail.length && tail[i] && tail[i].role !== 'assistant' && tail[i].role !== 'user') {
              group.push(tail[i]);
              i += 1;
            }
            groups.push(group);
          } else {
            groups.push([message]);
            i += 1;
          }
        }
        while (groups.length > 0 && head.length + groups.reduce((n, g) => n + g.length, 0) > LIMITS.MAX_MODEL_MESSAGES) {
          groups.shift();
        }
        const trimmed = head.slice();
        for (const group of groups) {
          for (const message of group) trimmed.push(message);
        }
        return trimmed.slice(-LIMITS.MAX_MODEL_MESSAGES);
      }
      return out.slice(0, LIMITS.MAX_MODEL_MESSAGES);
    }
    return out;
  }

  // Hydrate only sanitized visible entries. When preferences are supplied, preserve
  // original history indices so pinned/excluded/compactedCount align with session history.
  if (hasCustomPreferences && Array.isArray(options.history)) {
    nextHistoryIndex = options.history.length;
    for (let i = 0; i < options.history.length; i += 1) {
      const entry = options.history[i];
      if (!isPlainObject(entry)) continue;
      if (entry.role !== 'user' && entry.role !== 'assistant') continue;
      const rawText =
        typeof entry.text === 'string'
          ? entry.text
          : typeof entry.content === 'string'
            ? entry.content
            : '';
      const text = sanitizeHistoryText(rawText);
      if (!text || text.trim().length === 0) continue;
      indexedHistory.push({ index: i, role: entry.role, text });
    }
  } else {
    const hydratedPairs = hydrateHistoryPairs(options.history);
    for (let i = 0; i < hydratedPairs.length; i += 1) {
      appendModelPair(hydratedPairs[i].user, hydratedPairs[i].assistant);
    }
  }

  const tools = [
    {
      name: 'request_reaction',
      description: '暂存一次表情建议（微笑 smile、惊讶 surprise 或眨单眼 wink），播放由页面决定',
      parameters: {
        type: 'object',
        properties: {
          kind: { type: 'string', enum: [...REACTION_KINDS] }
        },
        required: ['kind'],
        additionalProperties: false
      },
      validate: (args) =>
        Object.keys(args).length === 1 &&
        typeof args.kind === 'string' &&
        REACTION_KINDS.includes(args.kind),
      execute: ({ kind }) => {
        if (!turn) {
          throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
        }
        if (turn.reaction) {
          return { status: 'already_staged', kind: turn.reaction };
        }
        turn.reaction = kind;
        return { status: 'staged', kind };
      }
    },
    {
      name: 'summarize_csv',
      description: '在隔离 JS 沙盒中对当前导入 CSV 或内置示例 CSV 的数值列做行数、合计、均值汇总',
      parameters: {
        type: 'object',
        properties: {
          source: { type: 'string', enum: ['file', 'sample'] }
        },
        required: ['source'],
        additionalProperties: false
      },
      validate: (args) =>
        Object.keys(args).length === 1 &&
        (args.source === 'file' || args.source === 'sample'),
      execute: async ({ source }) => {
        if (!turn) {
          throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
        }

        const target = source === 'sample' ? SAMPLE_CSV : turn.file;
        if (!target || typeof target.text !== 'string') {
          const err = makeControlledError('INVALID_FILE', '还没有导入有效的 CSV 文件，请先导入文件再试。');
          turn.failureText = err.safeText;
          throw err;
        }

        if (utf8ByteLength(target.text) > LIMITS.MAX_INPUT_BYTES) {
          const err = makeControlledError(
            'INPUT_TOO_LARGE',
            '文件内容超过 64 KiB 限制，请换一个更小的 CSV 文件再试。'
          );
          turn.failureText = err.safeText;
          throw err;
        }

        const safeName = sanitizeDisplayName(target.name);
        const sandboxInput = { name: safeName, csv: target.text };

        let serializedInput;
        try {
          serializedInput = JSON.stringify(sandboxInput);
        } catch {
          const err = makeControlledError('INVALID_FILE', '当前文件无法编码为 JSON，请检查后重试。');
          turn.failureText = err.safeText;
          throw err;
        }

        if (utf8ByteLength(serializedInput) > LIMITS.MAX_INPUT_BYTES) {
          const err = makeControlledError(
            'INPUT_TOO_LARGE',
            '输入数据超过 64 KiB 限制，请换一个更小的 CSV 文件再试。'
          );
          turn.failureText = err.safeText;
          throw err;
        }

        let rawOutput;
        try {
          rawOutput = await runSandbox(CSV_SUMMARY_SCRIPT, sandboxInput);
        } catch (err) {
          turn.failureText = classifyFailure(err);
          throw err;
        }

        let validated;
        try {
          validated = validateSandboxOutput(rawOutput);
        } catch (err) {
          turn.failureText = classifyFailure(err);
          throw err;
        }

        const compactSummary = {
          source,
          fileName: validated.fileName,
          empty: validated.empty,
          emptyReason: validated.emptyReason,
          rowCount: validated.rowCount,
          columnCount: validated.columnCount,
          skippedEmptyLines: validated.skippedEmptyLines,
          truncated: validated.truncated,
          numericColumns: validated.numericColumns
        };

        if (!validated.empty && validated.numericColumns.length > 0) {
          const artifactPayload = {
            source,
            fileName: validated.fileName,
            rowCount: validated.rowCount,
            columnCount: validated.columnCount,
            skippedEmptyLines: validated.skippedEmptyLines,
            truncated: validated.truncated,
            numericColumns: validated.numericColumns
          };
          const artifactText = JSON.stringify(artifactPayload, null, 2);
          if (utf8ByteLength(artifactText) > LIMITS.MAX_OUTPUT_BYTES) {
            const err = makeControlledError(
              'OUTPUT_TOO_LARGE',
              '汇总结果超过 64 KiB 限制，请减少列数后重试。'
            );
            turn.failureText = err.safeText;
            throw err;
          }
          turn.artifact = { name: 'summary.json', text: artifactText };
        }

        return compactSummary;
      }
    },
    {
      name: 'get_local_hour',
      description: '读取本机当前小时数（0–23）',
      parameters: {
        type: 'object',
        properties: {},
        additionalProperties: false
      },
      validate: (args) => Object.keys(args).length === 0,
      execute: () => {
        try {
          const hour = getHour();
          if (typeof hour !== 'number' || !Number.isInteger(hour) || hour < 0 || hour > 23) {
            throw makeControlledError('CLOCK_ERROR', '读取本机时间失败，请稍后重试。');
          }
          return { hour };
        } catch (err) {
          if (turn && !turn.failureText) {
            turn.failureText = classifyFailure(err);
          }
          throw err;
        }
      }
    },
    {
      name: 'linux_shell',
      description: '在离线 Runtime 的 Linux 环境中执行单条单行 Shell 命令（单行不超过 2048 字节；由原生策略审批，默认 60 秒超时，不自动重试，不重复相同命令）',
      parameters: {
        type: 'object',
        properties: {
          command: { type: 'string' }
        },
        required: ['command'],
        additionalProperties: false
      },
      validate: (args) => {
        if (Object.keys(args).length !== 1 || typeof args.command !== 'string') {
          return { ok: false, message: 'Linux 命令参数无效。' };
        }
        const check = validateLinuxCommand(args.command);
        if (!check.ok) {
          return { ok: false, message: check.message };
        }
        return true;
      },
      execute: async ({ command }) => {
        if (!turn) {
          throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
        }
        if (!hasToolClient() && !linuxRunner) {
          const err = makeControlledError('LINUX_UNAVAILABLE', linuxUnavailableMessage());
          turn.failureText = err.safeText;
          throw err;
        }

        const check = validateLinuxCommand(command);
        if (!check.ok) {
          const err = makeControlledError(check.code, check.message);
          turn.failureText = err.safeText;
          throw err;
        }

        if (turn.linuxCommands.has(check.command)) {
          const err = makeControlledError('DUPLICATE_LINUX_COMMAND', duplicateLinuxMessage());
          turn.failureText = err.safeText;
          throw err;
        }
        turn.linuxCommands.add(check.command);

        if (hasToolClient()) {
          const result = await executeClientToolForModel(
            'linux_shell',
            { command: check.command },
            normalizeExecutionResult,
            { forceTerminal: true }
          );
          return result;
        }

        let rawOutput;
        try {
          // Strict single-argument invocation; every call triggers native per-invocation
          // approval, never forwards raw files, and never retries side effects.
          rawOutput = await linuxRunner(check.command);
        } catch (err) {
          turn.failureText = classifyLinuxFailure(err);
          turn.terminal = true;
          throw err;
        }

        try {
          return parseLinuxOutput(rawOutput);
        } catch (err) {
          turn.failureText = classifyLinuxFailure(err);
          turn.terminal = true;
          throw err;
        }
      }
    },
    ...buildExtendedToolDefinitions()
  ];

  function resolvePathArg(value, allowRoot) {
    const check = validateRelativePath(value, { allowRoot });
    if (!check.ok) {
      throw makeControlledError(check.code || 'INVALID_PATH', check.message || '路径无效。');
    }
    return check.path;
  }

  function prepareClientArgs(name, args) {
    const copy = deepClone(args);
    if (name === 'list_directory' || name === 'file_info' || name === 'search_files' || name === 'grep') {
      copy.path = resolvePathArg(copy.path, true);
    } else if (
      name === 'read_file' ||
      name === 'write_file' ||
      name === 'edit_file' ||
      name === 'delete_file' ||
      name === 'export_file' ||
      name === 'download_file'
    ) {
      copy.path = resolvePathArg(copy.path, false);
    } else if (name === 'move_file') {
      copy.path = resolvePathArg(copy.path, false);
      copy.to = resolvePathArg(copy.to, false);
    }
    return copy;
  }

  function toolUnavailableFor(name) {
    if (name === 'ask_user') return askUnavailableMessage();
    if (name === 'import_file' || name === 'export_file') return safUnavailableMessage();
    if (name === 'web_search' || name === 'web_fetch' || name === 'download_file') {
      return webUnavailableMessage();
    }
    return toolServiceUnavailableMessage();
  }

  async function executeClientToolForModel(name, args, normalize, options = {}) {
    if (!turn) {
      throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
    }
    if (!hasToolClient()) {
      const message = toolUnavailableFor(name);
      const err = makeControlledError('HOST_UNAVAILABLE', message);
      if (!turn.failureText) turn.failureText = message;
      turn.terminal = true;
      throw err;
    }
    let raw;
    try {
      raw = await toolClient.call(name, args);
    } catch (err) {
      const info = classifyToolClientFailure(err);
      const terminal = Boolean(options && options.forceTerminal) || info.terminal;
      if (terminal) {
        if (!turn.failureText) turn.failureText = info.text;
        turn.terminal = true;
      }
      const wrapped = makeControlledError(info.code || 'TOOL_FAILED', info.text);
      wrapped.terminal = terminal;
      throw wrapped;
    }
    const check = validateToolResult(name, raw);
    if (!check.ok) {
      const message = '工具返回了无效的结果格式，请重试。';
      const err = makeControlledError('INVALID_TOOL_RESULT', message);
      if (!turn.failureText) turn.failureText = message;
      turn.terminal = true;
      throw err;
    }
    if (typeof normalize === 'function') {
      return normalize(check.value);
    }
    return check.value;
  }

  function buildExtendedToolDefinitions() {
    return [
      {
        name: 'get_datetime',
        ...TOOL_SCHEMAS.get_datetime,
        validate: (args) => validateToolArgs('get_datetime', args),
        execute: () => {
          try {
            const rawNow = getNow();
            const date = rawNow instanceof Date ? rawNow : new Date(rawNow);
            if (!(date instanceof Date) || Number.isNaN(date.getTime())) {
              throw makeControlledError('CLOCK_ERROR', '读取本机时间失败，请稍后重试。');
            }
            const pad = (n) => String(n).padStart(2, '0');
            return {
              iso: date.toISOString(),
              local: `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`,
              year: date.getFullYear(),
              month: date.getMonth() + 1,
              day: date.getDate(),
              hour: date.getHours(),
              minute: date.getMinutes(),
              second: date.getSeconds(),
              weekday: ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'][date.getDay()],
              timezoneOffsetMinutes: -date.getTimezoneOffset()
            };
          } catch (err) {
            if (turn && !turn.failureText) {
              turn.failureText = classifyFailure(err, turn.budget);
            }
            throw err;
          }
        }
      },
      {
        name: 'calculator',
        ...TOOL_SCHEMAS.calculator,
        validate: (args) => validateToolArgs('calculator', args),
        execute: ({ expression }) => {
          try {
            const value = evaluateExpression(expression);
            return { expression, value };
          } catch (err) {
            const message = err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText
              ? err.safeText
              : '表达式无效，请检查后重试。';
            throw makeControlledError('CALC_ERROR', message);
          }
        }
      },
      {
        name: 'execute_javascript',
        ...TOOL_SCHEMAS.execute_javascript,
        validate: (args) => validateToolArgs('execute_javascript', args),
        execute: async ({ code, input }) => {
          if (!turn) {
            throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
          }
          let raw;
          try {
            raw = await runSandbox(code, input === undefined ? null : input);
          } catch (err) {
            const codeText = err && typeof err.code === 'string' ? err.code : '';
            const msg = err && typeof err.message === 'string' ? err.message : '';
            const cancelled = Boolean(err && err.cancelled) || codeText === 'CANCELLED' || /取消|cancel|abort/i.test(msg);
            const timeoutLike = codeText === 'TIMEOUT' || /超时|timeout/i.test(msg);
            const hostLike = codeText === 'HOST_UNAVAILABLE' || /宿主|unavailable/i.test(msg);
            if (cancelled || timeoutLike || hostLike) {
              const message = cancelled
                ? '本次本地脚本执行已取消，可以重新发送。'
                : timeoutLike
                  ? '本地脚本执行超时，请检查是否存在死循环后重试。'
                  : '当前未连接到本地沙盒环境，暂时无法执行脚本。';
              if (!turn.failureText) turn.failureText = message;
              turn.terminal = true;
              throw makeControlledError('SCRIPT_TERMINAL', message);
            }
            throw makeControlledError('SCRIPT_ERROR', '脚本执行失败，请检查 ES5 语法与返回值后重试。');
          }
          let outputJson;
          try {
            outputJson = JSON.stringify(raw);
          } catch (_) {
            outputJson = undefined;
          }
          if (typeof outputJson !== 'string') {
            throw makeControlledError('INVALID_SCRIPT_OUTPUT', '脚本必须返回 JSON 兼容的值。');
          }
          if (utf8ByteLength(outputJson) > LIMITS.MAX_OUTPUT_BYTES) {
            throw makeControlledError('OUTPUT_TOO_LARGE', '脚本输出超过 64 KiB 限制，请缩小结果。');
          }
          return { result: raw };
        }
      },
      {
        name: 'todo_list',
        ...TOOL_SCHEMAS.todo_list,
        validate: (args) => validateToolArgs('todo_list', args),
        execute: async (args) => {
          if (!turn) {
            throw makeControlledError('INTERNAL_ERROR', '本次本地处理失败，请稍后重试。');
          }
          if (hasToolClient()) {
            let raw;
            try {
              raw = await toolClient.call('todo_list', deepClone(args));
            } catch (err) {
              const info = classifyToolClientFailure(err);
              if (info.terminal) {
                if (!turn.failureText) turn.failureText = info.text;
                turn.terminal = true;
              }
              throw makeControlledError(info.code || 'TOOL_FAILED', info.text);
            }
            const check = validateToolResult('todo_list', raw);
            if (!check.ok) {
              const message = '工具返回了无效的结果格式，请重试。';
              if (!turn.failureText) turn.failureText = message;
              turn.terminal = true;
              throw makeControlledError('INVALID_TOOL_RESULT', message);
            }
            return check.value;
          }
          if (!Object.prototype.hasOwnProperty.call(args, 'items') || args.items === undefined) {
            return { items: deepClone(localTodos) };
          }
          const check = validateTodoItems(args.items);
          if (!check.ok) {
            throw makeControlledError(check.code || 'INVALID_ARGS', check.message || '待办事项格式无效。');
          }
          localTodos = deepClone(check.items);
          return { items: deepClone(localTodos) };
        }
      },
      {
        name: 'ask_user',
        ...TOOL_SCHEMAS.ask_user,
        validate: (args) => validateToolArgs('ask_user', args),
        execute: (args) => executeClientToolForModel('ask_user', deepClone(args))
      },
      {
        name: 'list_directory',
        ...TOOL_SCHEMAS.list_directory,
        validate: (args) => validateToolArgs('list_directory', args),
        execute: (args) =>
          executeClientToolForModel('list_directory', prepareClientArgs('list_directory', args))
      },
      {
        name: 'read_file',
        ...TOOL_SCHEMAS.read_file,
        validate: (args) => validateToolArgs('read_file', args),
        execute: (args) => executeClientToolForModel('read_file', prepareClientArgs('read_file', args))
      },
      {
        name: 'file_info',
        ...TOOL_SCHEMAS.file_info,
        validate: (args) => validateToolArgs('file_info', args),
        execute: (args) => executeClientToolForModel('file_info', prepareClientArgs('file_info', args))
      },
      {
        name: 'search_files',
        ...TOOL_SCHEMAS.search_files,
        validate: (args) => validateToolArgs('search_files', args),
        execute: (args) =>
          executeClientToolForModel('search_files', prepareClientArgs('search_files', args))
      },
      {
        name: 'grep',
        ...TOOL_SCHEMAS.grep,
        validate: (args) => validateToolArgs('grep', args),
        execute: (args) => executeClientToolForModel('grep', prepareClientArgs('grep', args))
      },
      {
        name: 'write_file',
        ...TOOL_SCHEMAS.write_file,
        validate: (args) => validateToolArgs('write_file', args),
        execute: (args) => executeClientToolForModel('write_file', prepareClientArgs('write_file', args))
      },
      {
        name: 'edit_file',
        ...TOOL_SCHEMAS.edit_file,
        validate: (args) => validateToolArgs('edit_file', args),
        execute: (args) => executeClientToolForModel('edit_file', prepareClientArgs('edit_file', args))
      },
      {
        name: 'move_file',
        ...TOOL_SCHEMAS.move_file,
        validate: (args) => validateToolArgs('move_file', args),
        execute: (args) => executeClientToolForModel('move_file', prepareClientArgs('move_file', args))
      },
      {
        name: 'delete_file',
        ...TOOL_SCHEMAS.delete_file,
        validate: (args) => validateToolArgs('delete_file', args),
        execute: (args) => executeClientToolForModel('delete_file', prepareClientArgs('delete_file', args))
      },
      {
        name: 'execute_python',
        ...TOOL_SCHEMAS.execute_python,
        validate: (args) => validateToolArgs('execute_python', args),
        execute: (args) =>
          executeClientToolForModel('execute_python', deepClone(args), normalizeExecutionResult, {
            forceTerminal: true
          })
      },
      {
        name: 'get_environment',
        ...TOOL_SCHEMAS.get_environment,
        validate: (args) => validateToolArgs('get_environment', args),
        execute: (args) => executeClientToolForModel('get_environment', deepClone(args))
      },
      {
        name: 'import_file',
        ...TOOL_SCHEMAS.import_file,
        validate: (args) => validateToolArgs('import_file', args),
        execute: (args) => executeClientToolForModel('import_file', deepClone(args))
      },
      {
        name: 'export_file',
        ...TOOL_SCHEMAS.export_file,
        validate: (args) => validateToolArgs('export_file', args),
        execute: (args) => executeClientToolForModel('export_file', prepareClientArgs('export_file', args))
      },
      ...(webEnabled
        ? [
            {
              name: 'web_search',
              ...TOOL_SCHEMAS.web_search,
              validate: (args) => validateToolArgs('web_search', args),
              execute: async (args) => {
                const value = await executeClientToolForModel('web_search', deepClone(args));
                recordValidatedSources(
                  value.results.map((item) => ({ url: item.url, title: item.title }))
                );
                return value;
              }
            },
            {
              name: 'web_fetch',
              ...TOOL_SCHEMAS.web_fetch,
              validate: (args) => validateToolArgs('web_fetch', args),
              execute: async (args) => {
                const value = await executeClientToolForModel('web_fetch', deepClone(args));
                recordValidatedSources([{ url: value.url, title: value.title }]);
                return value;
              }
            },
            {
              name: 'download_file',
              ...TOOL_SCHEMAS.download_file,
              validate: (args) => validateToolArgs('download_file', args),
              execute: (args) =>
                executeClientToolForModel('download_file', prepareClientArgs('download_file', args))
            }
          ]
        : [])
    ];
  }

  // Explicit `/linux`, `/python` and `/files` are deterministic local paths: they never call the
  // model adapter, never enter model/session history, never forward raw files, and never retry.
  function emitExplicitEnd(id, name, ok, startedAt, details) {
    const elapsedMs = Math.max(0, Math.round(nowMs() - startedAt));
    emitToolEvent({
      phase: 'end',
      id,
      name,
      ok,
      elapsedMs,
      summary: toolEndSummary(name, ok),
      details
    });
  }

  async function runExplicitLinuxTurn(activeTurn, command) {
    explicitCommandSeq += 1;
    const id = `explicit-linux-${explicitCommandSeq}`;
    const startedAt = nowMs();
    emitToolEvent({
      phase: 'start',
      id,
      name: 'linux_shell',
      summary: toolStartSummary('linux_shell')
    });
    try {
      let parsed;
      if (hasToolClient()) {
        let raw;
        try {
          raw = await toolClient.call('linux_shell', { command });
        } catch (err) {
          const info = classifyToolClientFailure(err);
          activeTurn.failureText = info.text;
          emitExplicitEnd(id, 'linux_shell', false, startedAt, '执行未完成');
          return { status: 'error', text: activeTurn.failureText };
        }
        try {
          parsed = normalizeExecutionResult(raw);
        } catch (err) {
          activeTurn.failureText = err && err.safeText
            ? err.safeText
            : '工具返回了无效的结果格式，请重试。';
          emitExplicitEnd(id, 'linux_shell', false, startedAt, '执行未完成');
          return { status: 'error', text: activeTurn.failureText };
        }
      } else {
        const rawOutput = await linuxRunner(command);
        try {
          parsed = parseLinuxOutput(rawOutput);
        } catch (err) {
          activeTurn.failureText = classifyLinuxFailure(err);
          emitExplicitEnd(id, 'linux_shell', false, startedAt, '执行未完成');
          return { status: 'error', text: activeTurn.failureText };
        }
      }
      const details = typeof parsed.exitCode === 'number' ? `退出码 ${parsed.exitCode}` : '执行完成';
      emitExplicitEnd(id, 'linux_shell', true, startedAt, details);
      return { status: 'ok', text: formatLinuxReply(parsed) };
    } catch (err) {
      activeTurn.failureText = classifyLinuxFailure(err);
      emitExplicitEnd(id, 'linux_shell', false, startedAt, '执行未完成');
      return { status: 'error', text: activeTurn.failureText };
    }
  }

  async function runExplicitPythonTurn(activeTurn, code) {
    explicitCommandSeq += 1;
    const id = `explicit-python-${explicitCommandSeq}`;
    const startedAt = nowMs();
    emitToolEvent({
      phase: 'start',
      id,
      name: 'execute_python',
      summary: toolStartSummary('execute_python')
    });
    if (!hasToolClient()) {
      activeTurn.failureText = pythonUnavailableMessage();
      emitExplicitEnd(id, 'execute_python', false, startedAt, '工具服务不可用');
      return { status: 'error', text: activeTurn.failureText };
    }
    let raw;
    try {
      raw = await toolClient.call('execute_python', { code });
    } catch (err) {
      const info = classifyToolClientFailure(err);
      activeTurn.failureText = info.text;
      emitExplicitEnd(id, 'execute_python', false, startedAt, '执行未完成');
      return { status: 'error', text: activeTurn.failureText };
    }
    let parsed;
    try {
      parsed = normalizeExecutionResult(raw);
    } catch (err) {
      activeTurn.failureText = err && err.safeText
        ? err.safeText
        : '工具返回了无效的结果格式，请重试。';
      emitExplicitEnd(id, 'execute_python', false, startedAt, '执行未完成');
      return { status: 'error', text: activeTurn.failureText };
    }
    emitExplicitEnd(id, 'execute_python', true, startedAt, `退出码 ${parsed.exitCode}`);
    return { status: 'ok', text: formatExecutionReply('Python 代码', parsed) };
  }

  async function runExplicitFilesTurn(activeTurn, path) {
    explicitCommandSeq += 1;
    const id = `explicit-files-${explicitCommandSeq}`;
    const startedAt = nowMs();
    emitToolEvent({
      phase: 'start',
      id,
      name: 'list_directory',
      summary: toolStartSummary('list_directory')
    });
    if (!hasToolClient()) {
      activeTurn.failureText = filesUnavailableMessage();
      emitExplicitEnd(id, 'list_directory', false, startedAt, '工具服务不可用');
      return { status: 'error', text: activeTurn.failureText };
    }
    let raw;
    try {
      raw = await toolClient.call('list_directory', { path });
    } catch (err) {
      const info = classifyToolClientFailure(err);
      activeTurn.failureText = info.text;
      emitExplicitEnd(id, 'list_directory', false, startedAt, '读取目录未完成');
      return { status: 'error', text: activeTurn.failureText };
    }
    const check = validateToolResult('list_directory', raw);
    if (!check.ok) {
      activeTurn.failureText = '工具返回了无效的结果格式，请重试。';
      emitExplicitEnd(id, 'list_directory', false, startedAt, '读取目录未完成');
      return { status: 'error', text: activeTurn.failureText };
    }
    const value = check.value;
    const pathLabel = path ? sanitizeDetailText(path).slice(0, 80) : '/workspace';
    emitExplicitEnd(
      id,
      'list_directory',
      true,
      startedAt,
      `目录 ${pathLabel}，共 ${value.entries.length} 项`
    );
    return { status: 'ok', text: formatFilesReply(path, value) };
  }

  async function offlineMockModel({ messages }) {
    const users = messages.filter((m) => m.role === 'user');
    if (users.length === 0) {
      return { text: '我在呢。' };
    }
    const lastUser = users[users.length - 1];
    const input = lastUser.content;
    const lastUserIndex = messages.lastIndexOf(lastUser);
    const results = messages.slice(lastUserIndex + 1).filter((m) => m.role === 'tool');

    const name = users
      .filter((m) => !isExplicitCommandText(m.content))
      .map((m) => extractAddressName(m.content))
      .filter(Boolean)
      .at(-1);

    const csvIntent = detectCsvIntent(input);
    const asksTime = detectTimeIntent(input, csvIntent);
    const reactionKind = detectReactionKind(input);

    // Step 1: Decide tool calls before replying.
    if (results.length === 0) {
      const toolCalls = [];
      if (reactionKind) {
        toolCalls.push({ id: 'face', name: 'request_reaction', args: { kind: reactionKind } });
      }
      if (csvIntent === 'sample') {
        toolCalls.push({ id: 'csv', name: 'summarize_csv', args: { source: 'sample' } });
      } else if (csvIntent === 'file' && turn && turn.file !== null) {
        toolCalls.push({ id: 'csv', name: 'summarize_csv', args: { source: 'file' } });
      }
      if (asksTime) {
        toolCalls.push({ id: 'clock', name: 'get_local_hour', args: {} });
      }
      if (toolCalls.length > 0) {
        return { toolCalls };
      }
    }

    // Step 2: If any tool failed or was rejected, abort turn so session discards draftTurn
    // and never emits staged reaction/artifact.
    if (results.some((r) => r.isError) || (turn && turn.failureText)) {
      throw new Error('Tool execution did not complete');
    }

    const address = name ? `${name}，` : '';
    const parts = [];

    const clockResult = results.find((r) => r.toolCallId === 'clock');
    if (clockResult && isPlainObject(clockResult.content) && typeof clockResult.content.hour === 'number') {
      parts.push(`现在是 ${clockResult.content.hour} 点。`);
    }

    const csvResult = results.find((r) => r.toolCallId === 'csv');
    if (csvResult && isPlainObject(csvResult.content)) {
      parts.push(formatSummaryText(csvResult.content));
    } else if (csvIntent === 'file' && (!turn || turn.file === null)) {
      parts.push(
        '还没有导入 CSV 文件呢。先导入 CSV 文件后再发「汇总当前 CSV」，也可以直接发「用示例数据汇总」体验内置示例。'
      );
    }

    if (parts.length > 0) {
      return { text: `${address}${parts.join('')}` };
    }

    if (extractAddressName(input)) {
      return { text: `好呀，${name}。` };
    }

    if (results.length > 0) {
      return { text: `${address}看这边～` };
    }

    if (/我叫|我是谁|名字/u.test(input)) {
      return { text: name ? `你是${name}呀。` : '还不知道怎么称呼你呢。' };
    }

    const linuxHint = linuxRunner || hasToolClient()
      ? '，或发「/linux uname -m」执行显式单行 Linux 命令'
      : '';
    const toolsHint = hasToolClient()
      ? '，也可发「/files」查看工作区或「/python 代码」执行 Python'
      : '';
    return {
      text: `${address}我在呢。可以问我现在几点、让我微笑/惊讶/眨眼，或者导入 CSV 后发「汇总当前 CSV」，没文件也能发「用示例数据汇总」${linuxHint}${toolsHint}。`
    };
  }

  const session = createSession({
    system: currentSystemPrompt(),
    tools,
    maxModelCalls: LIMITS.MAX_MODEL_CALLS_PER_TURN,
    model: async (request) => {
      if (turn && turn.failureText) {
        throw makeControlledError('TURN_TERMINATED', turn.failureText);
      }
      const sanitizedRequest = {
        messages: buildModelMessages(request.messages),
        tools: request.tools
      };
      try {
        if (usingInjectedModel) {
          return await modelAdapter(sanitizedRequest);
        }
        return await offlineMockModel(sanitizedRequest);
      } catch (err) {
        if (turn && !turn.failureText) {
          if (err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText) {
            turn.failureText = err.safeText;
          } else {
            turn.failureText = usingInjectedModel
              ? classifyModelFailure(err, turn.budget)
              : classifyFailure(err, turn.budget);
          }
        }
        throw err;
      }
    },
    beforeTool: (ctx) => {
      if (!turn) {
        emitDeniedTool(ctx, '本轮已结束');
        return { allow: false, reason: 'No active turn' };
      }
      if (turn.failureText) {
        emitDeniedTool(ctx, '本轮已终止');
        return { allow: false, reason: 'Turn already failed' };
      }
      const name = ctx.name;
      const args = isPlainObject(ctx.args) ? ctx.args : {};
      if (name === 'linux_shell') {
        const command = typeof args.command === 'string' ? args.command : '';
        const check = validateLinuxCommand(command);
        if (!check.ok) {
          turn.failureText = check.message;
          emitDeniedTool(ctx, 'Linux 命令格式无效');
          return { allow: false, reason: 'Invalid Linux command blocked' };
        }
        if (!hasToolClient() && !linuxRunner) {
          turn.failureText = linuxUnavailableMessage();
          emitDeniedTool(ctx, 'Linux 环境不可用');
          return { allow: false, reason: 'Linux runner unavailable' };
        }
        if (turn.linuxCommands.has(check.command)) {
          turn.failureText = duplicateLinuxMessage();
          emitDeniedTool(ctx, '已拒绝重复的 Linux 命令');
          return { allow: false, reason: 'Duplicate Linux command blocked' };
        }
      } else if (TOOL_CLIENT_REQUIRED.has(name) && !hasToolClient()) {
        const message = toolUnavailableFor(name);
        turn.failureText = message;
        emitDeniedTool(ctx, '工具服务不可用');
        return { allow: false, reason: 'Tool service unavailable' };
      }
      if (SIDE_EFFECT_TOOL_NAMES.has(name) && name !== 'linux_shell') {
        const signature = actionSignature(name, args);
        if (turn.sideEffects.has(signature)) {
          emitDeniedTool(ctx, '已拒绝重复的操作');
          return { allow: false, reason: duplicateActionMessage() };
        }
        turn.sideEffects.add(signature);
      }
      if (EXECUTION_TOOL_NAMES.has(name)) {
        if (turn.execCalls >= turn.budget.maxToolCalls) {
          turn.failureText = toolBudgetMessage(turn.budget);
          emitDeniedTool(ctx, '已达到工具执行预算上限');
          return { allow: false, reason: 'Tool execution budget exceeded' };
        }
        turn.execCalls += 1;
      }
      startToolTimer(ctx);
      emitToolEvent({
        phase: 'start',
        id: ctx.id,
        name: ctx.name,
        summary: toolStartSummary(ctx.name)
      });
      return { allow: true };
    },
    afterTool: (ctx) => {
      const elapsedMs = finishToolTimer(ctx.id);
      emitToolEvent({
        phase: 'end',
        id: ctx.id,
        name: ctx.name,
        ok: Boolean(ctx.ok),
        elapsedMs,
        summary: toolEndSummary(ctx.name, Boolean(ctx.ok)),
        details: toolEndDetails(ctx)
      });
    }
  });

  /**
   * Sends a user message with optional current imported file.
   * @param {string} text
   * @param {null | { name: string, text: string }} [file=null]
   * @returns {Promise<{ status: 'ok', text: string, reaction?: 'wink'|'smile'|'surprise', artifact?: { name: string, text: string } } | { status: 'busy'|'error', text: string }>}
   */
  async function send(text, file = null) {
    if (turn !== null || session.isBusy()) {
      return {
        status: 'busy',
        text: '正在处理上一条消息，请稍候再试。'
      };
    }

    if (typeof text !== 'string' || text.trim().length === 0) {
      return {
        status: 'error',
        text: '请输入消息内容后再发送。'
      };
    }

    let explicit = { matched: false };
    const linuxInput = parseExplicitLinuxInput(text);
    if (linuxInput.matched) {
      explicit = { kind: 'linux', ...linuxInput };
    } else {
      const pythonInput = parseExplicitPythonInput(text);
      if (pythonInput.matched) {
        explicit = { kind: 'python', ...pythonInput };
      } else {
        const filesInput = parseExplicitFilesInput(text);
        if (filesInput.matched) {
          explicit = { kind: 'files', ...filesInput };
        }
      }
    }

    if (explicit.matched) {
      if (!explicit.ok) {
        return {
          status: 'error',
          text: explicit.message
        };
      }
      if (explicit.kind === 'linux' && !hasToolClient() && !linuxRunner) {
        return {
          status: 'error',
          text: linuxUnavailableMessage()
        };
      }
      if (explicit.kind === 'python' && !hasToolClient()) {
        return {
          status: 'error',
          text: pythonUnavailableMessage()
        };
      }
      if (explicit.kind === 'files' && !hasToolClient()) {
        return {
          status: 'error',
          text: filesUnavailableMessage()
        };
      }
    } else if (text.length > LIMITS.MAX_MESSAGE_LENGTH) {
      return {
        status: 'error',
        text: `消息内容过长（最多 ${LIMITS.MAX_MESSAGE_LENGTH} 字），请缩短后再试。`
      };
    }

    let snapshotFile = null;
    if (!explicit.matched && file !== null && file !== undefined) {
      if (!isPlainObject(file) || typeof file.name !== 'string' || typeof file.text !== 'string') {
        return {
          status: 'error',
          text: '导入的文件格式无效，请重新选择文件。'
        };
      }
      snapshotFile = {
        name: file.name,
        text: file.text
      };
    }

    if (explicit.matched) {
      const explicitBudget = resolveTurnBudget(null, budgetOptions);
      const activeTurn = {
        file: null,
        reaction: null,
        artifact: null,
        sources: [],
        failureText: null,
        terminal: false,
        linuxCommands: new Set(),
        sideEffects: new Set(),
        execCalls: 0,
        budget: explicitBudget
      };
      turn = activeTurn;
      try {
        if (explicit.kind === 'linux') {
          return await runExplicitLinuxTurn(activeTurn, explicit.command);
        }
        if (explicit.kind === 'python') {
          return await runExplicitPythonTurn(activeTurn, explicit.code);
        }
        return await runExplicitFilesTurn(activeTurn, explicit.path);
      } finally {
        if (turn === activeTurn) {
          turn = null;
        }
        toolTimers.clear();
      }
    }

    const activeTurn = {
      file: snapshotFile,
      reaction: null,
      artifact: null,
      sources: [],
      failureText: null,
      terminal: false,
      linuxCommands: new Set(),
      sideEffects: new Set(),
      execCalls: 0,
      budget: resolveTurnBudget(null, budgetOptions)
    };
    turn = activeTurn;

    try {
      let policy = null;
      if (hasToolClient() && typeof toolClient.policy === 'function') {
        try {
          policy = await toolClient.policy();
        } catch (_) {
          policy = null;
        }
      }
      if (!hasExplicitRuntimeReady && policy) {
        effectiveRuntimeReady = policy.runtimeReady === true;
      }
      const budget = resolveTurnBudget(policy, budgetOptions);
      activeTurn.budget = budget;
      const outcome = await session.send(text, { maxModelCalls: budget.maxModelCalls });

      if (outcome.status === STATUS.BUSY) {
        return {
          status: 'busy',
          text: '正在处理上一条消息，请稍候再试。'
        };
      }

      if (outcome.status !== STATUS.OK || activeTurn.failureText) {
        return {
          status: 'error',
          text: activeTurn.failureText || classifySessionOutcome(outcome, usingInjectedModel, budget)
        };
      }

      appendModelPair(text, outcome.text);

      const response = {
        status: 'ok',
        text: outcome.text
      };
      if (activeTurn.reaction) {
        response.reaction = activeTurn.reaction;
      }
      if (activeTurn.artifact) {
        response.artifact = activeTurn.artifact;
      }
      return response;
    } catch (err) {
      let failureText = activeTurn.failureText;
      if (!failureText) {
        if (err && typeof err === 'object' && typeof err.safeText === 'string' && err.safeText) {
          failureText = err.safeText;
        } else {
          failureText = usingInjectedModel
            ? classifyModelFailure(err, activeTurn.budget)
            : classifyFailure(err, activeTurn.budget);
        }
      }
      return {
        status: 'error',
        text: failureText
      };
    } finally {
      if (turn === activeTurn) {
        turn = null;
      }
      toolTimers.clear();
    }
  }

  /**
   * Synchronously resets current in-memory conversation session.
   * Returns false if a turn is currently running.
   * @returns {boolean}
   */
  function reset() {
    if (turn !== null || session.isBusy()) {
      return false;
    }
    const res = session.reset();
    if (res.status === STATUS.OK) {
      modelHistory.length = 0;
      indexedHistory.length = 0;
      nextHistoryIndex = 0;
      agentPreferences.pinned = [];
      agentPreferences.excluded = [];
      agentPreferences.summary = '';
      agentPreferences.compactedCount = 0;
      toolTimers.clear();
      return true;
    }
    return false;
  }

  return {
    send,
    reset
  };
}
