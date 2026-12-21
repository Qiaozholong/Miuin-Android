/**
 * Lightweight in-memory conversation session.
 * Reused from Miuin 0.8.0-beta miuin-harness/src/core/session.mjs (MIT).
 * Adapted from mini-harness src/sdk.mjs: keeps session lifecycle, history copy,
 * and beforeTool/afterTool hooks while omitting World and Trace subsystems.
 * Runtime-agnostic standard ESM.
 */

import {
  DEFAULT_MAX_TURNS,
  DEFAULT_MAX_MODEL_CALLS,
  DEFAULT_MAX_TOOL_CALLS_PER_BATCH,
  STATUS,
  ERROR_CODE,
  isPlainObject,
  createError
} from './protocol.js';
import { createToolRegistry } from './registry.js';
import { createUsageTracker, emptyUsage } from './usage.js';
import { buildMessageSnapshot, runConversationTurn } from './loop.js';

function assertPositiveInt(value, fieldName) {
  if (!Number.isInteger(value) || value < 1) {
    throw new RangeError(`"${fieldName}" must be a positive integer`);
  }
}

/**
 * Creates an isolated, in-memory conversation session.
 *
 * @param {object} options
 * @param {string} [options.system]
 * @param {Function} options.model
 * @param {Array<object> | object} [options.tools]
 * @param {Function} [options.beforeTool]
 * @param {Function} [options.afterTool]
 * @param {number} [options.maxTurns=8]
 * @param {number} [options.maxModelCalls=4]
 * @param {number} [options.maxToolCallsPerBatch=4]
 */
export function createSession(options) {
  if (!isPlainObject(options)) {
    throw new TypeError('createSession requires a plain options object');
  }

  if (options.system !== undefined && typeof options.system !== 'string') {
    throw new TypeError('"system" must be a string when provided');
  }

  if (typeof options.model !== 'function') {
    throw new TypeError('"model" must be an async function');
  }

  if (options.beforeTool !== undefined && typeof options.beforeTool !== 'function') {
    throw new TypeError('"beforeTool" must be a function when provided');
  }

  if (options.afterTool !== undefined && typeof options.afterTool !== 'function') {
    throw new TypeError('"afterTool" must be a function when provided');
  }

  const maxTurns = options.maxTurns ?? DEFAULT_MAX_TURNS;
  const maxModelCalls = options.maxModelCalls ?? DEFAULT_MAX_MODEL_CALLS;
  const maxToolCallsPerBatch =
    options.maxToolCallsPerBatch ?? DEFAULT_MAX_TOOL_CALLS_PER_BATCH;

  assertPositiveInt(maxTurns, 'maxTurns');
  assertPositiveInt(maxModelCalls, 'maxModelCalls');
  assertPositiveInt(maxToolCallsPerBatch, 'maxToolCallsPerBatch');

  const system = options.system;
  const model = options.model;
  const beforeTool = options.beforeTool;
  let afterToolErrors = 0;
  const afterTool = options.afterTool && (async (ctx) => {
    try {
      await options.afterTool(ctx);
    } catch {
      afterToolErrors += 1;
    }
  });
  const registry = createToolRegistry(options.tools ?? []);

  // Whole-turn storage: each element is a complete Turn (Message[]).
  const turns = [];
  const sessionUsage = createUsageTracker();
  let running = false;

  /**
   * Sends a user message and executes the model/tool loop until completion or error.
   * Only commits the turn to history if status === 'ok'.
   * @param {string} input
   * @param {{ maxModelCalls?: number, maxToolCallsPerBatch?: number }} [runtimeLimits] Optional lower per-turn caps
   * @returns {Promise<{ status: string, text: string, usage: object, error?: { code: string, message: string } }>}
   */
  async function send(input, runtimeLimits) {
    if (running) {
      return {
        status: STATUS.BUSY,
        text: '',
        usage: emptyUsage(),
        error: createError(
          ERROR_CODE.SESSION_BUSY,
          'Session is busy processing an active request'
        )
      };
    }

    if (typeof input !== 'string' || input.trim().length === 0) {
      return {
        status: STATUS.PROTOCOL_ERROR,
        text: '',
        usage: emptyUsage(),
        error: createError(
          ERROR_CODE.INVALID_INPUT,
          'Input message must be a non-empty string'
        )
      };
    }

    running = true;

    try {
      let effectiveMaxModelCalls = maxModelCalls;
      let effectiveMaxToolCallsPerBatch = maxToolCallsPerBatch;
      if (isPlainObject(runtimeLimits)) {
        if (runtimeLimits.maxModelCalls !== undefined) {
          if (!Number.isInteger(runtimeLimits.maxModelCalls) || runtimeLimits.maxModelCalls < 1) {
            throw new RangeError('"maxModelCalls" override must be a positive integer');
          }
          effectiveMaxModelCalls = Math.min(maxModelCalls, runtimeLimits.maxModelCalls);
        }
        if (runtimeLimits.maxToolCallsPerBatch !== undefined) {
          if (
            !Number.isInteger(runtimeLimits.maxToolCallsPerBatch) ||
            runtimeLimits.maxToolCallsPerBatch < 1
          ) {
            throw new RangeError('"maxToolCallsPerBatch" override must be a positive integer');
          }
          effectiveMaxToolCallsPerBatch = Math.min(
            maxToolCallsPerBatch,
            runtimeLimits.maxToolCallsPerBatch
          );
        }
      }
      const outcome = await runConversationTurn({
        system,
        committedTurns: turns,
        userText: input,
        model,
        registry,
        beforeTool,
        afterTool,
        maxModelCalls: effectiveMaxModelCalls,
        maxToolCallsPerBatch: effectiveMaxToolCallsPerBatch
      });

      if (outcome.usage.modelCalls > 0) {
        sessionUsage.merge(outcome.usage);
      }

      if (outcome.status === STATUS.OK && Array.isArray(outcome.draftTurn)) {
        turns.push(outcome.draftTurn);
        while (turns.length > maxTurns) {
          turns.shift();
        }
        return {
          status: STATUS.OK,
          text: outcome.text,
          usage: outcome.usage
        };
      }

      return {
        status: outcome.status,
        text: '',
        usage: outcome.usage,
        error: outcome.error
      };
    } finally {
      running = false;
    }
  }

  /**
   * Returns a deep-cloned flat copy of the current committed conversation history.
   * Mutating the returned array or its nested objects never affects internal state.
   * @returns {Array<object>}
   */
  function history() {
    return buildMessageSnapshot(system, turns);
  }

  /**
   * Clears committed turns and accumulated usage stats while keeping configuration.
   * Returns busy if called while send() is in progress.
   * @returns {{ status: 'ok' } | { status: 'busy', error: { code: string, message: string } }}
   */
  function reset() {
    if (running) {
      return {
        status: STATUS.BUSY,
        error: createError(
          ERROR_CODE.SESSION_BUSY,
          'Cannot reset session while a request is in progress'
        )
      };
    }

    turns.length = 0;
    sessionUsage.reset();
    afterToolErrors = 0;

    return { status: STATUS.OK };
  }

  /**
   * Returns a snapshot of cumulative token usage for this session since creation or last reset.
   */
  function usage() {
    return sessionUsage.snapshot();
  }

  /**
   * Indicates whether send() is currently running.
   * @returns {boolean}
   */
  function isBusy() {
    return running;
  }

  /**
   * Returns a read-only summary of session configuration.
   */
  function config() {
    return {
      system: system ?? '',
      maxTurns,
      maxModelCalls,
      maxToolCallsPerBatch,
      tools: registry.names()
    };
  }

  return {
    send,
    history,
    reset,
    usage,
    diagnostics: () => ({ afterToolErrors }),
    isBusy,
    config
  };
}
