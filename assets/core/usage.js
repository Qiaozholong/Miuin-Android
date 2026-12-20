/**
 * Token usage accumulator for model calls.
 * Reused from Miuin 0.8.0-beta miuin-harness/src/core/usage.mjs (MIT).
 * Tracks input/output tokens and explicitly flags missing or incomplete usage data.
 * Runtime-agnostic standard ESM.
 */

import { isPlainObject } from './protocol.js';

function isValidTokenCount(value) {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

/**
 * Returns a zeroed usage snapshot (used for immediate rejections such as busy).
 * @returns {{ inputTokens: number, outputTokens: number, totalTokens: number, complete: boolean, modelCalls: number }}
 */
export function emptyUsage() {
  return {
    inputTokens: 0,
    outputTokens: 0,
    totalTokens: 0,
    complete: true,
    modelCalls: 0
  };
}

/**
 * Creates a mutable usage accumulator for a single send() invocation or a session.
 */
export function createUsageTracker() {
  let inputTokens = 0;
  let outputTokens = 0;
  let modelCalls = 0;
  let complete = true;

  /**
   * Records usage returned by one model invocation.
   * Missing or malformed usage never throws; it marks the aggregate as incomplete.
   * @param {unknown} rawUsage
   */
  function record(rawUsage) {
    begin();
    finish(rawUsage);
  }

  function begin() {
    modelCalls += 1;
  }

  function finish(rawUsage) {
    if (!isPlainObject(rawUsage)) {
      complete = false;
      return;
    }

    const hasInput = isValidTokenCount(rawUsage.inputTokens);
    const hasOutput = isValidTokenCount(rawUsage.outputTokens);

    if (hasInput) {
      inputTokens += rawUsage.inputTokens;
    }
    if (hasOutput) {
      outputTokens += rawUsage.outputTokens;
    }
    if (!hasInput || !hasOutput) {
      complete = false;
    }
  }

  /**
   * Merges another finalized usage snapshot into this tracker.
   * @param {{ inputTokens: number, outputTokens: number, complete: boolean, modelCalls: number }} other
   */
  function merge(other) {
    if (!other || typeof other !== 'object') {
      return;
    }
    if (isValidTokenCount(other.inputTokens)) {
      inputTokens += other.inputTokens;
    }
    if (isValidTokenCount(other.outputTokens)) {
      outputTokens += other.outputTokens;
    }
    if (isValidTokenCount(other.modelCalls)) {
      modelCalls += other.modelCalls;
    }
    if (other.complete === false) {
      complete = false;
    }
  }

  /**
   * Resets all accumulated counters.
   */
  function reset() {
    inputTokens = 0;
    outputTokens = 0;
    modelCalls = 0;
    complete = true;
  }

  /**
   * Returns an immutable-style plain copy of the current usage summary.
   */
  function snapshot() {
    return {
      inputTokens,
      outputTokens,
      totalTokens: inputTokens + outputTokens,
      complete,
      modelCalls
    };
  }

  return {
    record,
    begin,
    finish,
    merge,
    reset,
    snapshot
  };
}
