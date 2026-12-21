// Miuin preview05 — DOM-free tools controller (policy, session sync, task progress) (ESM)
// Owns the shared tool client lifecycle and observable tool state. Views only render this state;
// policy enforcement, validation and approvals remain native-side.

import { createToolClient } from './tools-api.js';
import { createStore, safeErrorMessage } from './ui-observe.js';
import { normalizePolicy } from './ui-tool-policy.js';

function sanitizeTodos(items) {
  if (!Array.isArray(items)) return [];
  const out = [];
  for (let i = 0; i < items.length; i += 1) {
    if (out.length >= 20) break;
    const item = items[i];
    if (!item || typeof item !== 'object') continue;
    const text =
      typeof item.text === 'string' ? item.text.replace(/\s+/g, ' ').trim().slice(0, 160) : '';
    if (!text) continue;
    const status =
      item.status === 'doing' ? 'doing' : item.status === 'done' ? 'done' : 'pending';
    out.push({ text, status });
  }
  return out;
}

function createUnavailableClient(message) {
  const fail = async () => {
    throw new Error(message || '工具服务不可用。');
  };
  return {
    call: fail,
    cancel: async () => false,
    policy: fail,
    subscribe: () => () => {},
  };
}

/**
 * @param {{ getSessionId?: () => string }} [options]
 */
export function createToolsController(options = {}) {
  const resolveSessionId = () => {
    try {
      const id = typeof options.getSessionId === 'function' ? options.getSessionId() : '';
      return typeof id === 'string' && id.trim().length > 0 ? id.trim() : 'draft';
    } catch (_) {
      return 'draft';
    }
  };

  let initError = '';
  let client;
  try {
    if (typeof createToolClient !== 'function') {
      throw new Error('工具客户端模块未提供 createToolClient。');
    }
    client = createToolClient(() => resolveSessionId());
  } catch (err) {
    initError = safeErrorMessage(err, '工具客户端初始化失败。');
    client = createUnavailableClient(initError);
  }
  if (!client || typeof client.call !== 'function') {
    initError = initError || '工具客户端初始化失败。';
    client = createUnavailableClient(initError);
  }

  const store = createStore({
    policy: null,
    policyLoaded: false,
    policyLoading: false,
    policyError: initError,
    policyManageBusy: false,
    activeSessionId: '',
    announcedSessionId: '',
    sessionError: '',
    todosBySession: {},
  });

  let unsubscribeClient = () => {};
  try {
    if (typeof client.subscribe === 'function') {
      const unsub = client.subscribe(handleClientEvent);
      if (typeof unsub === 'function') unsubscribeClient = unsub;
    }
  } catch (_) {
    // Missing event support must not break the UI; policy refresh still works.
  }

  let sessionSeq = 0;
  let inFlightId = '';
  let inFlightPromise = null;

  function applyPolicy(policy) {
    store.setState((prev) => ({
      ...prev,
      policy,
      policyLoaded: true,
      policyError: '',
    }));
  }

  function handleClientEvent(ev) {
    if (!ev || typeof ev !== 'object') return;
    if (ev.type === 'policy') {
      const norm = normalizePolicy(ev.policy);
      if (norm) applyPolicy(norm);
      return;
    }
    if (ev.type === 'todos') {
      const current = store.getState();
      const sessionId =
        typeof ev.sessionId === 'string' && ev.sessionId.trim().length > 0
          ? ev.sessionId.trim()
          : current.activeSessionId || resolveSessionId();
      const items = sanitizeTodos(ev.items);
      store.setState((prev) => ({
        ...prev,
        todosBySession: { ...prev.todosBySession, [sessionId]: items },
      }));
    }
  }

  async function refreshPolicy() {
    store.setState((prev) => ({ ...prev, policyLoading: true }));
    try {
      const raw = await client.policy();
      const norm = normalizePolicy(raw);
      if (!norm) {
        store.setState((prev) => ({
          ...prev,
          policyLoading: false,
          policyError: '宿主返回了无法识别的工具权限设置。',
        }));
        return null;
      }
      store.setState((prev) => ({
        ...prev,
        policy: norm,
        policyLoaded: true,
        policyLoading: false,
        policyError: '',
      }));
      return norm;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        policyLoading: false,
        policyError: safeErrorMessage(err, '无法读取工具权限设置。'),
      }));
      return null;
    }
  }

  async function managePolicy() {
    if (store.getState().policyManageBusy) {
      return { ok: false, error: '正在打开工具权限设置。' };
    }
    store.setState((prev) => ({ ...prev, policyManageBusy: true }));
    try {
      const raw = await client.call('manage_policy', {});
      const norm = normalizePolicy(raw);
      if (norm) {
        applyPolicy(norm);
        return { ok: true, policy: norm };
      }
      const refreshed = await refreshPolicy();
      return { ok: true, policy: refreshed };
    } catch (err) {
      const msg = safeErrorMessage(err, '无法打开工具权限设置。');
      store.setState((prev) => ({ ...prev, policyError: msg }));
      return { ok: false, error: msg };
    } finally {
      store.setState((prev) => ({ ...prev, policyManageBusy: false }));
    }
  }

  function setActiveSession(sessionId) {
    const id = typeof sessionId === 'string' ? sessionId : '';
    if (store.getState().activeSessionId === id) return;
    store.setState((prev) => ({ ...prev, activeSessionId: id }));
  }

  async function refreshTodos(sessionId) {
    const id =
      typeof sessionId === 'string' && sessionId
        ? sessionId
        : store.getState().activeSessionId || resolveSessionId();
    if (!id) return null;
    try {
      const res = await client.call('todo_list', {});
      if (res && Array.isArray(res.items)) {
        const currentId = store.getState().activeSessionId || resolveSessionId();
        if (currentId !== id) return null;
        const items = sanitizeTodos(res.items);
        store.setState((prev) => ({
          ...prev,
          todosBySession: { ...prev.todosBySession, [id]: items },
        }));
        return items;
      }
    } catch (_) {
      // Task progress is optional; legacy hosts without tool support stay silent.
    }
    return null;
  }

  /**
   * Notify native that the active session changed (switch/new) or before the first turn
   * of a new session. Coalesces duplicate in-flight calls for the same session id.
   * Never throws: legacy hosts degrade to "tools unavailable" without blocking chat.
   */
  function ensureSession(sessionId) {
    const id =
      typeof sessionId === 'string' && sessionId
        ? sessionId
        : store.getState().activeSessionId || resolveSessionId();
    if (!id) return Promise.resolve(false);
    if (store.getState().announcedSessionId === id) {
      if (store.getState().sessionError) {
        store.setState((prev) => ({ ...prev, sessionError: '' }));
      }
      return Promise.resolve(true);
    }
    if (inFlightPromise && inFlightId === id) {
      return inFlightPromise;
    }
    sessionSeq += 1;
    const seq = sessionSeq;
    inFlightId = id;
    let promise = null;
    promise = (async () => {
      try {
        await client.call('session_changed', {});
        if (seq === sessionSeq) {
          store.setState((prev) => ({
            ...prev,
            announcedSessionId: id,
            sessionError: '',
          }));
          refreshTodos(id);
        }
        return true;
      } catch (err) {
        if (seq === sessionSeq) {
          store.setState((prev) => ({
            ...prev,
            sessionError: safeErrorMessage(err, '切换工具会话失败。'),
          }));
        }
        return false;
      } finally {
        if (inFlightPromise === promise) {
          inFlightPromise = null;
          inFlightId = '';
        }
      }
    })();
    inFlightPromise = promise;
    return promise;
  }

  function getTodos(sessionId) {
    const state = store.getState();
    const id =
      typeof sessionId === 'string' && sessionId ? sessionId : state.activeSessionId;
    const items = id ? state.todosBySession[id] : null;
    return Array.isArray(items) ? items : [];
  }

  async function cancel() {
    try {
      if (typeof client.cancel === 'function') {
        return await client.cancel();
      }
    } catch (_) {
      // Best-effort cancellation.
    }
    return false;
  }

  async function init() {
    return refreshPolicy();
  }

  function dispose() {
    try {
      unsubscribeClient();
    } catch (_) {
      // Ignore.
    }
    unsubscribeClient = () => {};
  }

  return {
    client,
    store,
    subscribe: store.subscribe,
    getState: store.getState,
    init,
    refreshPolicy,
    managePolicy,
    setActiveSession,
    ensureSession,
    refreshTodos,
    getTodos,
    cancel,
    dispose,
  };
}
