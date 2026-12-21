// Miuin Android 0.9.0-preview03 — Native WebView Bridge Adapter (ESM)
// Strictly delegates to window.MiuinHost. Never uses eval, logs sensitive payloads,
// persists state, or executes scripts in WebView.

export const LIMITS = Object.freeze({
  CODE_BYTES: 8 * 1024,          // 8 KiB UTF-8
  INPUT_BYTES: 64 * 1024,        // 64 KiB UTF-8
  OUTPUT_BYTES: 64 * 1024,       // 64 KiB UTF-8
  LINUX_COMMAND_BYTES: 2048,     // 2048 B UTF-8
  LINUX_OUTPUT_BYTES: 8 * 1024,  // 8 KiB UTF-8 (including [exit code: N])
  LINUX_TIMEOUT_SECONDS: 60,     // 60 s native execution timeout after approval
  MODEL_REQUEST_BYTES: 256 * 1024, // 256 KiB UTF-8 model request envelope
  MAX_ID_LENGTH: 64,
});

const ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;
// C0 controls (incl. \0, \t, \n, \r, ESC), DEL, C1 controls, Unicode line/paragraph separators
const CONTROL_CHAR_PATTERN = /[\u0000-\u001F\u007F-\u009F\u2028\u2029]/;
// Bidi overrides/isolates/marks, zero-width spaces/joiners, soft hyphen, BOM, tag chars
const BIDI_OR_ZERO_WIDTH_PATTERN =
  /[\u00AD\u034F\u061C\u115F\u1160\u17B4\u17B5\u180E\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF\uFFF9-\uFFFB\u{E0000}-\u{E007F}]/u;

const TRUNCATED_TAIL_PREFIX = '[输出已截断，仅保留尾部]\n';

const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: false });
const TOOL_SESSION_ID_PATTERN = /^[A-Za-z0-9_-]{1,96}$/;
const TOOL_NAME_PATTERN = /^[a-z][a-z0-9_]{0,63}$/;

/** @type {Map<string, { kind: 'run'|'linux'|'pick'|'save'|'status'|'model', resolve: Function, reject: Function, onEvent?: Function }>} */
const pending = new Map();
let sequence = 0;

export function utf8ByteLength(text) {
  return encoder.encode(String(text)).length;
}

export function isHostAvailable() {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  return Boolean(
    host &&
      typeof host.run === 'function' &&
      typeof host.cancel === 'function' &&
      typeof host.pick === 'function' &&
      typeof host.save === 'function'
  );
}

export function isLinuxAvailable() {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  return Boolean(
    host &&
      typeof host.linux === 'function' &&
      typeof host.cancel === 'function'
  );
}

export function isRuntimeStatusAvailable() {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  return Boolean(host && typeof host.runtimeStatus === 'function');
}

export function isModelBridgeAvailable() {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  return Boolean(host && typeof host.modelAsk === 'function');
}

export function isToolRequestAvailable() {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  return Boolean(host && typeof host.toolRequest === 'function');
}

export function isToolAvailable() {
  return isToolRequestAvailable();
}

function makeBridgeError(message, code) {
  const err = new Error(message);
  if (code) {
    err.code = code;
  }
  return err;
}

function makeCancelledError(message = '已取消本次运行。') {
  const err = makeBridgeError(message, 'CANCELLED');
  err.cancelled = true;
  return err;
}

function createRequestId(prefix, separator = '_') {
  sequence = (sequence + 1) % 1000000;
  let rand = '';
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    const bytes = new Uint8Array(6);
    crypto.getRandomValues(bytes);
    for (let i = 0; i < bytes.length; i += 1) {
      rand += bytes[i].toString(16).padStart(2, '0');
    }
  } else {
    rand = Math.floor(Math.random() * 0xffffffffffff)
      .toString(16)
      .padStart(12, '0');
  }
  const id = `${prefix}${separator}${sequence}${separator}${rand}`;
  if (!ID_PATTERN.test(id)) {
    throw makeBridgeError('内部请求编号生成失败。', 'INTERNAL_ERROR');
  }
  return id;
}

function getHostMethod(name) {
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  if (!host || typeof host[name] !== 'function') {
    const msg =
      name === 'linux'
        ? '当前未连接到支持 Linux 的 Android 宿主环境，无法执行 Linux 命令。'
        : name === 'toolRequest'
          ? '当前未连接到 Android 宿主环境，无法调用工具。'
        : '当前未连接到 Android 宿主环境，无法执行本地沙盒或文件操作。';
    throw makeBridgeError(msg, 'HOST_UNAVAILABLE');
  }
  return host;
}

/**
 * Validate a single-line Linux command against the shared bridge contract.
 * Rejects non-string, empty/whitespace-only, >2048 UTF-8 bytes, control chars
 * (including newlines/tabs), and bidi/zero-width override characters.
 * @param {string} command
 * @returns {string}
 */
export function validateLinuxCommand(command) {
  if (typeof command !== 'string') {
    throw makeBridgeError('Linux 命令必须是文本字符串。', 'INVALID_COMMAND');
  }
  if (CONTROL_CHAR_PATTERN.test(command)) {
    throw makeBridgeError('Linux 命令仅支持单行文本，不能包含换行或控制字符。', 'INVALID_COMMAND');
  }
  if (BIDI_OR_ZERO_WIDTH_PATTERN.test(command)) {
    throw makeBridgeError('Linux 命令不能包含双向文本控制符或零宽字符。', 'INVALID_COMMAND');
  }
  if (command.trim().length === 0) {
    throw makeBridgeError('Linux 命令不能为空。', 'INVALID_COMMAND');
  }
  if (utf8ByteLength(command) > LIMITS.LINUX_COMMAND_BYTES) {
    throw makeBridgeError('Linux 命令超过 2048 字节 UTF-8 限制。', 'COMMAND_TOO_LONG');
  }
  return command;
}

/**
 * Cap a UTF-8 string to at most maxBytes while preserving the tail (e.g. [exit code: N])
 * and respecting UTF-8 codepoint boundaries.
 * @param {string} text
 * @param {number} maxBytes
 * @returns {string}
 */
function capUtf8Tail(text, maxBytes) {
  const bytes = encoder.encode(text);
  if (bytes.length <= maxBytes) {
    return text;
  }
  const prefixBytes = encoder.encode(TRUNCATED_TAIL_PREFIX);
  if (maxBytes <= prefixBytes.length) {
    let start = Math.max(0, bytes.length - maxBytes);
    while (start < bytes.length && (bytes[start] & 0xc0) === 0x80) {
      start += 1;
    }
    return decoder.decode(bytes.subarray(start));
  }
  const tailBudget = maxBytes - prefixBytes.length;
  let start = bytes.length - tailBudget;
  while (start < bytes.length && (bytes[start] & 0xc0) === 0x80) {
    start += 1;
  }
  return TRUNCATED_TAIL_PREFIX + decoder.decode(bytes.subarray(start));
}

function handleHostResult(id, result) {
  if (typeof id !== 'string' || !ID_PATTERN.test(id)) {
    return;
  }
  const entry = pending.get(id);
  if (!entry) {
    return; // Ignore stale or already-cancelled callbacks.
  }
  pending.delete(id);

  if (!result || typeof result !== 'object') {
    entry.reject(new Error('宿主返回了无效的结果格式。'));
    return;
  }

  if (result.ok === true) {
    if (entry.kind === 'pick') {
      const val = result.value;
      if (!val || typeof val !== 'object' || typeof val.name !== 'string' || typeof val.text !== 'string') {
        entry.reject(new Error('宿主返回的文件内容格式无效。'));
        return;
      }
      if (utf8ByteLength(val.text) > LIMITS.INPUT_BYTES) {
        entry.reject(new Error('所选文件超过 64 KiB UTF-8 限制。'));
        return;
      }
      entry.resolve({ name: val.name, text: val.text });
      return;
    }
    if (entry.kind === 'save') {
      entry.resolve(result.value === true);
      return;
    }
    if (entry.kind === 'status') {
      if (!result.value || typeof result.value !== 'object') {
        entry.reject(new Error('宿主返回的状态格式无效。'));
        return;
      }
      entry.resolve(result.value);
      return;
    }
    if (entry.kind === 'linux') {
      if (typeof result.value !== 'string') {
        entry.reject(new Error('宿主返回的 Linux 输出格式无效。'));
        return;
      }
      entry.resolve(capUtf8Tail(result.value, LIMITS.LINUX_OUTPUT_BYTES));
      return;
    }
    if (entry.kind === 'tool') {
      const val = result.value;
      if (!val || typeof val !== 'object' || Array.isArray(val)) {
        entry.reject(new Error('宿主返回的工具结果格式无效。'));
        return;
      }
      entry.resolve(val);
      return;
    }
    entry.resolve(result.value);
    return;
  }

  const fallback =
    entry.kind === 'linux'
      ? 'Linux 命令未完成，请稍后重试。'
      : entry.kind === 'tool'
        ? '工具调用未完成，请稍后重试。'
        : '宿主操作未完成，请稍后重试。';
  const msg =
    typeof result.error === 'string' && result.error.trim().length > 0
      ? result.error.trim()
      : fallback;
  const err = new Error(msg);
  if (msg.includes('取消') || msg.includes('已停止')) {
    err.code = 'CANCELLED';
    err.cancelled = true;
  }
  entry.reject(err);
}

function installCallbackReceiver() {
  if (typeof window === 'undefined') {
    return;
  }
  window.onMiuinResult = handleHostResult;
}

installCallbackReceiver();

function handleModelEvent(id, event) {
  if (typeof id !== 'string' || !ID_PATTERN.test(id)) {
    return;
  }
  const entry = pending.get(id);
  if (!entry || entry.kind !== 'model') {
    return;
  }
  if (!event || typeof event !== 'object') {
    pending.delete(id);
    entry.reject(new Error('宿主返回了无效的模型事件。'));
    return;
  }
  if (event.type === 'delta' || event.type === 'reasoning') {
    if (typeof entry.onEvent === 'function' && typeof event.text === 'string') {
      try {
        entry.onEvent({ type: event.type, text: event.text });
      } catch (_) {
        // UI streaming errors must never break the protocol.
      }
    }
    return;
  }
  if (event.type === 'done') {
    pending.delete(id);
    const resp = event.response;
    if (!resp || typeof resp !== 'object') {
      entry.reject(new Error('模型服务返回了无效的响应格式。'));
      return;
    }
    entry.resolve(resp);
    return;
  }
  pending.delete(id);
  const msg =
    typeof event.error === 'string' && event.error.trim().length > 0
      ? event.error.trim()
      : '模型请求未完成，请稍后重试。';
  const err = new Error(msg);
  if (event.type === 'cancelled') {
    err.code = 'CANCELLED';
    err.cancelled = true;
  }
  entry.reject(err);
}

function installModelEventReceiver() {
  if (typeof window === 'undefined') {
    return;
  }
  window.onMiuinModelEvent = handleModelEvent;
}

installModelEventReceiver();

/**
 * Execute an ES5 function body inside the native isolated sandbox.
 * @param {string} code ES5 function body receiving `input` and returning a JSON-compatible value
 * @param {unknown} input JSON-serializable input value
 * @returns {Promise<unknown>} Parsed JSON result value
 */
export async function run(code, input) {
  if (typeof code !== 'string' || code.trim().length === 0) {
    throw new Error('脚本代码不能为空。');
  }
  if (utf8ByteLength(code) > LIMITS.CODE_BYTES) {
    throw new Error('脚本代码超过 8 KiB UTF-8 限制。');
  }

  let inputJson;
  try {
    inputJson = JSON.stringify(input === undefined ? null : input);
  } catch (_) {
    throw new Error('输入数据无法序列化为有效 JSON。');
  }
  if (typeof inputJson !== 'string') {
    inputJson = 'null';
  }
  if (utf8ByteLength(inputJson) > LIMITS.INPUT_BYTES) {
    throw new Error('输入 JSON 超过 64 KiB UTF-8 限制。');
  }

  const host = getHostMethod('run');
  installCallbackReceiver();
  const id = createRequestId('run');

  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'run', resolve, reject });
    try {
      host.run(id, code, inputJson);
    } catch (_) {
      pending.delete(id);
      reject(new Error('调用宿主沙盒失败，请重试。'));
    }
  });
}

/**
 * Execute a single-line Linux command through Android MiuinHost.linux(id, command).
 * Native approval is required on every invocation; never retries or persists.
 * @param {string} command Single-line shell command (<= 2048 UTF-8 bytes)
 * @returns {Promise<string>} Combined output ending with [exit code: N] (<= 8 KiB UTF-8)
 */
export async function linux(command) {
  validateLinuxCommand(command);

  const host = getHostMethod('linux');
  installCallbackReceiver();
  const id = createRequestId('linux', '-');

  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'linux', resolve, reject });
    try {
      host.linux(id, command);
    } catch (_) {
      pending.delete(id);
      reject(new Error('调用宿主 Linux 执行器失败，请重试。'));
    }
  });
}

/**
 * Pick a UTF-8 CSV/TXT/JSON file via Android SAF.
 * @returns {Promise<{ name: string, text: string }>}
 */
export async function pick() {
  const host = getHostMethod('pick');
  installCallbackReceiver();
  const id = createRequestId('pick');

  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'pick', resolve, reject });
    try {
      host.pick(id);
    } catch (_) {
      pending.delete(id);
      reject(new Error('无法打开系统文件选择器。'));
    }
  });
}

/**
 * Save/export UTF-8 text via Android SAF.
 * @param {string} name Suggested filename
 * @param {string} text Text content to export
 * @returns {Promise<boolean>}
 */
export async function save(name, text) {
  if (typeof name !== 'string' || name.trim().length === 0) {
    throw new Error('导出文件名不能为空。');
  }
  if (typeof text !== 'string') {
    throw new Error('导出内容必须是文本。');
  }
  if (utf8ByteLength(text) > LIMITS.OUTPUT_BYTES) {
    throw new Error('导出文本超过 64 KiB UTF-8 限制。');
  }

  const safeName = name.trim().replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_');
  const host = getHostMethod('save');
  installCallbackReceiver();
  const id = createRequestId('save');

  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'save', resolve, reject });
    try {
      host.save(id, safeName, text);
    } catch (_) {
      pending.delete(id);
      reject(new Error('无法打开系统文件导出面板。'));
    }
  });
}

/**
 * Cancel active sandbox run(s) and/or Linux command(s).
 * Sends MiuinHost.cancel(id) synchronously and rejects matching pending promises
 * so callers recover immediately even if the host drops the callback after termination.
 * @param {string} [targetId] Optional specific request ID; omits to cancel all active runs & Linux commands.
 * @returns {Promise<boolean>} true if at least one active request was cancelled
 */
export async function cancel(targetId) {
  const idsToCancel = [];
  if (typeof targetId === 'string' && targetId.length > 0) {
    if (ID_PATTERN.test(targetId) && pending.has(targetId)) {
      idsToCancel.push(targetId);
    }
  } else {
    for (const [id, entry] of pending.entries()) {
      if (entry.kind === 'run' || entry.kind === 'linux' || entry.kind === 'model' || entry.kind === 'tool') {
        idsToCancel.push(id);
      }
    }
  }

  if (idsToCancel.length === 0) {
    return false;
  }

  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  for (const id of idsToCancel) {
    const entry = pending.get(id);
    pending.delete(id);
    if (host && typeof host.cancel === 'function') {
      try {
        host.cancel(id);
      } catch (_) {
        // Best-effort native cancellation; still reject local promise cleanly.
      }
    }
    if (entry) {
      const msg =
        entry.kind === 'linux'
          ? '已取消本次 Linux 命令。'
          : entry.kind === 'model'
            ? '已取消本次模型请求。'
            : entry.kind === 'tool'
              ? '已取消本次工具调用。'
              : '已取消本次运行。';
      entry.reject(makeCancelledError(msg));
    }
  }
  return true;
}

export function getPendingRunCount() {
  let count = 0;
  for (const entry of pending.values()) {
    if (entry.kind === 'run') {
      count += 1;
    }
  }
  return count;
}

export function getPendingLinuxCount() {
  let count = 0;
  for (const entry of pending.values()) {
    if (entry.kind === 'linux') {
      count += 1;
    }
  }
  return count;
}

export function getPendingToolCount() {
  let count = 0;
  for (const entry of pending.values()) {
    if (entry.kind === 'tool') {
      count += 1;
    }
  }
  return count;
}

export function getPendingCount() {
  let count = 0;
  for (const entry of pending.values()) {
    if (entry.kind === 'run' || entry.kind === 'linux' || entry.kind === 'model' || entry.kind === 'tool') {
      count += 1;
    }
  }
  return count;
}

/**
 * Query the optional Miuin Runtime status from the native host.
 * @returns {Promise<object>}
 */
export async function runtimeStatus() {
  const host = getHostMethod('runtimeStatus');
  installCallbackReceiver();
  const id = createRequestId('rstat');
  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'status', resolve, reject });
    try {
      host.runtimeStatus(id);
    } catch (_) {
      pending.delete(id);
      reject(new Error('无法检测 Miuin Runtime 状态，请重试。'));
    }
  });
}

/**
 * Query native model configuration status (never returns the API key).
 * @returns {Promise<object>}
 */
export async function modelStatus() {
  const host = getHostMethod('modelStatus');
  installCallbackReceiver();
  const id = createRequestId('mstat');
  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'status', resolve, reject });
    try {
      host.modelStatus(id);
    } catch (_) {
      pending.delete(id);
      reject(new Error('无法读取模型设置状态，请重试。'));
    }
  });
}

/**
 * Open the native settings page (API key is entered only in native UI).
 */
export function openSettings() {
  const host = getHostMethod('openSettings');
  try {
    host.openSettings();
    return true;
  } catch (_) {
    throw makeBridgeError('无法打开模型设置页，请稍后重试。', 'HOST_ERROR');
  }
}

/**
 * Open the optional Miuin Runtime activation/diagnostic page if installed.
 */
export function openRuntime() {
  const host = getHostMethod('openRuntime');
  try {
    host.openRuntime();
    return true;
  } catch (_) {
    throw makeBridgeError('无法打开 Miuin Runtime，请稍后重试。', 'HOST_ERROR');
  }
}

/**
 * Invoke the native OpenAI-compatible HTTPS model client.
 * The API key stays in native code; only structured messages and tool descriptors cross.
 * @param {Array<object>} messages
 * @param {Array<object>|undefined} tools
 * @param {(event: {type: 'delta', text: string}) => void} [onEvent]
 * @returns {Promise<{text?: string, toolCalls?: Array, usage?: object}>}
 */
export async function askModel(messages, tools, onEvent, options = {}) {
  if (!Array.isArray(messages) || messages.length === 0) {
    throw makeBridgeError('模型请求消息无效。', 'INVALID_MODEL_REQUEST');
  }
  let requestJson;
  try {
    requestJson = JSON.stringify({
      messages,
      tools: Array.isArray(tools) ? tools : [],
    });
  } catch (_) {
    throw makeBridgeError('模型请求无法序列化。', 'INVALID_MODEL_REQUEST');
  }
  if (typeof requestJson !== 'string') {
    throw makeBridgeError('模型请求无法序列化。', 'INVALID_MODEL_REQUEST');
  }
  if (utf8ByteLength(requestJson) > LIMITS.MODEL_REQUEST_BYTES) {
    throw makeBridgeError('模型请求内容超过 256 KiB 限制。', 'MODEL_REQUEST_TOO_LARGE');
  }
  const method = options.summary ? 'summaryAsk' : 'modelAsk';
  const host = getHostMethod(method);
  installCallbackReceiver();
  installModelEventReceiver();
  const id = createRequestId('model', '-');
  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'model', resolve, reject, onEvent });
    try {
      host[method](id, requestJson);
    } catch (_) {
      pending.delete(id);
      reject(new Error('调用原生模型服务失败，请重试。'));
    }
  });
}

/**
 * Generates a validated `tool-` request ID (<= 64 chars, [A-Za-z0-9_-]).
 * @returns {string}
 */
export function createToolCallId() {
  return createRequestId('tool', '-');
}

/**
 * Route a named tool call to the native host: MiuinHost.toolRequest(id, sessionId, tool, argsJson).
 * Resolves with the native success JSON object value; rejects with safe errors, never retries.
 * @param {string} sessionId 1..96 chars [A-Za-z0-9_-]
 * @param {string} tool tool name
 * @param {string} argsJson JSON object string
 * @param {string} [requestId] Optional pre-generated tool- ID
 * @returns {Promise<object>}
 */
export async function toolCall(sessionId, tool, argsJson, requestId) {
  if (typeof sessionId !== 'string' || !TOOL_SESSION_ID_PATTERN.test(sessionId)) {
    throw makeBridgeError('会话编号无效。', 'INVALID_SESSION');
  }
  if (typeof tool !== 'string' || !TOOL_NAME_PATTERN.test(tool)) {
    throw makeBridgeError('工具名称无效。', 'INVALID_TOOL');
  }
  if (typeof argsJson !== 'string') {
    throw makeBridgeError('工具参数格式无效。', 'INVALID_ARGS');
  }
  const id = requestId === undefined ? createToolCallId() : requestId;
  if (typeof id !== 'string' || !ID_PATTERN.test(id) || !id.startsWith('tool-')) {
    throw makeBridgeError('内部请求编号生成失败。', 'INTERNAL_ERROR');
  }
  if (pending.has(id)) {
    throw makeBridgeError('内部请求编号重复。', 'INTERNAL_ERROR');
  }
  const host = getHostMethod('toolRequest');
  installCallbackReceiver();
  return new Promise((resolve, reject) => {
    pending.set(id, { kind: 'tool', resolve, reject });
    try {
      host.toolRequest(id, sessionId, tool, argsJson);
    } catch (_) {
      pending.delete(id);
      reject(new Error('调用宿主工具服务失败，请重试。'));
    }
  });
}

/**
 * Cancel a pending tool request by ID (synchronous).
 * @param {string} requestId
 * @returns {boolean} true if a pending tool request was cancelled
 */
export function cancelToolCall(requestId) {
  if (typeof requestId !== 'string' || !ID_PATTERN.test(requestId)) {
    return false;
  }
  const entry = pending.get(requestId);
  if (!entry || entry.kind !== 'tool') {
    return false;
  }
  pending.delete(requestId);
  const host = typeof window !== 'undefined' ? window.MiuinHost : null;
  if (host && typeof host.cancel === 'function') {
    try {
      host.cancel(requestId);
    } catch (_) {
      // Best-effort native cancellation; still reject local promise cleanly.
    }
  }
  entry.reject(makeCancelledError('已取消本次工具调用。'));
  return true;
}

export async function preferencesIO(json) {
  const save = json !== undefined;
  const method = save ? 'preferencesSave' : 'preferencesLoad';
  const host = getHostMethod(method);
  installCallbackReceiver();
  const id = createRequestId('prefs', '-');
  return new Promise((resolve, reject) => {
    pending.set(id, {kind: 'preferences', resolve, reject});
    try {
      if (save) host[method](id, json);
      else host[method](id);
    } catch {
      pending.delete(id);
      reject(new Error('无法访问助手设置。'));
    }
  });
}
