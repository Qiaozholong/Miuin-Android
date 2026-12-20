/**
 * Explicit in-memory tool registry.
 * Reused from Miuin 0.8.0-beta miuin-harness/src/core/registry.mjs (MIT).
 * Adapted from mini-harness src/tools/registry.mjs with all filesystem scanning
 * and dynamic loading removed.
 * Runtime-agnostic standard ESM.
 */

import { deepClone, isPlainObject, sanitizeErrorMessage } from './protocol.js';

const DEFAULT_PARAMETERS_SCHEMA = Object.freeze({
  type: 'object',
  properties: {}
});

/**
 * Validates and normalizes a single tool definition.
 * @param {object} spec
 * @returns {{ name: string, description: string, parameters: object, validate: Function, execute: Function }}
 */
export function defineTool(spec) {
  if (!isPlainObject(spec)) {
    throw new TypeError('Tool definition must be a plain object');
  }

  if (typeof spec.name !== 'string' || spec.name.trim().length === 0) {
    throw new TypeError('Tool definition requires a non-empty string "name"');
  }

  if (spec.description !== undefined && typeof spec.description !== 'string') {
    throw new TypeError(`Tool "${spec.name}" field "description" must be a string`);
  }

  let parameters = deepClone(DEFAULT_PARAMETERS_SCHEMA);
  if (spec.parameters !== undefined) {
    if (!isPlainObject(spec.parameters)) {
      throw new TypeError(`Tool "${spec.name}" field "parameters" must be a plain object`);
    }
    parameters = deepClone(spec.parameters);
  }

  if (typeof spec.validate !== 'function') {
    throw new TypeError(`Tool "${spec.name}" field "validate" must be a function`);
  }

  if (typeof spec.execute !== 'function') {
    throw new TypeError(`Tool "${spec.name}" requires an "execute" function`);
  }

  return {
    name: spec.name,
    description: spec.description ?? '',
    parameters,
    validate: spec.validate,
    execute: spec.execute
  };
}

/**
 * Creates an explicit in-memory registry from a list of tool definitions.
 * @param {Array<object> | object} [tools]
 */
const registries = new WeakSet();
export function createToolRegistry(tools = []) {
  if (registries.has(tools)) return tools;

  if (!Array.isArray(tools)) {
    throw new TypeError('tools must be an array of tool definitions');
  }

  const entries = new Map();

  for (const rawTool of tools) {
    const tool = defineTool(rawTool);
    if (entries.has(tool.name)) {
      throw new Error(`Duplicate tool name "${tool.name}" in registry`);
    }
    entries.set(tool.name, Object.freeze(tool));
  }

  /**
   * Checks whether a tool is registered.
   * @param {string} name
   * @returns {boolean}
   */
  function has(name) {
    return entries.has(name);
  }

  /**
   * Retrieves the internal tool entry (host-side only; never pass to model).
   * @param {string} name
   */
  function get(name) {
    return entries.get(name);
  }

  /**
   * Lists registered tool names in registration order.
   * @returns {string[]}
   */
  function names() {
    return Array.from(entries.keys());
  }

  /**
   * Produces a deep-cloned, model-safe array of tool descriptors.
   * Contains strictly { name, description, parameters }; excludes execute/validate.
   * @returns {Array<{ name: string, description: string, parameters: object }>}
   */
  function describe() {
    const list = [];
    for (const tool of entries.values()) {
      list.push({
        name: tool.name,
        description: tool.description,
        parameters: deepClone(tool.parameters)
      });
    }
    return list;
  }

  /**
   * Runs a tool's own argument validator against a cloned args object.
   * Accepts boolean or { ok: boolean, message?: string } return forms.
   * @param {{ name: string, validate: Function }} tool
   * @param {unknown} args
   * @returns {{ ok: true } | { ok: false, message: string }}
   */
  function validateArgs(tool, args) {
    if (!isPlainObject(args)) {
      return { ok: false, message: 'Tool arguments must be a plain object' };
    }

    if (typeof tool.validate !== 'function') {
      return { ok: false, message: 'Missing validator' };
    }

    try {
      const verdict = tool.validate(deepClone(args));
      if (verdict === true) {
        return { ok: true };
      }
      if (verdict === false) {
        return { ok: false, message: `Invalid arguments for tool "${tool.name}"` };
      }
      if (isPlainObject(verdict) && typeof verdict.ok === 'boolean') {
        if (verdict.ok) {
          return { ok: true };
        }
        return {
          ok: false,
          message: sanitizeErrorMessage(
            verdict.message,
            `Invalid arguments for tool "${tool.name}"`
          )
        };
      }
      return {
        ok: false,
        message: `Tool "${tool.name}" validator returned an invalid result`
      };
    } catch (err) {
      return {
        ok: false,
        message: sanitizeErrorMessage(err, `Validation error for tool "${tool.name}"`)
      };
    }
  }

  const registry = {
    has,
    get,
    names,
    describe,
    validateArgs
  };
  registries.add(registry);
  return Object.freeze(registry);
}
