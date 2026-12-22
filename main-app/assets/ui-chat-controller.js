// Miuin preview05 — DOM-free chat/session/turn controller (ESM)
// Owns portable session state, history persistence, agent lifecycle, streaming text accumulation,
// tool event feed, branching and turn lifecycle. Views subscribe to events and render; no DOM here.

import { createStore, safeErrorMessage } from './ui-observe.js';
import { createAgent } from './agent.js';
import {
  run,
  linux,
  askModel,
  cancel as cancelBridge,
  isModelBridgeAvailable,
} from './bridge.js';
import { loadHistory, saveHistory } from './history.js';
import {
  HISTORY_LIMITS,
  createSessionId,
  deriveSessionTitle,
  deriveBranchTitle,
  normalizeLoadedStore,
  extractCompletedPairs,
  buildPersistableStore,
} from './ui-session-model.js';
import { sanitizeSources, sanitizeServerWeb, webRouteFlags } from './ui-preview06-adapters.js';

const LOCAL_COMMAND_RE = /^\/(linux|python|files)(?=\s|$)/i;

/**
 * Classify explicit deterministic local commands (`/linux`, `/python`, `/files`).
 * These never call the model and are never automatically replayed.
 * @param {unknown} text
 * @returns {'linux'|'python'|'files'|null}
 */
export function getLocalCommandKind(text) {
  if (typeof text !== 'string') return null;
  const match = LOCAL_COMMAND_RE.exec(text.trim());
  return match ? match[1].toLowerCase() : null;
}

export function isLocalCommand(text) {
  return getLocalCommandKind(text) !== null;
}

export function isLinuxLikeCommand(text) {
  return typeof text === 'string' && /^\s*\/linux(?:\s|$)/i.test(text);
}

function normalizeModelStatus(st) {
  return {
    ready: Boolean(st && st.ready),
    enabled: Boolean(st && st.enabled),
    hasKey: Boolean(st && st.hasKey),
    model: st && typeof st.model === 'string' ? st.model.trim() : '',
    host: st && typeof st.host === 'string' ? st.host.trim() : '',
  };
}

export function createChatController(options = {}) {
  const toolClient = options.toolClient || null;
  const beforeTurn = typeof options.beforeTurn === 'function' ? options.beforeTurn : null;
  const getEffectivePreferences =
    typeof options.getEffectivePreferences === 'function' ? options.getEffectivePreferences : null;
  const getRuntimeReady =
    typeof options.getRuntimeReady === 'function' ? options.getRuntimeReady : () => false;
  const getWebState =
    typeof options.getWebState === 'function' ? options.getWebState : null;
  const getWebEnabled =
    typeof options.getWebEnabled === 'function' ? options.getWebEnabled : () => false;
  const getNativeWeb =
    typeof options.getNativeWeb === 'function' ? options.getNativeWeb : () => false;
  const agentFactory =
    typeof options.agentFactory === 'function' ? options.agentFactory : createAgent;
  const askModelFn =
    typeof options.askModelFn === 'function' ? options.askModelFn : askModel;
  const hasModelBridgeFn =
    typeof options.hasModelBridge === 'function'
      ? options.hasModelBridge
      : () => {
          try {
            return isModelBridgeAvailable();
          } catch (_) {
            return false;
          }
        };

  const listeners = new Set();
  function subscribe(listener) {
    if (typeof listener !== 'function') return () => {};
    listeners.add(listener);
    return () => listeners.delete(listener);
  }
  function emit(event) {
    for (const listener of Array.from(listeners)) {
      try {
        listener(event);
      } catch (_) {
        // Views must never break controller state transitions.
      }
    }
  }

  const store = createStore({
    sessions: [],
    activeSessionId: '',
    historyReady: false,
    historyLoadFailed: false,
    busy: false,
    busyKind: '',
    activeTurnId: 0,
    agentMode: 'offline',
  });

  let sessions = [];
  let activeSessionId = '';
  let historyReady = false;
  let historyLoadFailed = false;
  let historyLoadSeq = 0;

  let agent = null;
  let agentEpoch = 0;
  let pendingAgentRebuild = false;
  let chatBusy = false;
  let chatBusyKind = '';
  let chatEpoch = 0;
  let turnSeq = 0;
  let activeTurnSeq = 0;
  let activeStream = null; // { epoch, turnSeq, text }
  let activeReasoning = null; // { epoch, turnSeq, text }
  let activeSources = null; // { epoch, turnSeq, list }
  let activeServerWeb = null; // { epoch, turnSeq, counts }

  let modelState = normalizeModelStatus(null);
  let hasInitializedModelStatus = false;
  let activeModelTargetKey = 'offline';

  function publish() {
    store.setState((prev) => ({
      ...prev,
      sessions,
      activeSessionId,
      historyReady,
      historyLoadFailed,
      busy: chatBusy,
      busyKind: chatBusyKind,
      activeTurnId: activeTurnSeq,
      agentMode: agent && agent.__mode ? agent.__mode : 'offline',
    }));
  }

  function hasModelBridge() {
    try {
      return Boolean(hasModelBridgeFn());
    } catch (_) {
      return false;
    }
  }

  function getModelTargetKey(st) {
    if (!st || !st.ready || !hasModelBridge()) return 'offline';
    const host = typeof st.host === 'string' ? st.host.trim().toLowerCase() : '';
    return `online:${host}`;
  }

  function getActiveSession() {
    return sessions.find((s) => s.id === activeSessionId) || null;
  }

  function getActiveSessionId() {
    return activeSessionId;
  }

  function isCurrent(epoch, turn, sessionId) {
    return epoch === chatEpoch && turn === activeTurnSeq && activeSessionId === sessionId;
  }

  // ==================== Streaming & Tool Events ====================
  function clearActiveStream() {
    if (!activeStream) return;
    activeStream.text = '';
    const turnId = activeStream.turnSeq;
    emit({ type: 'stream-clear', turnId });
  }

  function appendStreamDelta(expectedEpoch, expectedTurn, delta) {
    if (
      !activeStream ||
      activeStream.epoch !== expectedEpoch ||
      activeStream.turnSeq !== expectedTurn
    ) {
      return;
    }
    if (typeof delta !== 'string' || delta.length === 0) return;
    activeStream.text += delta;
    emit({ type: 'stream', turnId: activeStream.turnSeq, text: activeStream.text });
  }

  function appendReasoningDelta(expectedEpoch, expectedTurn, delta) {
    if (
      !activeReasoning ||
      activeReasoning.epoch !== expectedEpoch ||
      activeReasoning.turnSeq !== expectedTurn
    ) {
      return;
    }
    if (typeof delta !== 'string' || delta.length === 0) return;
    activeReasoning.text += delta;
    emit({ type: 'reasoning', turnId: activeReasoning.turnSeq, text: activeReasoning.text });
  }

  function emitSourcesUpdate() {
    const list =
      activeSources && activeSources.epoch === chatEpoch && activeSources.turnSeq === activeTurnSeq
        ? activeSources.list.slice()
        : [];
    const serverWeb =
      activeServerWeb &&
      activeServerWeb.epoch === chatEpoch &&
      activeServerWeb.turnSeq === activeTurnSeq &&
      activeServerWeb.counts
        ? { ...activeServerWeb.counts }
        : null;
    if (list.length === 0 && !serverWeb) return;
    emit({ type: 'sources', turnId: activeTurnSeq, sources: list, serverWeb });
  }

  function handleSourcesEvent(boundEpoch, rawSources) {
    if (boundEpoch !== chatEpoch) return;
    if (!activeSources || activeSources.epoch !== boundEpoch || activeSources.turnSeq !== activeTurnSeq) {
      return;
    }
    const clean = sanitizeSources(rawSources);
    if (clean.length === 0) return;
    const merged = sanitizeSources([...activeSources.list, ...clean]);
    activeSources.list = merged;
    emitSourcesUpdate();
  }

  function handleServerWebEvent(boundEpoch, rawServerWeb) {
    if (boundEpoch !== chatEpoch) return;
    if (
      !activeServerWeb ||
      activeServerWeb.epoch !== boundEpoch ||
      activeServerWeb.turnSeq !== activeTurnSeq
    ) {
      return;
    }
    const clean = sanitizeServerWeb(rawServerWeb);
    if (!clean) return;
    const prev = activeServerWeb.counts || { search: 0, fetch: 0, failed: 0 };
    activeServerWeb.counts = {
      search: prev.search + clean.search,
      fetch: prev.fetch + clean.fetch,
      failed: prev.failed + clean.failed,
    };
    emitSourcesUpdate();
  }

  function createNativeModelAdapter(boundEpoch) {
    return async function nativeModel({ messages, tools, onReasoning: agentOnReasoning } = {}) {
      const boundTurn = activeTurnSeq;
      let sawDirectReasoning = false;
      const hadPriorReasoning = Boolean(
        activeReasoning &&
          activeReasoning.epoch === boundEpoch &&
          activeReasoning.turnSeq === boundTurn &&
          activeReasoning.text.length > 0
      );
      let separatedStep = !hadPriorReasoning;

      const pushReasoning = (chunk) => {
        if (boundEpoch !== chatEpoch || boundTurn !== activeTurnSeq) return;
        if (typeof chunk !== 'string' || chunk.length === 0) return;
        if (!separatedStep) {
          separatedStep = true;
          appendReasoningDelta(boundEpoch, boundTurn, '\n\n');
        }
        appendReasoningDelta(boundEpoch, boundTurn, chunk);
        if (typeof agentOnReasoning === 'function') {
          try {
            agentOnReasoning(chunk);
          } catch (_) {
            // Observer errors must not break model calls.
          }
        }
      };

      const onReasoning = (text) => {
        sawDirectReasoning = true;
        pushReasoning(text);
      };

      const onEvent = (ev) => {
        if (boundEpoch !== chatEpoch || boundTurn !== activeTurnSeq) return;
        if (!ev || typeof ev !== 'object') return;
        if (ev.type === 'delta' && typeof ev.text === 'string') {
          appendStreamDelta(boundEpoch, boundTurn, ev.text);
        } else if (ev.type === 'reasoning' && typeof ev.text === 'string' && !sawDirectReasoning) {
          pushReasoning(ev.text);
        }
      };

      const response = await askModelFn(messages, tools, onEvent, { onReasoning });
      if (
        boundEpoch === chatEpoch &&
        boundTurn === activeTurnSeq &&
        response &&
        typeof response.reasoning === 'string' &&
        response.reasoning.trim().length > 0 &&
        !sawDirectReasoning &&
        (!activeReasoning || activeReasoning.text.length === 0)
      ) {
        pushReasoning(response.reasoning);
      }
      if (
        boundEpoch === chatEpoch &&
        boundTurn === activeTurnSeq &&
        response &&
        typeof response === 'object'
      ) {
        if (Array.isArray(response.sources) && response.sources.length > 0) {
          handleSourcesEvent(boundEpoch, response.sources);
        }
        if (response.serverWeb && typeof response.serverWeb === 'object') {
          handleServerWebEvent(boundEpoch, response.serverWeb);
        }
      }
      if (
        boundEpoch === chatEpoch &&
        boundTurn === activeTurnSeq &&
        response &&
        Array.isArray(response.toolCalls) &&
        response.toolCalls.length > 0
      ) {
        clearActiveStream();
      }
      return response;
    };
  }

  function handleToolEvent(boundEpoch, ev) {
    if (boundEpoch !== chatEpoch) return;
    if (!ev || typeof ev !== 'object') return;
    emit({ type: 'tool', turnId: activeTurnSeq, ev });
  }

  function readEffectivePrefs(sessionId) {
    if (!getEffectivePreferences) return null;
    try {
      const eff = getEffectivePreferences(sessionId || '');
      return eff && typeof eff === 'object' ? { ...eff } : null;
    } catch (_) {
      return null;
    }
  }

  function resolveWebRoute() {
    if (getWebState) {
      try {
        return webRouteFlags(getWebState());
      } catch (_) {
        return { webEnabled: false, nativeWeb: false };
      }
    }
    const nativeWeb = Boolean(getNativeWeb());
    const webEnabled = Boolean(getWebEnabled()) && !nativeWeb;
    return { webEnabled, nativeWeb };
  }

  /**
   * Constructs a fresh agent hydrated strictly from completed visible plain pairs
   * and current session-scoped preferences / runtimeReady / webEnabled / nativeWeb flags.
   */
  function rebuildAgentForSession(session) {
    agentEpoch += 1;
    pendingAgentRebuild = false;
    const boundEpoch = chatEpoch;
    const pairs = session ? extractCompletedPairs(session.messages) : [];
    const useModel = Boolean(modelState.ready && hasModelBridge());
    const runtimeReady = Boolean(getRuntimeReady());
    const { webEnabled, nativeWeb } = resolveWebRoute();
    const preferences = readEffectivePrefs(session ? session.id : '');

    const opts = {
      run,
      linux,
      history: pairs,
      onTool: (ev) => handleToolEvent(boundEpoch, ev),
      onSources: (sources) => handleSourcesEvent(boundEpoch, sources),
      runtimeReady,
      webEnabled,
      nativeWeb,
    };
    if (preferences) {
      opts.preferences = preferences;
    }
    if (useModel) {
      opts.model = createNativeModelAdapter(boundEpoch);
    }
    if (toolClient) {
      opts.toolClient = toolClient;
    }
    agent = agentFactory(opts);
    agent.__mode = useModel ? 'model' : 'offline';
    agent.__epoch = boundEpoch;
    agent.__runtimeReady = runtimeReady;
    agent.__webEnabled = webEnabled;
    agent.__nativeWeb = nativeWeb;
    publish();
    emit({
      type: 'agent-rebuilt',
      sessionId: session ? session.id : '',
      agentEpoch,
      runtimeReady,
      webEnabled,
      nativeWeb,
    });
  }

  function recreateAgent() {
    if (chatBusy) {
      pendingAgentRebuild = true;
      return false;
    }
    rebuildAgentForSession(getActiveSession());
    return true;
  }

  // ==================== Cancellation ====================
  function cancelAll() {
    try {
      Promise.resolve(cancelBridge()).catch(() => {});
    } catch (_) {
      // Ignore bridge cancel errors.
    }
    if (toolClient && typeof toolClient.cancel === 'function') {
      try {
        Promise.resolve(toolClient.cancel()).catch(() => {});
      } catch (_) {
        // Ignore tool client cancel errors.
      }
    }
  }

  async function cancelActive() {
    const tasks = [];
    try {
      tasks.push(Promise.resolve(cancelBridge()));
    } catch (_) {
      // Ignore.
    }
    if (toolClient && typeof toolClient.cancel === 'function') {
      try {
        tasks.push(Promise.resolve(toolClient.cancel()));
      } catch (_) {
        // Ignore.
      }
    }
    if (tasks.length === 0) return false;
    try {
      const results = await Promise.allSettled(tasks);
      return results.some((r) => r.status === 'fulfilled' && r.value === true);
    } catch (_) {
      return false;
    }
  }

  function abortInFlight() {
    chatEpoch += 1;
    turnSeq += 1;
    activeTurnSeq = turnSeq;
    const wasBusy = chatBusy;
    if (chatBusy) {
      activeStream = null;
      activeReasoning = null;
      activeSources = null;
      activeServerWeb = null;
      chatBusy = false;
      chatBusyKind = '';
      cancelAll();
    }
    emit({ type: 'aborted', wasBusy, turnId: activeTurnSeq });
    if (wasBusy) {
      publish();
      emit({ type: 'busy', busy: false, kind: '' });
    }
  }

  // ==================== History Persistence & Sessions ====================
  async function persistHistory() {
    if (!historyReady || historyLoadFailed) return;
    const payload = buildPersistableStore(sessions, activeSessionId);
    try {
      await saveHistory(payload);
    } catch (err) {
      const msg = err && err.message ? err.message : '保存对话历史失败。';
      emit({ type: 'notice', text: msg, tone: 'warn', autoHideMs: 4500 });
    }
  }

  function startNewChat(opts = {}) {
    const silent = opts.silent === true;
    const skipPersist = opts.skipPersist === true;
    abortInFlight();

    const current = getActiveSession();
    if (current && current.messages.length === 0) {
      rebuildAgentForSession(current);
      publish();
      emit({ type: 'session', reason: 'new-reuse', sessionId: current.id, silent });
      return current;
    }

    const draft = {
      id: createSessionId(),
      title: '新对话',
      updatedAt: Date.now(),
      messages: [],
    };
    sessions.unshift(draft);
    activeSessionId = draft.id;

    rebuildAgentForSession(draft);
    publish();
    emit({ type: 'session', reason: 'new', sessionId: draft.id, silent });
    if (!skipPersist) {
      persistHistory();
    }
    return draft;
  }

  function switchToSession(sessionId) {
    if (sessionId === activeSessionId) return false;
    const target = sessions.find((s) => s.id === sessionId);
    if (!target) return false;

    abortInFlight();
    sessions = sessions.filter((s) => s.id === target.id || s.messages.length > 0);
    activeSessionId = target.id;

    rebuildAgentForSession(target);
    publish();
    emit({ type: 'session', reason: 'switch', sessionId: target.id });
    persistHistory();
    return true;
  }

  function deleteSessionById(sessionId) {
    const idx = sessions.findIndex((s) => s.id === sessionId);
    if (idx === -1) return false;

    const deletingActive = sessionId === activeSessionId;
    if (deletingActive) {
      abortInFlight();
    }

    sessions.splice(idx, 1);
    if (deletingActive) {
      const nextSaved = sessions.find((s) => s.messages.length > 0);
      if (nextSaved) {
        activeSessionId = nextSaved.id;
        rebuildAgentForSession(nextSaved);
        publish();
        emit({
          type: 'session',
          reason: 'delete-switch',
          sessionId: nextSaved.id,
          removedId: sessionId,
        });
      } else {
        activeSessionId = '';
        publish();
        startNewChat({ silent: true, skipPersist: true });
      }
    } else {
      publish();
      emit({ type: 'session', reason: 'delete', sessionId: activeSessionId, removedId: sessionId });
    }
    persistHistory();
    return true;
  }

  function forkSessionAtPrefix(sourceSession, prefixLength, branchHintText) {
    abortInFlight();

    const prefixMessages = sourceSession.messages
      .slice(0, Math.max(0, prefixLength))
      .map((m) => ({ role: m.role, text: m.text }));

    const forked = {
      id: createSessionId(),
      title: deriveBranchTitle(sourceSession.title, branchHintText),
      updatedAt: Date.now(),
      messages: prefixMessages,
    };

    sessions = sessions.filter((s) => s.messages.length > 0);
    sessions.unshift(forked);
    const removedIds = [];
    if (sessions.length > HISTORY_LIMITS.MAX_SESSIONS) {
      const removed = sessions.splice(HISTORY_LIMITS.MAX_SESSIONS);
      for (const r of removed) removedIds.push(r.id);
    }

    activeSessionId = forked.id;
    rebuildAgentForSession(forked);
    publish();
    emit({
      type: 'session',
      reason: 'fork',
      sessionId: forked.id,
      sourceId: sourceSession.id,
      prefixLength: prefixMessages.length,
      removedIds,
    });
    if (forked.messages.length > 0) {
      persistHistory();
    }
    return forked;
  }

  function initHistory() {
    historyLoadSeq += 1;
    const seq = historyLoadSeq;
    return (async () => {
      try {
        const raw = await loadHistory();
        if (seq !== historyLoadSeq) return;
        const loaded = normalizeLoadedStore(raw);
        historyReady = true;
        historyLoadFailed = false;

        // Preserve any messages the user may have already sent while history was loading.
        const inFlightNonEmpty = sessions.filter((s) => s.messages.length > 0);
        if (inFlightNonEmpty.length > 0) {
          const merged = [...inFlightNonEmpty];
          const existingIds = new Set(merged.map((s) => s.id));
          for (const s of loaded.sessions) {
            if (!existingIds.has(s.id)) merged.push(s);
          }
          merged.sort((a, b) => b.updatedAt - a.updatedAt);
          sessions = merged.slice(0, HISTORY_LIMITS.MAX_SESSIONS);
          publish();
          emit({ type: 'session', reason: 'history-merged', sessionId: activeSessionId });
          emit({ type: 'history', ready: true, failed: false });
          persistHistory();
          return;
        }

        sessions = loaded.sessions;
        if (loaded.activeId && sessions.some((s) => s.id === loaded.activeId)) {
          activeSessionId = loaded.activeId;
          const active = getActiveSession();
          rebuildAgentForSession(active);
          publish();
          emit({ type: 'session', reason: 'history-loaded', sessionId: activeSessionId });
        } else {
          activeSessionId = '';
          publish();
          startNewChat({ silent: true, skipPersist: true });
        }
        publish();
        emit({ type: 'history', ready: true, failed: false });
      } catch (_) {
        if (seq !== historyLoadSeq) return;
        // Load failure MUST NOT overwrite existing persisted history.
        historyReady = false;
        historyLoadFailed = true;
        publish();
        emit({
          type: 'notice',
          text: '本地对话历史读取失败，当前使用临时会话，不会覆盖已有记录。',
          tone: 'warn',
          autoHideMs: 6000,
        });
        emit({ type: 'session', reason: 'history-failed', sessionId: activeSessionId });
      }
    })();
  }

  // ==================== Chat Submission ====================
  async function submit(text, file) {
    if (chatBusy) {
      return { status: 'busy' };
    }
    const trimmed = typeof text === 'string' ? text.trim() : '';
    if (!trimmed) {
      return { status: 'empty' };
    }

    let sess = getActiveSession();
    if (!sess) {
      sess = startNewChat({ silent: true });
    }
    if (!agent) {
      rebuildAgentForSession(sess);
    }

    const reqEpoch = chatEpoch;
    turnSeq += 1;
    activeTurnSeq = turnSeq;
    const reqTurn = activeTurnSeq;
    const reqSessionId = sess.id;
    const localKind = getLocalCommandKind(trimmed);
    const isLocal = Boolean(localKind);
    const fileSnapshot =
      !isLocal &&
      file &&
      typeof file === 'object' &&
      typeof file.name === 'string' &&
      typeof file.text === 'string'
        ? { name: file.name, text: file.text }
        : null;
    const busyKind = isLocal ? `local-${localKind}` : 'chat';

    chatBusy = true;
    chatBusyKind = busyKind;
    activeStream = { epoch: reqEpoch, turnSeq: reqTurn, text: '' };
    activeReasoning = { epoch: reqEpoch, turnSeq: reqTurn, text: '' };
    activeSources = { epoch: reqEpoch, turnSeq: reqTurn, list: [] };
    activeServerWeb = { epoch: reqEpoch, turnSeq: reqTurn, counts: null };
    publish();
    emit({ type: 'busy', busy: true, kind: busyKind });
    emit({
      type: 'turn-start',
      turnId: reqTurn,
      sessionId: reqSessionId,
      isLocal,
      localKind,
      trimmed,
      fileSnapshot,
      modelReady: Boolean(modelState.ready && hasModelBridge()),
    });

    let succeeded = false;
    let failureMessage = '';
    let failureCancelled = false;

    try {
      if (beforeTurn) {
        try {
          await beforeTurn(reqSessionId);
        } catch (_) {
          // Session sync is best-effort; native still enforces policy per tool call.
        }
      }
      if (!isCurrent(reqEpoch, reqTurn, reqSessionId)) {
        return { status: 'stale' };
      }

      const result = await agent.send(trimmed, fileSnapshot);
      if (!isCurrent(reqEpoch, reqTurn, reqSessionId)) {
        return { status: 'stale' };
      }

      if (!result || typeof result !== 'object') {
        failureMessage = '收到无效回复，原文已保留，请手动重试。';
      } else if (result.status === 'ok') {
        succeeded = true;
        clearActiveStream();

        const replyText = typeof result.text === 'string' ? result.text : '';
        const wasEmpty = sess.messages.length === 0;
        const userIdx = sess.messages.length;
        sess.messages.push({ role: 'user', text: trimmed });
        const assistantIdx = sess.messages.length;
        sess.messages.push({ role: 'assistant', text: replyText });

        let droppedCount = 0;
        if (sess.messages.length > HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION) {
          droppedCount = sess.messages.length - HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION;
          sess.messages.splice(0, droppedCount);
        }

        if (wasEmpty || !sess.title || sess.title === '新对话') {
          sess.title = deriveSessionTitle(trimmed, '新对话');
        }
        sess.updatedAt = Date.now();

        sessions.sort((a, b) => b.updatedAt - a.updatedAt);
        const removedIds = [];
        if (sessions.length > HISTORY_LIMITS.MAX_SESSIONS) {
          const removed = sessions.splice(HISTORY_LIMITS.MAX_SESSIONS);
          for (const r of removed) removedIds.push(r.id);
        }

        const turnReasoning =
          activeReasoning && activeReasoning.epoch === reqEpoch && activeReasoning.turnSeq === reqTurn
            ? activeReasoning.text
            : '';
        const turnSources =
          activeSources && activeSources.epoch === reqEpoch && activeSources.turnSeq === reqTurn
            ? activeSources.list.slice()
            : [];
        const turnServerWeb =
          activeServerWeb &&
          activeServerWeb.epoch === reqEpoch &&
          activeServerWeb.turnSeq === reqTurn &&
          activeServerWeb.counts
            ? { ...activeServerWeb.counts }
            : null;

        persistHistory();
        emit({
          type: 'turn-end',
          succeeded: true,
          stale: false,
          turnId: reqTurn,
          sessionId: reqSessionId,
          result,
          trimmed,
          fileSnapshot,
          userIdx,
          assistantIdx,
          droppedCount,
          removedIds,
          isLocal,
          localKind,
          reasoning: turnReasoning,
          sources: turnSources,
          serverWeb: turnServerWeb,
        });
        publish();
        return { status: 'ok' };
      } else {
        failureMessage =
          typeof result.text === 'string' && result.text.trim().length > 0
            ? result.text.trim()
            : '本次请求未完成，原文已保留，请手动重试。';
        failureCancelled = /已取消|已停止/.test(failureMessage);
      }
    } catch (err) {
      if (!isCurrent(reqEpoch, reqTurn, reqSessionId)) {
        return { status: 'stale' };
      }
      failureMessage =
        err && typeof err.message === 'string' && err.message.trim().length > 0
          ? err.message.trim()
          : '执行过程发生错误，原文已保留，请手动重试。';
      failureCancelled = Boolean(err && err.cancelled);
    } finally {
      if (isCurrent(reqEpoch, reqTurn, reqSessionId)) {
        if (activeStream && activeStream.turnSeq === reqTurn) {
          clearActiveStream();
          activeStream = null;
        }
        if (activeReasoning && activeReasoning.turnSeq === reqTurn) {
          activeReasoning = null;
        }
        if (activeSources && activeSources.turnSeq === reqTurn) {
          activeSources = null;
        }
        if (activeServerWeb && activeServerWeb.turnSeq === reqTurn) {
          activeServerWeb = null;
        }
        if (!succeeded) {
          emit({
            type: 'turn-end',
            succeeded: false,
            stale: false,
            cancelled: failureCancelled,
            message: failureMessage || safeErrorMessage(null, '执行过程发生错误，原文已保留，请手动重试。'),
            turnId: reqTurn,
            sessionId: reqSessionId,
            trimmed,
            isLocal,
            localKind,
          });
        }
        chatBusy = false;
        chatBusyKind = '';
        if (pendingAgentRebuild) {
          rebuildAgentForSession(getActiveSession());
        } else {
          publish();
        }
        emit({ type: 'busy', busy: false, kind: '' });
      }
    }

    if (succeeded) return { status: 'ok' };
    return { status: failureCancelled ? 'cancelled' : 'error', message: failureMessage };
  }

  // ==================== Model Status ====================
  function applyModelStatus(rawStatus) {
    const prevTargetKey = activeModelTargetKey;
    const prevModelName = modelState.model;
    modelState = normalizeModelStatus(rawStatus);

    const nextTargetKey = getModelTargetKey(modelState);
    const hostChanged = hasInitializedModelStatus && nextTargetKey !== prevTargetKey;
    const modelChangedSameHost =
      hasInitializedModelStatus && !hostChanged && modelState.model !== prevModelName;
    hasInitializedModelStatus = true;
    activeModelTargetKey = nextTargetKey;

    const active = getActiveSession();
    if (hostChanged && (chatBusy || (active && active.messages.length > 0))) {
      // Safety invariant: Model config host change NEVER silently sends prior context to a different host.
      startNewChat({ silent: true });
      const targetDesc = modelState.ready
        ? modelState.host || modelState.model || '新模型服务'
        : '离线模式';
      emit({
        type: 'notice',
        text: `模型服务已切换为 ${targetDesc}，已自动开启空白新对话，避免将先前内容发送到新服务商；原对话已保存在历史记录中。`,
        tone: 'warn',
        autoHideMs: 6500,
      });
      return { hostChanged: true };
    }

    const desiredMode = modelState.ready && hasModelBridge() ? 'model' : 'offline';
    if (!agent || hostChanged || modelChangedSameHost || agent.__mode !== desiredMode) {
      if (chatBusy) {
        abortInFlight();
      }
      rebuildAgentForSession(active);
    }
    return { hostChanged: false };
  }

  function getModelMode() {
    return modelState.ready && hasModelBridge() ? 'model' : 'offline';
  }

  return {
    store,
    subscribe,
    getState: store.getState,
    getActiveSession,
    getActiveSessionId,
    getModelMode,
    applyModelStatus,
    recreateAgent,
    init: initHistory,
    startNewChat,
    switchToSession,
    deleteSessionById,
    forkSessionAtPrefix,
    abortInFlight,
    cancelActive,
    submit,
    persistHistory,
  };
}
