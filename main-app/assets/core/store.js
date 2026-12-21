/**
 * Lightweight non-DOM observable state/event store.
 * Keeps UI state, session state, and event listeners independent from rendering.
 * Runtime-agnostic standard ESM.
 */

import { deepClone, isPlainObject } from './protocol.js';

/**
 * Creates an isolated observable store holding a plain-object state.
 * Subscribers receive deep-cloned (state, previous) snapshots; listener errors are isolated.
 * @param {object} [initialState]
 * @returns {{ getState: Function, setState: Function, patch: Function, subscribe: Function, reset: Function, listenerCount: Function }}
 */
export function createStore(initialState = {}) {
  if (!isPlainObject(initialState)) {
    throw new TypeError('Store initial state must be a plain object');
  }
  const seed = deepClone(initialState);
  let state = deepClone(seed);
  const listeners = new Set();

  function getState() {
    return deepClone(state);
  }

  function setState(nextOrUpdater) {
    const nextInput = typeof nextOrUpdater === 'function'
      ? nextOrUpdater(deepClone(state))
      : nextOrUpdater;
    if (!isPlainObject(nextInput)) {
      throw new TypeError('Store state must be a plain object');
    }
    const previous = state;
    state = deepClone(nextInput);
    for (const listener of Array.from(listeners)) {
      try {
        listener(deepClone(state), deepClone(previous));
      } catch (_) {
        // Listener failures must never corrupt store state or other listeners.
      }
    }
    return getState();
  }

  function patch(partial) {
    if (!isPlainObject(partial)) {
      throw new TypeError('Store patch must be a plain object');
    }
    const next = deepClone(state);
    for (const key of Object.keys(partial)) {
      Object.defineProperty(next, key, {
        value: deepClone(partial[key]),
        enumerable: true,
        writable: true,
        configurable: true
      });
    }
    return setState(next);
  }

  function subscribe(listener) {
    if (typeof listener !== 'function') {
      throw new TypeError('Store listener must be a function');
    }
    listeners.add(listener);
    let active = true;
    return function unsubscribe() {
      if (!active) return false;
      active = false;
      return listeners.delete(listener);
    };
  }

  function reset() {
    return setState(deepClone(seed));
  }

  function listenerCount() {
    return listeners.size;
  }

  return Object.freeze({
    getState,
    setState,
    patch,
    subscribe,
    reset,
    listenerCount
  });
}
