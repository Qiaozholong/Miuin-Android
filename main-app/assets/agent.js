/**
 * Miuin Android 0.9.0-preview03 — Agent Core, CSV Data Processing & Linux Shell Tool (ESM)
 *
 * Contract:
 *   createAgent({ run, linux? }) -> { send(text, file), reset() }
 *   - run(code, input): async (string, unknown) => parsed JSON value (throws on error/cancel)
 *   - linux(command): optional async (string) => string (output + final `[exit code: N]`, throws on denial/error/cancel/timeout)
 *   - file: null | { name: string, text: string }
 *   - send(text, file): async =>
 *       { status: 'ok', text, reaction?: 'wink'|'smile'|'surprise', artifact?: { name, text } }
 *       | { status: 'busy'|'error', text }
 *   - reset(): sync => boolean
 *
 * Security & Scope Guarantees:
 *   - Standard ESM with zero persistent storage and zero logging.
 *   - Default offline Mock model; an optional native-provided model adapter may be injected
 *     (credentials never enter this module; only structured messages/tools cross the bridge).
 *   - Never executes scripts directly in WebView; delegates only a fixed trusted
 *     ES5 script to the injected isolated sandbox `run(code, input)`.
 *   - Explicit `/linux <single-line command>` only; never guesses Linux execution from natural language.
 *   - Rejects empty, >2048 UTF-8 byte, control/newline, and bidi/zero-width Linux commands.
 *   - Caps Linux output at 8 KiB UTF-8 preserving tail (including `[exit code: N]`); no retry, no raw file forwarding.
 *   - Never embeds untrusted Linux output into subsequent tool calls or intent parsing.
 *   - Input data always flows through `input`, never interpolated into code.
 *   - Raw file contents are never inserted into conversation history or model messages.
 *   - Any tool or post-tool failure leaves history uncommitted and produces no reaction or artifact.
 */

import { createSession, STATUS, isPlainObject } from './core/index.js';

export const LIMITS = Object.freeze({
  MAX_CODE_BYTES: 8 * 1024,          // 8 KiB UTF-8
  MAX_INPUT_BYTES: 64 * 1024,        // 64 KiB UTF-8
  MAX_OUTPUT_BYTES: 64 * 1024,       // 64 KiB UTF-8
  MAX_MESSAGE_LENGTH: 2000,
  MAX_LINUX_COMMAND_BYTES: 2048,     // 2 KiB UTF-8
  MAX_LINUX_OUTPUT_BYTES: 8 * 1024   // 8 KiB UTF-8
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
    '嗨，我是 Miuin（离线尝鲜版）。可以问我现在几点、让我微笑/惊讶/眨眼，导入 CSV 后发「汇总当前 CSV」，没文件也能发「用示例数据汇总」，或发送「/linux uname -m」执行显式 Linux 命令。',
  placeholder: '试试说：现在几点 / 朝我眨下眼 / 汇总当前 CSV / /linux uname -m',
  sampleFileName: SAMPLE_CSV.name,
  sampleCommand: '用示例数据汇总',
  fileSummaryCommand: '汇总当前 CSV',
  linuxCommandPrefix: '/linux',
  commands: Object.freeze([
    Object.freeze({ label: '问时间', text: '现在几点？', description: '调用 get_local_hour 读取本机小时' }),
    Object.freeze({ label: '微笑', text: '笑一笑吧', description: '调用 request_reaction(smile)' }),
    Object.freeze({ label: '惊讶', text: '露出惊讶的表情', description: '调用 request_reaction(surprise)' }),
    Object.freeze({ label: '眨眼', text: '朝我眨下眼吧', description: '调用 request_reaction(wink)' }),
    Object.freeze({ label: '汇总已导入 CSV', text: '汇总当前 CSV', description: '在隔离沙盒汇总当前导入 CSV 的数值列并生成 summary.json' }),
    Object.freeze({ label: '无文件体验示例', text: '用示例数据汇总', description: '使用内置示例 CSV 在沙盒跑通数值汇总并生成 summary.json' }),
    Object.freeze({ label: 'Linux 系统架构', text: '/linux uname -m', description: '调用 linux_shell 执行显式单行 Linux 命令（需原生确认）' })
  ])
});

const SYSTEM_PROMPT =
  '你是 Miuin。用中文自然、简短地聊天，称呼仅以当前会话为准，不做持久记忆。' +
  '需要本机小时就用 get_local_hour；合适时可用 request_reaction 提议微笑 smile、惊讶 surprise 或眨单眼 wink；' +
  '汇总当前导入 CSV 或内置示例 CSV 数值列时调用 summarize_csv；' +
  '仅在用户显式发送 "/linux <单行命令>" 时调用 linux_shell，绝不从自然语言猜测执行，不把命令输出嵌入后续工具调用。不编造未执行的结果。';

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

/**
 * Pure-JS UTF-8 byte counter (handles surrogate pairs; zero runtime dependencies).
 * @param {string} str
 * @returns {number}
 */
export function utf8ByteLength(str) {
  const text = String(str);
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code <= 0x7f) {
      bytes += 1;
    } else if (code <= 0x7ff) {
      bytes += 2;
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4;
        i += 1;
      } else {
        bytes += 3;
      }
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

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

function classifyFailure(err) {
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
const LINUX_TRUNCATE_PREFIX = '...（输出已截断，仅保留尾部）\n';
const LINUX_LEADING_NOISE_RE = /^[\s\u0000-\u001F\u007F-\u009F\u00AD\u034F\u061C\u180E\u200B-\u200F\u2028-\u202E\u2060-\u2069\uFEFF\uFFF9-\uFFFB]$/;
const LINUX_CONTROL_CHAR_RE = /[\u0000-\u001F\u007F-\u009F\u2028\u2029]/;
const LINUX_BIDI_ZERO_WIDTH_RE = /[\u00AD\u034F\u061C\u180E\u200B-\u200F\u202A-\u202E\u2060-\u2069\uFEFF\uFFF9-\uFFFB]/;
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

function isLinuxCandidate(text) {
  if (typeof text !== 'string') return false;
  let i = 0;
  while (i < text.length && LINUX_LEADING_NOISE_RE.test(text.charAt(i))) {
    i += 1;
  }
  return text.slice(i, i + LINUX_PREFIX.length).toLowerCase() === LINUX_PREFIX;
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
  if (
    /Miuin Runtime|Runtime 拒绝|签名不匹配|协议版本|停止状态|重新检测|已被停用|未安装 Miuin Runtime|未连接 Miuin Runtime/i.test(
      msg
    )
  ) {
    return msg.slice(0, 300);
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

function formatLinuxReply(result) {
  const exitCode = typeof result.exitCode === 'number' ? result.exitCode : null;
  const output = typeof result.output === 'string' ? result.output : '';
  const body = typeof result.body === 'string' ? result.body : '';

  let header;
  if (exitCode === 0) {
    if (body.length === 0) {
      return 'Linux 命令执行完成（退出码 0，无输出）。\n[exit code: 0]';
    }
    header = 'Linux 命令执行完成（退出码 0）：\n';
  } else if (exitCode !== null) {
    if (body.length === 0) {
      return `Linux 命令执行结束，返回非零退出码 ${exitCode}（无输出）。\n[exit code: ${exitCode}]`;
    }
    header = `Linux 命令执行结束，返回非零退出码 ${exitCode}：\n`;
  } else {
    if (output.trim().length === 0) {
      return 'Linux 命令执行完成（无输出）。';
    }
    header = 'Linux 命令执行完成：\n';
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

/**
 * Creates an offline Miuin agent backed by miuin-harness `createSession`.
 *
 * @param {object} options
 * @param {(code: string, input: unknown) => Promise<unknown>} options.run
 * @param {(command: string) => Promise<string>} [options.linux] Optional Linux command runner
 * @param {() => number} [options.getHour] Optional deterministic clock for tests
 * @param {(event: object) => void} [options.onTool] Optional observer for tests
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

  const runSandbox = options.run;
  const linuxRunner = typeof options.linux === 'function' ? options.linux : null;
  const getHour = options.getHour ?? (() => new Date().getHours());
  const onTool = options.onTool;
  const modelAdapter = typeof options.model === 'function' ? options.model : offlineMockModel;

  // Ephemeral single-turn state; never persisted and always cleared in finally.
  let turn = null;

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
      description: '在离线 Linux 环境中执行显式单行 Shell 命令（每次需原生确认，60 秒超时，不自动重试）',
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
        if (turn.linuxExecuted) {
          const err = makeControlledError('DUPLICATE_LINUX_EXEC', '单轮对话不允许重复执行 Linux 命令。');
          turn.failureText = err.safeText;
          throw err;
        }
        if (!linuxRunner) {
          const err = makeControlledError(
            'LINUX_UNAVAILABLE',
            '当前环境未启用本地 Linux 命令执行能力，暂时无法运行 /linux 命令。'
          );
          turn.failureText = err.safeText;
          throw err;
        }

        const check = validateLinuxCommand(command);
        if (!check.ok) {
          const err = makeControlledError(check.code, check.message);
          turn.failureText = err.safeText;
          throw err;
        }

        turn.linuxExecuted = true;

        let rawOutput;
        try {
          // Strict single-argument invocation; never forward raw files or retry on failure.
          rawOutput = await linuxRunner(check.command);
        } catch (err) {
          turn.failureText = classifyLinuxFailure(err);
          throw err;
        }

        try {
          return parseLinuxOutput(rawOutput);
        } catch (err) {
          turn.failureText = classifyLinuxFailure(err);
          throw err;
        }
      }
    }
  ];

  // Deterministic explicit /linux handling shared by the offline Mock model and any injected
  // native model adapter: `/linux <command>` never depends on model behavior.
  async function tryExplicitLinuxStep(messages) {
    const users = messages.filter((m) => m.role === 'user');
    if (users.length === 0) {
      return null;
    }
    const lastUser = users[users.length - 1];
    const input = lastUser.content;
    const lastUserIndex = messages.lastIndexOf(lastUser);
    const results = messages.slice(lastUserIndex + 1).filter((m) => m.role === 'tool');
    const linuxInput = parseExplicitLinuxInput(input);
    if (!linuxInput.matched) {
      return null;
    }
    if (results.length === 0) {
      if (!linuxInput.ok) {
        if (turn) {
          turn.failureText = linuxInput.message;
        }
        throw makeControlledError(linuxInput.code, linuxInput.message);
      }
      if (!linuxRunner) {
        const msg = '当前环境未启用本地 Linux 命令执行能力，暂时无法运行 /linux 命令。';
        if (turn) {
          turn.failureText = msg;
        }
        throw makeControlledError('LINUX_UNAVAILABLE', msg);
      }
      return {
        toolCalls: [
          { id: 'linux', name: 'linux_shell', args: { command: linuxInput.command } }
        ]
      };
    }
    if (results.some((r) => r.isError) || (turn && turn.failureText)) {
      throw new Error('Linux tool execution did not complete');
    }
    const linuxResult = results.find((r) => r.toolCallId === 'linux');
    if (!linuxResult || !isPlainObject(linuxResult.content)) {
      const msg = 'Linux 执行返回了无效的结果格式，请重试。';
      if (turn) {
        turn.failureText = msg;
      }
      throw makeControlledError('INVALID_LINUX_OUTPUT', msg);
    }
    // Never parse untrusted Linux output for intents or emit subsequent tool calls.
    return { text: formatLinuxReply(linuxResult.content) };
  }

  async function offlineMockModel({ messages }) {
    const users = messages.filter((m) => m.role === 'user');
    const lastUser = users[users.length - 1];
    const input = lastUser.content;
    const lastUserIndex = messages.lastIndexOf(lastUser);
    const results = messages.slice(lastUserIndex + 1).filter((m) => m.role === 'tool');

    // Step 0: Explicit /linux command runs strictly BEFORE any fuzzy intent parsing.
    const linuxStep = await tryExplicitLinuxStep(messages);
    if (linuxStep !== null) {
      return linuxStep;
    }

    const name = users
      .filter((m) => !parseExplicitLinuxInput(m.content).matched)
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

    const linuxHint = linuxRunner ? '，或发「/linux uname -m」执行显式单行 Linux 命令' : '';
    return {
      text: `${address}我在呢。可以问我现在几点、让我微笑/惊讶/眨眼，或者导入 CSV 后发「汇总当前 CSV」，没文件也能发「用示例数据汇总」${linuxHint}。`
    };
  }

  const session = createSession({
    system: SYSTEM_PROMPT,
    tools,
    model: async (request) => {
      const linuxStep = await tryExplicitLinuxStep(request.messages);
      if (linuxStep !== null) {
        return linuxStep;
      }
      return modelAdapter(request);
    },
    beforeTool: (ctx) => {
      if (turn && turn.failureText) {
        return { allow: false, reason: 'Turn already failed' };
      }
      if (ctx.name === 'linux_shell' && turn && turn.linuxExecuted) {
        return { allow: false, reason: 'Duplicate linux_shell invocation blocked' };
      }
      return { allow: true };
    },
    afterTool: (ctx) => {
      if (onTool) {
        onTool({
          id: ctx.id,
          name: ctx.name,
          args: ctx.args,
          ok: ctx.ok
        });
      }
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

    const linuxInput = parseExplicitLinuxInput(text);
    if (linuxInput.matched) {
      if (!linuxInput.ok) {
        return {
          status: 'error',
          text: linuxInput.message
        };
      }
      if (!linuxRunner) {
        return {
          status: 'error',
          text: '当前环境未启用本地 Linux 命令执行能力，暂时无法运行 /linux 命令。'
        };
      }
    } else if (text.length > LIMITS.MAX_MESSAGE_LENGTH) {
      return {
        status: 'error',
        text: `消息内容过长（最多 ${LIMITS.MAX_MESSAGE_LENGTH} 字），请缩短后再试。`
      };
    }

    let snapshotFile = null;
    if (!linuxInput.matched && file !== null && file !== undefined) {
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

    const activeTurn = {
      file: snapshotFile,
      reaction: null,
      artifact: null,
      failureText: null,
      linuxExecuted: false
    };
    turn = activeTurn;

    try {
      const outcome = await session.send(text);

      if (outcome.status === STATUS.BUSY) {
        return {
          status: 'busy',
          text: '正在处理上一条消息，请稍候再试。'
        };
      }

      if (outcome.status !== STATUS.OK || activeTurn.failureText) {
        return {
          status: 'error',
          text: activeTurn.failureText || '本次处理未完成，请稍后重试。'
        };
      }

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
      return {
        status: 'error',
        text: activeTurn.failureText || classifyFailure(err)
      };
    } finally {
      if (turn === activeTurn) {
        turn = null;
      }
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
    return res.status === STATUS.OK;
  }

  return {
    send,
    reset
  };
}
