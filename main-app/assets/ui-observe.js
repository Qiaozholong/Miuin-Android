// Miuin preview05 — DOM-free observable state store & safe error text helpers (ESM)
// Controllers own portable state; views subscribe and render. No DOM, no storage, no transport.

export function createStore(initialState) {
  let state = initialState && typeof initialState === 'object' ? { ...initialState } : {};
  const listeners = new Set();

  return {
    getState() {
      return state;
    },
    setState(patch) {
      if (typeof patch === 'function') {
        const next = patch(state);
        if (!next || typeof next !== 'object' || next === state) {
          return state;
        }
        state = next;
      } else if (patch && typeof patch === 'object') {
        state = { ...state, ...patch };
      } else {
        return state;
      }
      for (const listener of Array.from(listeners)) {
        try {
          listener(state);
        } catch (_) {
          // Observers must never break state transitions.
        }
      }
      return state;
    },
    subscribe(listener) {
      if (typeof listener !== 'function') {
        return () => {};
      }
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    listenerCount() {
      return listeners.size;
    },
  };
}

export function safeErrorMessage(err, fallback = '操作未完成，请稍后重试。') {
  let msg = '';
  if (err && typeof err.message === 'string') {
    msg = err.message;
  } else if (typeof err === 'string') {
    msg = err;
  }
  msg = msg.replace(/\s+/g, ' ').trim();
  if (!msg) {
    msg = fallback;
  }
  return msg.length > 240 ? `${msg.slice(0, 239)}…` : msg;
}

export function isCancelledError(err) {
  return Boolean(err && (err.cancelled === true || err.code === 'CANCELLED'));
}
