/**
 * Tool policy normalization and per-turn execution budgets.
 * Native code remains the permission authority; JS only enforces lower bounds
 * and reports normalized policy objects/events. Runtime-agnostic standard ESM.
 */

import { isPlainObject, deepClone } from './protocol.js';

export const TOOL_POLICY_MODES = Object.freeze([
  'strict',
  'disabled',
  'readonly',
  'standard',
  'auto'
]);

export const BUDGET_DEFAULTS = Object.freeze({
  MAX_MODEL_CALLS: 24,
  MAX_TOOL_CALLS: 16,
  DEFAULT_TIMEOUT_SECONDS: 60,
  MIN_TIMEOUT_SECONDS: 1,
  MAX_TIMEOUT_SECONDS: 600
});

function cappedPositiveInt(value, cap) {
  if (typeof value !== 'number' || !Number.isInteger(value) || value < 1) {
    return cap;
  }
  return Math.min(cap, value);
}

/**
 * Clamps a timeout value to the supported 1..600 second range.
 * Missing/invalid values fall back to the 60 second default.
 * @param {unknown} value
 * @returns {number}
 */
export function clampTimeoutSeconds(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    return BUDGET_DEFAULTS.DEFAULT_TIMEOUT_SECONDS;
  }
  const rounded = Math.round(value);
  if (rounded < BUDGET_DEFAULTS.MIN_TIMEOUT_SECONDS) {
    return BUDGET_DEFAULTS.MIN_TIMEOUT_SECONDS;
  }
  if (rounded > BUDGET_DEFAULTS.MAX_TIMEOUT_SECONDS) {
    return BUDGET_DEFAULTS.MAX_TIMEOUT_SECONDS;
  }
  return rounded;
}

/**
 * Copies only safe, bounded grant metadata (tool name -> session/permanent marker).
 * @param {unknown} raw
 * @returns {object}
 */
export function normalizeGrants(raw) {
  const out = {};
  if (!isPlainObject(raw)) {
    return out;
  }
  const keys = Object.keys(raw).slice(0, 64);
  for (const key of keys) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(key)) continue;
    const value = raw[key];
    let safeValue;
    if (typeof value === 'boolean') {
      safeValue = value;
    } else if (typeof value === 'string' && value.length <= 32 && !/[\u0000-\u001F\u007F]/.test(value)) {
      safeValue = value;
    } else {
      continue;
    }
    Object.defineProperty(out, key, {
      value: safeValue,
      enumerable: true,
      writable: true,
      configurable: true
    });
  }
  return out;
}

/**
 * Normalizes native tool_policy responses to the documented contract shape.
 * Invalid/missing fields fall back to safe strict defaults.
 * @param {unknown} raw
 * @returns {{ mode: string, timeoutSeconds: number, maxModelCalls: number, maxToolCalls: number, grants: object, runtimeReady: boolean }}
 */
export function normalizePolicy(raw) {
  const source = isPlainObject(raw) ? raw : {};
  const mode = typeof source.mode === 'string' && TOOL_POLICY_MODES.includes(source.mode)
    ? source.mode
    : 'strict';
  return {
    mode,
    timeoutSeconds: clampTimeoutSeconds(source.timeoutSeconds),
    maxModelCalls: cappedPositiveInt(source.maxModelCalls, BUDGET_DEFAULTS.MAX_MODEL_CALLS),
    maxToolCalls: cappedPositiveInt(source.maxToolCalls, BUDGET_DEFAULTS.MAX_TOOL_CALLS),
    grants: normalizeGrants(source.grants),
    runtimeReady: source.runtimeReady === true
  };
}

/**
 * Validates a configured option cap. Returns undefined when omitted.
 * @param {unknown} value
 * @param {string} name
 * @returns {number | undefined}
 */
export function validateBudgetOption(value, name) {
  if (value === undefined || value === null) {
    return undefined;
  }
  if (typeof value !== 'number' || !Number.isInteger(value) || value < 1) {
    throw new TypeError(`"${name}" must be a positive integer when provided`);
  }
  return value;
}

/**
 * Resolves effective per-turn caps from defaults, configured options, and native policy.
 * Options and policy can only lower the defaults (24 model calls / 16 execution calls).
 * @param {unknown} policy
 * @param {{ maxModelCalls?: number, maxToolCalls?: number }} [options]
 * @returns {{ maxModelCalls: number, maxToolCalls: number, timeoutSeconds: number, mode: string, runtimeReady: boolean, policy: object }}
 */
export function resolveTurnBudget(policy, options = {}) {
  const normalized = normalizePolicy(policy);
  const source = isPlainObject(options) ? options : {};
  const optionModel = cappedPositiveInt(source.maxModelCalls, BUDGET_DEFAULTS.MAX_MODEL_CALLS);
  const optionTool = cappedPositiveInt(source.maxToolCalls, BUDGET_DEFAULTS.MAX_TOOL_CALLS);
  return {
    maxModelCalls: Math.min(optionModel, normalized.maxModelCalls),
    maxToolCalls: Math.min(optionTool, normalized.maxToolCalls),
    timeoutSeconds: normalized.timeoutSeconds,
    mode: normalized.mode,
    runtimeReady: normalized.runtimeReady,
    policy: deepClone(normalized)
  };
}
