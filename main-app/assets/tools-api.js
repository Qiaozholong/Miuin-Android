/**
 * Miuin Android preview05 — reusable non-DOM tool client.
 *
 * Contract:
 *   const client = createToolClient(() => activeSessionId || 'draft');
 *   client.call(tool, args) -> Promise<object>
 *   client.cancel() -> cancels active tool requests (boolean)
 *   client.policy() -> client.call('tool_policy', {})
 *   client.subscribe(listener) -> unsubscribe
 *
 * Events:
 *   { type: 'todos', sessionId, items }
 *   { type: 'policy', sessionId, policy }
 *
 * Security:
 *   - Routes every host tool by name through bridge.js -> MiuinHost.toolRequest.
 *   - Never retries, never grants permissions, never logs payloads/secrets.
 *   - todo_list is implemented in JS, scoped per session, observable.
 *   - Errors reject with fixed/sanitized Chinese user-facing messages.
 */

import { deepClone, isPlainObject, utf8ByteLength } from './core/protocol.js';
import { normalizePolicy } from './core/budget.js';
import { validateTodoItems } from './core/schemas.js';
import { createStore } from './core/store.js';
import {
  toolCall as bridgeToolCall,
  cancelToolCall as bridgeCancelToolCall,
  createToolCallId,
  isToolRequestAvailable
} from './bridge.js';

const TOOL_NAME_PATTERN = /^[a-z][a-z0-9_]{0,63}$/;
const SESSION_ID_PATTERN = /^[A-Za-z0-9_-]{1,96}$/;
const CONTROL_RE = /[\u0000-\u001F\u007F\u2028\u2029]/;
const SECRET_OR_RAW_RE =
  /sk-[A-Za-z0-9_-]{4,}|Bearer\s+\S|Authorization\s*[:=]|api[_-]?key\s*[:=]|https?:\/\/|\{[^{}]*\}|`/i;

export const TOOL_CLIENT_LIMITS = Object.freeze({
  MAX_TOOL_ARGS_BYTES: 256 * 1024,
  MAX_SESSION_ID_CHARS: 96,
  MAX_ERROR_CHARS: 300
});

const TOOL_ERROR_FALLBACK = '工具调用未完成，请稍后重试。';
const TOOL_CANCELLED_MESSAGE = '已取消本次工具调用。';

function makeClientError(message, code, extra) {
  const err = new Error(message);
  if (code) err.code = code;
  if (extra) {
    if (extra.cancelled === true) err.cancelled = true;
  }
  return err;
}

function rawErrorText(err) {
  if (typeof err === 'string') return err;
  if (err && typeof err === 'object') {
    if (typeof err.safeText === 'string' && err.safeText.trim().length > 0) return err.safeText;
    if (typeof err.message === 'string') return err.message;
  }
  return '';
}

function hasSuspiciousToken(text) {
  const tokens = text.match(/[A-Za-z][A-Za-z0-9_-]*/g) || [];
  for (const token of tokens) {
    if (token.length > 32) return true;
    if (token.length >= 8 && (/[0-9]/.test(token) || /^[A-Z_-]+$/.test(token))) return true;
    if (token.length >= 12 && token.split('_').length >= 3) return true;
  }
  return false;
}

function sanitizeError(err) {
  const rawText = rawErrorText(err);
  const rawCode = err && typeof err === 'object' && typeof err.code === 'string' ? err.code : '';
  const upperCode = rawCode.toUpperCase();
  if (
    (err && typeof err === 'object' && err.cancelled === true) ||
    upperCode === 'CANCELLED' ||
    /取消|已停止|cancel|abort/i.test(rawText)
  ) {
    return { message: TOOL_CANCELLED_MESSAGE, code: 'CANCELLED', cancelled: true };
  }
  const trimmed = rawText.trim();
  if (
    trimmed.length > 0 &&
    trimmed.length <= TOOL_CLIENT_LIMITS.MAX_ERROR_CHARS &&
    !CONTROL_RE.test(trimmed) &&
    !SECRET_OR_RAW_RE.test(trimmed) &&
    !hasSuspiciousToken(trimmed) &&
    /[\u4e00-\u9fff]/.test(trimmed)
  ) {
    return { message: trimmed, code: rawCode || 'TOOL_FAILED', cancelled: false };
  }
  return { message: TOOL_ERROR_FALLBACK, code: rawCode || 'TOOL_FAILED', cancelled: false };
}

/**
 * Returns a safe Chinese user-facing error message for a failed tool call.
 * @param {unknown} err
 * @returns {string}
 */
export function sanitizeToolErrorMessage(err) {
  return sanitizeError(err).message;
}

/**
 * Validates a session ID per the native bridge contract (1..96, [A-Za-z0-9_-]).
 * @param {unknown} sessionId
 * @returns {boolean}
 */
export function validateSessionId(sessionId) {
  return typeof sessionId === 'string' && SESSION_ID_PATTERN.test(sessionId);
}

/**
 * Validates a tool name.
 * @param {unknown} tool
 * @returns {boolean}
 */
export function validateToolName(tool) {
  return typeof tool === 'string' && TOOL_NAME_PATTERN.test(tool);
}

function setOwnProperty(target, key, value) {
  Object.defineProperty(target, key, {
    value,
    enumerable: true,
    writable: true,
    configurable: true
  });
}

/**
 * Creates a reusable, DOM-independent tool client bound to a session id getter.
 * @param {() => string} getSessionId
 */
export function createToolClient(getSessionId) {
  if (typeof getSessionId !== 'function') {
    throw new TypeError('createToolClient requires a session id getter function');
  }

  const stateStore = createStore({ todosBySession: {}, policiesBySession: {} });
  const listeners = new Set();
  const activeIds = new Set();

  function currentSessionId() {
    let id;
    try {
      id = getSessionId();
    } catch (_) {
      throw makeClientError('无法确定当前会话编号，请重新打开当前会话后再试。', 'INVALID_SESSION');
    }
    if (!validateSessionId(id)) {
      throw makeClientError('会话编号无效，请重新打开当前会话后再试。', 'INVALID_SESSION');
    }
    return id;
  }

  function emit(event) {
    const safeEvent = deepClone(event);
    for (const listener of Array.from(listeners)) {
      try {
        listener(deepClone(safeEvent));
      } catch (_) {
        // Observer failures must never break tool calls or other listeners.
      }
    }
  }

  function getMapValue(map, key) {
    if (!isPlainObject(map)) return undefined;
    if (!Object.prototype.hasOwnProperty.call(map, key)) return undefined;
    return map[key];
  }

  function readTodos(sessionId) {
    const snapshot = stateStore.getState();
    const value = getMapValue(snapshot.todosBySession, sessionId);
    return Array.isArray(value) ? value : [];
  }

  function writeTodos(sessionId, items) {
    const snapshot = stateStore.getState();
    const nextTodos = isPlainObject(snapshot.todosBySession) ? snapshot.todosBySession : {};
    setOwnProperty(nextTodos, sessionId, deepClone(items));
    stateStore.setState({
      todosBySession: nextTodos,
      policiesBySession: isPlainObject(snapshot.policiesBySession) ? snapshot.policiesBySession : {}
    });
  }

  function writePolicy(sessionId, policy) {
    const snapshot = stateStore.getState();
    const nextPolicies = isPlainObject(snapshot.policiesBySession) ? snapshot.policiesBySession : {};
    setOwnProperty(nextPolicies, sessionId, deepClone(policy));
    stateStore.setState({
      todosBySession: isPlainObject(snapshot.todosBySession) ? snapshot.todosBySession : {},
      policiesBySession: nextPolicies
    });
  }

  async function handleTodoList(args) {
    const sessionId = currentSessionId();
    if (!isPlainObject(args)) {
      throw makeClientError('工具参数格式无效，必须是 JSON 对象。', 'INVALID_ARGS');
    }
    for (const key of Object.keys(args)) {
      if (key !== 'items') {
        throw makeClientError('待办事项参数格式无效。', 'INVALID_ARGS');
      }
    }
    if (!Object.prototype.hasOwnProperty.call(args, 'items') || args.items === undefined) {
      return { items: deepClone(readTodos(sessionId)) };
    }
    const check = validateTodoItems(args.items);
    if (!check.ok) {
      throw makeClientError(check.message || '待办事项格式无效，请检查后重试。', 'INVALID_ARGS');
    }
    const items = deepClone(check.items);
    writeTodos(sessionId, items);
    emit({ type: 'todos', sessionId, items: deepClone(items) });
    return { items: deepClone(items) };
  }

  /**
   * Calls a named tool through the native host bridge (or JS todo_list).
   * @param {string} tool
   * @param {object} [args]
   * @returns {Promise<object>}
   */
  async function call(tool, args = {}) {
    if (!validateToolName(tool)) {
      throw makeClientError('工具名称无效。', 'INVALID_TOOL');
    }
    if (args === undefined) {
      args = {};
    }
    if (!isPlainObject(args)) {
      throw makeClientError('工具参数格式无效，必须是 JSON 对象。', 'INVALID_ARGS');
    }
    if (tool === 'todo_list') {
      return handleTodoList(args);
    }

    const sessionId = currentSessionId();
    let argsJson;
    try {
      argsJson = JSON.stringify(args);
    } catch (_) {
      throw makeClientError('工具参数无法序列化。', 'INVALID_ARGS');
    }
    if (typeof argsJson !== 'string') {
      throw makeClientError('工具参数无法序列化。', 'INVALID_ARGS');
    }
    if (utf8ByteLength(argsJson) > TOOL_CLIENT_LIMITS.MAX_TOOL_ARGS_BYTES) {
      throw makeClientError('工具参数超过 256 KiB 限制。', 'ARGS_TOO_LARGE');
    }
    if (!isToolRequestAvailable()) {
      throw makeClientError('当前未连接到 Android 宿主环境，无法调用工具。', 'HOST_UNAVAILABLE');
    }

    const id = createToolCallId();
    activeIds.add(id);
    let rawResult;
    try {
      rawResult = await bridgeToolCall(sessionId, tool, argsJson, id);
    } catch (err) {
      const safe = sanitizeError(err);
      throw makeClientError(safe.message, safe.code, safe.cancelled ? { cancelled: true } : undefined);
    } finally {
      activeIds.delete(id);
    }
    if (!isPlainObject(rawResult)) {
      throw makeClientError('工具返回了无效的结果格式，请重试。', 'INVALID_RESULT');
    }
    if (tool === 'tool_policy' || tool === 'manage_policy') {
      const policy = normalizePolicy(rawResult);
      writePolicy(sessionId, policy);
      emit({ type: 'policy', sessionId, policy: deepClone(policy) });
      return deepClone(policy);
    }
    return deepClone(rawResult);
  }

  /**
   * Cancels active tool requests started by this client. Never retries.
   * @returns {boolean}
   */
  function cancel() {
    let cancelled = 0;
    for (const id of Array.from(activeIds)) {
      activeIds.delete(id);
      if (bridgeCancelToolCall(id)) {
        cancelled += 1;
      }
    }
    return cancelled > 0;
  }

  /**
   * Reads the native tool policy (mode, budgets, grants, runtime readiness).
   * @returns {Promise<object>}
   */
  function policy() {
    return call('tool_policy', {});
  }

  /**
   * Subscribes to policy/todos events. Returns an idempotent unsubscribe function.
   * @param {(event: object) => void} listener
   * @returns {() => boolean}
   */
  function subscribe(listener) {
    if (typeof listener !== 'function') {
      throw new TypeError('Tool client listener must be a function');
    }
    listeners.add(listener);
    let active = true;
    return function unsubscribe() {
      if (!active) return false;
      active = false;
      return listeners.delete(listener);
    };
  }

  return Object.freeze({
    call,
    cancel,
    policy,
    subscribe
  });
}
