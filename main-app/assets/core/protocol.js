/**
 * Core protocol definitions, validation, sanitization, and pure-JS deep clone.
 * Reused from Miuin 0.8.0-beta miuin-harness/src/core/protocol.mjs (MIT).
 * Runtime-agnostic standard ESM: no node:* modules, process, Buffer, fs, or DOM.
 */

export const DEFAULT_MAX_TURNS = 8;
export const DEFAULT_MAX_MODEL_CALLS = 4;
export const DEFAULT_MAX_TOOL_CALLS_PER_BATCH = 4;

export const STATUS = Object.freeze({
  OK: 'ok',
  BUSY: 'busy',
  LIMIT: 'limit',
  MODEL_ERROR: 'model_error',
  PROTOCOL_ERROR: 'protocol_error'
});

export const ERROR_CODE = Object.freeze({
  SESSION_BUSY: 'SESSION_BUSY',
  INVALID_INPUT: 'INVALID_INPUT',
  MODEL_FAILED: 'MODEL_FAILED',
  MODEL_CALL_LIMIT: 'MODEL_CALL_LIMIT',
  INVALID_RESPONSE: 'INVALID_RESPONSE',
  INVALID_TOOL_BATCH: 'INVALID_TOOL_BATCH',
  BATCH_LIMIT_EXCEEDED: 'BATCH_LIMIT_EXCEEDED',
  DUPLICATE_TOOL_CALL_ID: 'DUPLICATE_TOOL_CALL_ID',
  UNKNOWN_TOOL: 'UNKNOWN_TOOL',
  INVALID_TOOL_ARGS: 'INVALID_TOOL_ARGS',
  TOOL_REJECTED: 'TOOL_REJECTED',
  TOOL_EXECUTION_ERROR: 'TOOL_EXECUTION_ERROR'
});

/**
 * Checks whether a value is a plain object (not null, not an array, not a class instance).
 * @param {unknown} value
 * @returns {boolean}
 */
export function isPlainObject(value) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return false;
  }
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
}

/**
 * Pure-JS deep clone for JSON-compatible data structures with cycle protection.
 * Avoids host-specific globals and isolates session state from external mutation.
 * @template T
 * @param {T} value
 * @param {WeakMap<object, unknown>} [seen]
 * @returns {T}
 */
export function deepClone(value, seen = new WeakMap()) {
  if (value === null || typeof value !== 'object') {
    return value;
  }

  if (seen.has(value)) {
    return seen.get(value);
  }

  if (Array.isArray(value)) {
    const out = new Array(value.length);
    seen.set(value, out);
    for (let i = 0; i < value.length; i += 1) {
      out[i] = deepClone(value[i], seen);
    }
    return out;
  }

  if (value instanceof Date) {
    return new Date(value.getTime());
  }

  const out = {};
  seen.set(value, out);
  for (const key of Object.keys(value)) {
    Object.defineProperty(out, key, {
      value: deepClone(value[key], seen),
      enumerable: true,
      writable: true,
      configurable: true
    });
  }
  return out;
}

/**
 * Creates a compact, structured error object without stack traces.
 * @param {string} code
 * @param {string} message
 * @returns {{ code: string, message: string }}
 */
export function createError(code, message) {
  return {
    code: String(code || 'UNKNOWN_ERROR'),
    message
  };
}

// Exceptions and hook output are untrusted, including the first line.
export function sanitizeErrorMessage(_err, fallback = 'Operation failed') {
  return fallback;
}

/**
 * Formats a paired tool error content payload returned to the model.
 * @param {string} code
 * @param {string} message
 * @returns {{ error: { code: string, message: string } }}
 */
export function buildToolErrorContent(code, message) {
  return {
    error: createError(code, message)
  };
}

/**
 * Validates the shape of a model adapter response.
 * Expected shape: { text?: string, toolCalls?: Array, usage?: object }
 * @param {unknown} raw
 * @returns {{ ok: true, value: { text: string, toolCalls: unknown[], usage: unknown } } | { ok: false, error: { code: string, message: string } }}
 */
export function validateModelResponse(raw) {
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      error: createError(ERROR_CODE.INVALID_RESPONSE, 'Model response must be a plain object')
    };
  }

  let text = '';
  if (raw.text !== undefined && raw.text !== null) {
    if (typeof raw.text !== 'string') {
      return {
        ok: false,
        error: createError(ERROR_CODE.INVALID_RESPONSE, 'Model response "text" must be a string')
      };
    }
    text = raw.text;
  }

  let toolCalls = [];
  if (raw.toolCalls !== undefined && raw.toolCalls !== null) {
    if (!Array.isArray(raw.toolCalls)) {
      return {
        ok: false,
        error: createError(ERROR_CODE.INVALID_RESPONSE, 'Model response "toolCalls" must be an array')
      };
    }
    toolCalls = raw.toolCalls;
  }

  if (!toolCalls.length && !text.trim()) {
    return {
      ok: false,
      error: createError(ERROR_CODE.INVALID_RESPONSE, 'Empty final response')
    };
  }
  return {
    ok: true,
    value: {
      text,
      toolCalls,
      usage: raw.usage
    }
  };
}

/**
 * Validates an entire batch of tool calls before executing any of them.
 * Rejects the entire batch if count exceeds limit, any call shape is invalid,
 * or any call id is duplicated within the batch or within the current turn.
 *
 * @param {unknown[]} toolCalls
 * @param {{ maxBatchSize?: number, usedIdsInTurn?: Set<string> }} [options]
 * @returns {{ ok: true, calls: Array<{ id: string, name: string, args: Record<string, unknown> }> } | { ok: false, error: { code: string, message: string } }}
 */
export function validateToolCallBatch(toolCalls, options = {}) {
  const maxBatchSize = options.maxBatchSize ?? DEFAULT_MAX_TOOL_CALLS_PER_BATCH;
  const usedIdsInTurn = options.usedIdsInTurn ?? new Set();

  if (!Array.isArray(toolCalls)) {
    return {
      ok: false,
      error: createError(ERROR_CODE.INVALID_TOOL_BATCH, 'toolCalls must be an array')
    };
  }

  if (toolCalls.length > maxBatchSize) {
    return {
      ok: false,
      error: createError(
        ERROR_CODE.BATCH_LIMIT_EXCEEDED,
        `Tool call batch size ${toolCalls.length} exceeds limit of ${maxBatchSize}`
      )
    };
  }

  const batchIds = new Set();
  const normalized = [];

  for (let i = 0; i < toolCalls.length; i += 1) {
    const call = toolCalls[i];
    if (!isPlainObject(call)) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.INVALID_TOOL_BATCH,
          `Tool call at index ${i} must be a plain object`
        )
      };
    }

    if (typeof call.id !== 'string' || call.id.trim().length === 0) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.INVALID_TOOL_BATCH,
          `Tool call at index ${i} must have a non-empty string "id"`
        )
      };
    }
    // Native model protocol caps tool-call ids at 64 characters; reject early so
    // invalid history never crosses the bridge or breaks provider requests.
    if (call.id.length > 64) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.INVALID_TOOL_BATCH,
          `Tool call at index ${i} id exceeds 64 characters`
        )
      };
    }

    if (typeof call.name !== 'string' || call.name.trim().length === 0) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.INVALID_TOOL_BATCH,
          `Tool call at index ${i} must have a non-empty string "name"`
        )
      };
    }

    if (!isPlainObject(call.args)) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.INVALID_TOOL_BATCH,
          'Invalid argument object'
        )
      };
    }

    if (batchIds.has(call.id) || usedIdsInTurn.has(call.id)) {
      return {
        ok: false,
        error: createError(
          ERROR_CODE.DUPLICATE_TOOL_CALL_ID,
          'Duplicate tool call id'
        )
      };
    }

    batchIds.add(call.id);
    normalized.push({
      id: call.id,
      name: call.name,
      args: deepClone(call.args)
    });
  }

  return {
    ok: true,
    calls: normalized
  };
}
