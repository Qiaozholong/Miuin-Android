// Miuin Android 0.9.0-preview04 — Local History Persistence Adapter (ESM)
//
// Contract:
//   loadHistory() => Promise<{version:1,activeId:string,sessions:Array<{id,title,updatedAt,messages}>}>
//   saveHistory(state) => Promise<void>
//
// Design & Safety Guarantees:
//   - JS-only adapter over window.MiuinHost.historyLoad(id) / historySave(id, jsonString).
//   - Native callback: window.onMiuinHistory(id, {ok:true,value:jsonString}) for load
//     (value === '' when no store), {ok:true,value:true} for save, {ok:false,error:string} on failure.
//   - Request IDs: "history-" + ASCII alphanumerics/hyphens, total length <= 64.
//   - Saves are strictly sequential and coalesced: at most one native historySave call
//     is in flight; saves requested while one is pending collapse into the latest state.
//   - Callback safety: invalid/unknown/late/duplicate callbacks are ignored, malformed
//     results reject the matching pending request with a safe Error, and callback code
//     never throws into the native bridge.
//   - No data loss from invalid reads: any host-mode load failure (native error, timeout,
//     malformed callback, corrupt JSON, invalid schema, oversized payload) rejects the
//     load and blocks saves until a later load succeeds, so an unreadable store is never
//     silently overwritten. Saves are also refused before the first successful load.
//   - Bounded state: JSON UTF-8 <= 2 MiB, <= 30 sessions, <= 100 messages per session.
//     Over-limit saves trim oldest messages/sessions (keeping the active session's newest
//     message) and reject only when the latest active content alone cannot fit.
//   - No host (or no history methods) => memory-only store, with a console warning on save.
//   - No sensitive payload logging; console.warn only for the memory-only degradation notice.

export const HISTORY_LIMITS = Object.freeze({
  MAX_JSON_BYTES: 2 * 1024 * 1024,
  MAX_SESSIONS: 30,
  MAX_MESSAGES_PER_SESSION: 100,
  MAX_ID_LENGTH: 64,
  MAX_SESSION_ID_LENGTH: 128,
  LOAD_TIMEOUT_MS: 10000,
  SAVE_TIMEOUT_MS: 15000
});

// "history-" (8 chars) + 1..56 chars of ASCII alphanumeric or hyphen => <= 64 chars.
const HISTORY_ID_PREFIX = 'history-';
const HISTORY_ID_PATTERN = /^history-[A-Za-z0-9-]{1,56}$/;
const CONTROL_CHARS_PATTERN = /[\u0000-\u001F\u007F-\u009F]/g;

const encoder = new TextEncoder();

/** @type {Map<string, {kind:'load'|'save', resolve:Function, reject:Function, timer:any}>} */
const pending = new Map();
let idSequence = 0;

let memoryState = emptyState();
let hostLoaded = false;
let writeBlocked = false;
let pendingWrite = null;
let writeLoopActive = false;

function emptyState() {
  return { version: 1, activeId: '', sessions: [] };
}

function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

function utf8ByteLength(text) {
  return encoder.encode(String(text)).length;
}

function makeHistoryError(message, code) {
  const err = new Error(message);
  if (code) {
    err.code = code;
  }
  err.safe = true;
  return err;
}

function sanitizeErrorText(raw) {
  if (typeof raw !== 'string') {
    return '';
  }
  let text = raw.replace(CONTROL_CHARS_PATTERN, ' ').replace(/\s+/g, ' ').trim();
  if (text.length > 200) {
    text = `${text.slice(0, 200)}…`;
  }
  return text;
}

function cloneState(state) {
  return {
    version: 1,
    activeId: state.activeId,
    sessions: state.sessions.map((session) => ({
      id: session.id,
      title: session.title,
      updatedAt: session.updatedAt,
      messages: session.messages.map((message) => ({
        role: message.role,
        text: message.text
      }))
    }))
  };
}

function getHistoryHost() {
  if (typeof window === 'undefined') {
    return null;
  }
  const host = window.MiuinHost;
  if (!host || (typeof host !== 'object' && typeof host !== 'function')) {
    return null;
  }
  if (typeof host.historyLoad !== 'function' || typeof host.historySave !== 'function') {
    return null;
  }
  return host;
}

function settleEntry(id, entry, error, value) {
  const existing = pending.get(id);
  if (existing !== entry) {
    return;
  }
  pending.delete(id);
  if (entry.timer !== null && entry.timer !== undefined) {
    try {
      clearTimeout(entry.timer);
    } catch (_) {
      // Ignore timer cleanup failures.
    }
    entry.timer = null;
  }
  if (error) {
    entry.reject(error);
  } else {
    entry.resolve(value);
  }
}

/**
 * Native callback receiver. Installed on window.onMiuinHistory and re-installed
 * before every native call. Must never throw into the bridge.
 */
function handleHistoryCallback(id, result) {
  try {
    if (typeof id !== 'string' || !HISTORY_ID_PATTERN.test(id)) {
      return;
    }
    const entry = pending.get(id);
    if (!entry) {
      return; // Unknown, already-settled, timed-out or duplicate callback.
    }
    if (!result || typeof result !== 'object') {
      settleEntry(
        id,
        entry,
        makeHistoryError('历史存储返回了无效的结果。', 'HISTORY_INVALID_RESPONSE')
      );
      return;
    }
    if (result.ok === true) {
      if (entry.kind === 'load') {
        if (typeof result.value !== 'string') {
          settleEntry(
            id,
            entry,
            makeHistoryError('历史存储返回了无效的历史数据。', 'HISTORY_INVALID_RESPONSE')
          );
          return;
        }
        settleEntry(id, entry, null, result.value);
        return;
      }
      if (entry.kind === 'save') {
        if (result.value !== true) {
          settleEntry(
            id,
            entry,
            makeHistoryError('历史存储返回了无效的保存结果。', 'HISTORY_INVALID_RESPONSE')
          );
          return;
        }
        settleEntry(id, entry, null, true);
        return;
      }
      settleEntry(
        id,
        entry,
        makeHistoryError('历史存储返回了无效的结果。', 'HISTORY_INVALID_RESPONSE')
      );
      return;
    }
    if (result.ok === false) {
      const detail = sanitizeErrorText(result.error);
      if (entry.kind === 'load') {
        settleEntry(
          id,
          entry,
          makeHistoryError(
            `历史记录读取失败：${detail || '请稍后重试。'}`,
            'HISTORY_LOAD_FAILED'
          )
        );
      } else {
        settleEntry(
          id,
          entry,
          makeHistoryError(
            `历史记录保存失败：${detail || '请稍后重试。'}`,
            'HISTORY_SAVE_FAILED'
          )
        );
      }
      return;
    }
    settleEntry(
      id,
      entry,
      makeHistoryError('历史存储返回了无效的结果。', 'HISTORY_INVALID_RESPONSE')
    );
  } catch (_) {
    // Callback safety: never propagate errors into native code.
  }
}

function ensureCallbackReceiver() {
  if (typeof window === 'undefined') {
    return;
  }
  window.onMiuinHistory = handleHistoryCallback;
}

function createHistoryId() {
  for (let attempt = 0; attempt < 8; attempt += 1) {
    idSequence = (idSequence + 1) % 1000000;
    let rand = '';
    try {
      if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
        const bytes = new Uint8Array(4);
        crypto.getRandomValues(bytes);
        for (let i = 0; i < bytes.length; i += 1) {
          rand += bytes[i].toString(16).padStart(2, '0');
        }
      }
    } catch (_) {
      rand = '';
    }
    if (!rand) {
      rand = Math.floor(Math.random() * 0xffffffff)
        .toString(16)
        .padStart(8, '0');
    }
    const id = `${HISTORY_ID_PREFIX}${idSequence}-${rand}`;
    if (
      HISTORY_ID_PATTERN.test(id) &&
      id.length <= HISTORY_LIMITS.MAX_ID_LENGTH &&
      !pending.has(id)
    ) {
      return id;
    }
  }
  throw makeHistoryError('无法生成历史存储请求编号。', 'HISTORY_INTERNAL');
}

function capSessions(sessions, activeId) {
  if (sessions.length <= HISTORY_LIMITS.MAX_SESSIONS) {
    return sessions;
  }
  const keep = new Set();
  const activeIndex = sessions.findIndex((session) => session.id === activeId);
  if (activeIndex !== -1) {
    keep.add(activeIndex);
  }
  const others = sessions
    .map((session, index) => ({ session, index }))
    .filter((item) => !keep.has(item.index))
    .sort((a, b) => {
      const diff = b.session.updatedAt - a.session.updatedAt;
      if (diff !== 0 && Number.isFinite(diff)) {
        return diff;
      }
      return b.index - a.index;
    });
  for (const item of others) {
    if (keep.size >= HISTORY_LIMITS.MAX_SESSIONS) {
      break;
    }
    keep.add(item.index);
  }
  return sessions
    .map((session, index) => ({ session, index }))
    .filter((item) => keep.has(item.index))
    .map((item) => item.session);
}

function capMessages(messages) {
  if (messages.length <= HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION) {
    return messages;
  }
  return messages.slice(messages.length - HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION);
}

function applyCaps(state) {
  let sessions = state.sessions.map((session) => ({
    id: session.id,
    title: session.title,
    updatedAt: session.updatedAt,
    messages: capMessages(session.messages)
  }));
  sessions = capSessions(sessions, state.activeId);
  const activeId = sessions.some((session) => session.id === state.activeId)
    ? state.activeId
    : '';
  return { version: 1, activeId, sessions };
}

function validateLoadedState(parsed) {
  if (!isPlainObject(parsed)) {
    throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
  }
  if (parsed.version !== 1) {
    throw makeHistoryError('历史记录版本不受支持。', 'HISTORY_LOAD_INVALID');
  }
  if (
    typeof parsed.activeId !== 'string' ||
    parsed.activeId.length > HISTORY_LIMITS.MAX_SESSION_ID_LENGTH
  ) {
    throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
  }
  if (!Array.isArray(parsed.sessions)) {
    throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
  }
  const sessions = [];
  for (const rawSession of parsed.sessions) {
    if (!isPlainObject(rawSession)) {
      throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
    }
    if (
      typeof rawSession.id !== 'string' ||
      rawSession.id.length === 0 ||
      rawSession.id.length > HISTORY_LIMITS.MAX_SESSION_ID_LENGTH
    ) {
      throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
    }
    if (typeof rawSession.title !== 'string') {
      throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
    }
    if (typeof rawSession.updatedAt !== 'number' || !Number.isFinite(rawSession.updatedAt)) {
      throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
    }
    if (!Array.isArray(rawSession.messages)) {
      throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
    }
    const messages = [];
    for (const rawMessage of rawSession.messages) {
      if (!isPlainObject(rawMessage)) {
        throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
      }
      if (rawMessage.role !== 'user' && rawMessage.role !== 'assistant') {
        throw makeHistoryError('历史记录包含不支持的消息角色。', 'HISTORY_LOAD_INVALID');
      }
      if (typeof rawMessage.text !== 'string') {
        throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
      }
      messages.push({ role: rawMessage.role, text: rawMessage.text });
    }
    sessions.push({
      id: rawSession.id,
      title: rawSession.title,
      updatedAt: rawSession.updatedAt,
      messages
    });
  }
  return { version: 1, activeId: parsed.activeId, sessions };
}

function parseLoadedState(raw) {
  if (typeof raw !== 'string') {
    throw makeHistoryError('历史记录数据格式无效。', 'HISTORY_LOAD_INVALID');
  }
  if (raw.length === 0) {
    return emptyState();
  }
  if (utf8ByteLength(raw) > HISTORY_LIMITS.MAX_JSON_BYTES) {
    throw makeHistoryError('历史记录数据超过 2 MiB 限制。', 'HISTORY_LOAD_INVALID');
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (_) {
    throw makeHistoryError('历史记录数据已损坏，无法解析。', 'HISTORY_LOAD_INVALID');
  }
  return applyCaps(validateLoadedState(parsed));
}

function normalizeStateForSave(state) {
  if (!isPlainObject(state)) {
    throw makeHistoryError('历史记录格式无效。', 'HISTORY_INVALID_STATE');
  }
  if (state.version !== undefined && state.version !== 1) {
    throw makeHistoryError('历史记录版本不受支持。', 'HISTORY_INVALID_STATE');
  }
  if (!Array.isArray(state.sessions)) {
    throw makeHistoryError('历史记录格式无效。', 'HISTORY_INVALID_STATE');
  }
  const activeIdRaw = typeof state.activeId === 'string' ? state.activeId : '';
  const sessions = [];
  for (const rawSession of state.sessions) {
    if (!isPlainObject(rawSession)) {
      continue;
    }
    if (
      typeof rawSession.id !== 'string' ||
      rawSession.id.length === 0 ||
      rawSession.id.length > HISTORY_LIMITS.MAX_SESSION_ID_LENGTH
    ) {
      continue;
    }
    const title = typeof rawSession.title === 'string' ? rawSession.title : '';
    const updatedAt =
      typeof rawSession.updatedAt === 'number' && Number.isFinite(rawSession.updatedAt)
        ? rawSession.updatedAt
        : 0;
    const messages = [];
    if (Array.isArray(rawSession.messages)) {
      for (const rawMessage of rawSession.messages) {
        if (!isPlainObject(rawMessage)) {
          continue;
        }
        if (rawMessage.role !== 'user' && rawMessage.role !== 'assistant') {
          continue;
        }
        if (typeof rawMessage.text !== 'string') {
          continue;
        }
        messages.push({ role: rawMessage.role, text: rawMessage.text });
      }
    }
    sessions.push({ id: rawSession.id, title, updatedAt, messages });
  }
  return applyCaps({ version: 1, activeId: activeIdRaw, sessions });
}

/**
 * Enforce the 2 MiB JSON UTF-8 bound. Returns a trimmed deep copy or throws a
 * safe HISTORY_TOO_LARGE error when the newest active message alone cannot fit.
 */
function enforceByteBound(state) {
  const work = {
    version: 1,
    activeId: state.activeId,
    sessions: state.sessions.map((session) => ({
      id: session.id,
      title: session.title,
      updatedAt: session.updatedAt,
      messages: session.messages.map((message) => ({
        role: message.role,
        text: message.text
      }))
    }))
  };
  let bytes = utf8ByteLength(JSON.stringify(work));
  if (bytes <= HISTORY_LIMITS.MAX_JSON_BYTES) {
    return work;
  }

  const activeId = work.activeId;
  const order = work.sessions
    .map((session, index) => ({ session, index }))
    .sort((a, b) => {
      const aActive = a.session.id === activeId ? 1 : 0;
      const bActive = b.session.id === activeId ? 1 : 0;
      if (aActive !== bActive) {
        return aActive - bActive;
      }
      return a.session.updatedAt - b.session.updatedAt || a.index - b.index;
    })
    .map((item) => item.session);

  // Phase 1: trim oldest messages from oldest non-active sessions first, then
  // older messages of the active session (its newest message is kept).
  for (const session of order) {
    if (bytes <= HISTORY_LIMITS.MAX_JSON_BYTES) {
      break;
    }
    const isActive = session.id === activeId;
    while (session.messages.length > 0 && bytes > HISTORY_LIMITS.MAX_JSON_BYTES) {
      if (isActive && session.messages.length <= 1) {
        break;
      }
      const removed = session.messages.shift();
      bytes -= utf8ByteLength(JSON.stringify(removed)) + 1;
    }
  }

  let json = JSON.stringify(work);
  bytes = utf8ByteLength(json);

  // Phase 1b: exact recomputation if the running estimate drifted.
  if (bytes > HISTORY_LIMITS.MAX_JSON_BYTES) {
    for (const session of order) {
      if (bytes <= HISTORY_LIMITS.MAX_JSON_BYTES) {
        break;
      }
      const isActive = session.id === activeId;
      while (session.messages.length > 0 && bytes > HISTORY_LIMITS.MAX_JSON_BYTES) {
        if (isActive && session.messages.length <= 1) {
          break;
        }
        session.messages.shift();
        json = JSON.stringify(work);
        bytes = utf8ByteLength(json);
      }
    }
  }

  // Phase 2: drop oldest non-active sessions entirely if still over the bound.
  if (bytes > HISTORY_LIMITS.MAX_JSON_BYTES) {
    for (const session of order) {
      if (bytes <= HISTORY_LIMITS.MAX_JSON_BYTES) {
        break;
      }
      if (session.id === activeId) {
        continue;
      }
      const index = work.sessions.indexOf(session);
      if (index !== -1) {
        work.sessions.splice(index, 1);
        json = JSON.stringify(work);
        bytes = utf8ByteLength(json);
      }
    }
  }

  if (bytes > HISTORY_LIMITS.MAX_JSON_BYTES) {
    throw makeHistoryError(
      '历史记录超过 2 MiB 限制，无法保存，请缩短内容后重试。',
      'HISTORY_TOO_LARGE'
    );
  }
  return work;
}

function nativeLoad(host) {
  return new Promise((resolve, reject) => {
    ensureCallbackReceiver();
    let id;
    try {
      id = createHistoryId();
    } catch (err) {
      reject(err);
      return;
    }
    const entry = { kind: 'load', resolve, reject, timer: null };
    pending.set(id, entry);
    try {
      entry.timer = setTimeout(() => {
        if (pending.get(id) === entry) {
          settleEntry(
            id,
            entry,
            makeHistoryError('读取历史记录超时，请稍后重试。', 'HISTORY_LOAD_TIMEOUT')
          );
        }
      }, HISTORY_LIMITS.LOAD_TIMEOUT_MS);
    } catch (_) {
      entry.timer = null;
    }
    try {
      host.historyLoad(id);
    } catch (_) {
      if (pending.get(id) === entry) {
        settleEntry(
          id,
          entry,
          makeHistoryError('无法调用宿主历史存储，读取失败。', 'HISTORY_LOAD_FAILED')
        );
      }
    }
  });
}

function nativeSave(host, json) {
  return new Promise((resolve, reject) => {
    ensureCallbackReceiver();
    let id;
    try {
      id = createHistoryId();
    } catch (err) {
      reject(err);
      return;
    }
    const entry = { kind: 'save', resolve, reject, timer: null };
    pending.set(id, entry);
    try {
      entry.timer = setTimeout(() => {
        if (pending.get(id) === entry) {
          settleEntry(
            id,
            entry,
            makeHistoryError('保存历史记录超时，请稍后重试。', 'HISTORY_SAVE_TIMEOUT')
          );
        }
      }, HISTORY_LIMITS.SAVE_TIMEOUT_MS);
    } catch (_) {
      entry.timer = null;
    }
    try {
      host.historySave(id, json);
    } catch (_) {
      if (pending.get(id) === entry) {
        settleEntry(
          id,
          entry,
          makeHistoryError('无法调用宿主历史存储，保存失败。', 'HISTORY_SAVE_FAILED')
        );
      }
    }
  });
}

function normalizeLoadError(err) {
  const code =
    err && typeof err.code === 'string' && err.code.length > 0
      ? err.code
      : 'HISTORY_LOAD_FAILED';
  let message =
    err && err.safe === true && typeof err.message === 'string' && err.message.trim().length > 0
      ? err.message.trim()
      : '读取历史记录失败，请稍后重试。';
  if (message.length > 300) {
    message = `${message.slice(0, 300)}…`;
  }
  if (!message.includes('已暂停保存')) {
    message = `${message}（已暂停保存以避免覆盖已有数据）`;
  }
  return makeHistoryError(message, code);
}

function normalizeSaveError(err) {
  if (err && err.safe === true && typeof err.message === 'string' && err.message.trim().length > 0) {
    return err;
  }
  return makeHistoryError('历史记录保存失败，请稍后重试。', 'HISTORY_SAVE_FAILED');
}

function warnMemoryOnlySave() {
  try {
    if (typeof console !== 'undefined' && typeof console.warn === 'function') {
      console.warn(
        '未连接原生历史存储，聊天记录仅保存在当前页面内存中，关闭或刷新页面后将丢失。'
      );
    }
  } catch (_) {
    // Warning must never break saving.
  }
}

/**
 * Load persisted history from the native host, or from the in-memory store
 * when no host history bridge is available.
 * @returns {Promise<{version:1,activeId:string,sessions:Array<object>}>}
 */
export async function loadHistory() {
  const host = getHistoryHost();
  if (!host) {
    return cloneState(memoryState);
  }
  ensureCallbackReceiver();
  try {
    const raw = await nativeLoad(host);
    const state = parseLoadedState(raw);
    hostLoaded = true;
    writeBlocked = false;
    return cloneState(state);
  } catch (err) {
    hostLoaded = false;
    writeBlocked = true;
    throw normalizeLoadError(err);
  }
}

/**
 * Persist history state. Host-mode saves are sequential and coalesced; a failed
 * or unread load blocks writes so existing native data is never overwritten.
 * @param {{version:1,activeId:string,sessions:Array<object>}} state
 * @returns {Promise<void>}
 */
export function saveHistory(state) {
  return new Promise((resolve, reject) => {
    let normalized;
    try {
      normalized = normalizeStateForSave(state);
    } catch (err) {
      reject(normalizeSaveError(err));
      return;
    }

    const host = getHistoryHost();
    if (!host) {
      try {
        const bounded = enforceByteBound(normalized);
        memoryState = bounded;
        warnMemoryOnlySave();
        resolve();
      } catch (err) {
        reject(normalizeSaveError(err));
      }
      return;
    }

    if (!hostLoaded) {
      reject(
        makeHistoryError(
          '历史记录尚未读取完成，已暂停保存以避免覆盖已有数据。',
          'HISTORY_NOT_READY'
        )
      );
      return;
    }
    if (writeBlocked) {
      reject(
        makeHistoryError(
          '历史记录读取失败，已暂停保存以避免覆盖已有数据。请重新读取后再保存。',
          'HISTORY_WRITE_BLOCKED'
        )
      );
      return;
    }

    if (pendingWrite) {
      pendingWrite.state = normalized;
      pendingWrite.waiters.push({ resolve, reject });
    } else {
      pendingWrite = { state: normalized, waiters: [{ resolve, reject }] };
    }
    if (!writeLoopActive) {
      writeLoopActive = true;
      runWriteLoop();
    }
  });
}

async function runWriteLoop() {
  try {
    while (pendingWrite) {
      const batch = pendingWrite;
      pendingWrite = null;

      let json;
      try {
        const bounded = enforceByteBound(batch.state);
        json = JSON.stringify(bounded);
        if (
          typeof json !== 'string' ||
          utf8ByteLength(json) > HISTORY_LIMITS.MAX_JSON_BYTES
        ) {
          throw makeHistoryError(
            '历史记录超过 2 MiB 限制，无法保存，请缩短内容后重试。',
            'HISTORY_TOO_LARGE'
          );
        }
      } catch (err) {
        const safe = normalizeSaveError(err);
        for (const waiter of batch.waiters) {
          waiter.reject(safe);
        }
        continue;
      }

      const host = getHistoryHost();
      if (!host || !hostLoaded || writeBlocked) {
        const message = !host
          ? '未连接原生历史存储，无法保存历史记录。'
          : !hostLoaded
            ? '历史记录尚未读取完成，已暂停保存以避免覆盖已有数据。'
            : '历史记录读取失败，已暂停保存以避免覆盖已有数据。请重新读取后再保存。';
        const safe = makeHistoryError(message, 'HISTORY_WRITE_BLOCKED');
        for (const waiter of batch.waiters) {
          waiter.reject(safe);
        }
        continue;
      }

      try {
        await nativeSave(host, json);
        for (const waiter of batch.waiters) {
          waiter.resolve();
        }
      } catch (err) {
        const safe = normalizeSaveError(err);
        for (const waiter of batch.waiters) {
          waiter.reject(safe);
        }
      }
    }
  } finally {
    writeLoopActive = false;
    if (pendingWrite) {
      writeLoopActive = true;
      runWriteLoop();
    }
  }
}

// Install the callback receiver as soon as the module loads in a browser/WebView.
ensureCallbackReceiver();
