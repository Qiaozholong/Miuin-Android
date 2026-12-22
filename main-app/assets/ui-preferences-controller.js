// Miuin Android 0.9.0-preview06 — DOM-free assistant preferences & context controller (ESM)
// Manages explicit-save assistant settings (global prompt, presets CRUD/switch + JSON import/export,
// session instruction, context window, auto compact, manual summary, pin/exclude by index),
// live prompt & context previews, and web search indicator/actions. Zero DOM, zero Web Storage.

import { createStore, safeErrorMessage } from './ui-observe.js';
import {
  PREF_LIMITS,
  createPresetId,
  clampContextWindow,
  sanitizeIndexList,
  normalizeSessionPrefs,
  normalizePreferences,
  clonePreferences,
  serializePresetsJson,
  parsePresetsJson,
  normalizeWebState,
  webRouteFlags,
  createFallbackPreferencesApi,
  createFallbackContextApi,
} from './ui-preview06-adapters.js';

function stablePrefsEqual(a, b) {
  return JSON.stringify(normalizePreferences(a)) === JSON.stringify(normalizePreferences(b));
}

function stableWebStateEqual(a, b) {
  const na = normalizeWebState(a);
  const nb = normalizeWebState(b);
  return (
    na.enabled === nb.enabled &&
    na.mode === nb.mode &&
    na.nativeWeb === nb.nativeWeb &&
    na.blocked === nb.blocked &&
    na.provider === nb.provider &&
    na.reason === nb.reason
  );
}

function getSessionEntry(prefs, sessionId) {
  const sid = typeof sessionId === 'string' ? sessionId.trim() : '';
  if (!sid || !prefs || !prefs.sessions || !prefs.sessions[sid]) {
    return normalizeSessionPrefs(null);
  }
  return normalizeSessionPrefs(prefs.sessions[sid]);
}

function writeSessionEntry(prefs, sessionId, entry) {
  const sid = typeof sessionId === 'string' ? sessionId.trim() : '';
  if (!sid) return prefs;
  const next = clonePreferences(prefs);
  const norm = normalizeSessionPrefs(entry);
  if (
    norm.instruction ||
    norm.summary ||
    norm.compactedCount > 0 ||
    norm.pinned.length > 0 ||
    norm.excluded.length > 0
  ) {
    next.sessions[sid] = norm;
  } else {
    delete next.sessions[sid];
  }
  return next;
}

/**
 * @param {{
 *   prefsApi?: object,
 *   contextApi?: object,
 *   getActiveSessionId?: () => string,
 *   onSaved?: (savedPrefs: object) => void,
 *   onWebEnabledChanged?: (enabled: boolean) => void,
 * }} [options]
 */
export function createPreferencesController(options = {}) {
  let prefsApi = options.prefsApi || createFallbackPreferencesApi();
  let contextApi = options.contextApi || createFallbackContextApi();
  const resolveSessionId = () => {
    try {
      const id = typeof options.getActiveSessionId === 'function' ? options.getActiveSessionId() : '';
      return typeof id === 'string' ? id.trim() : '';
    } catch (_) {
      return '';
    }
  };
  const onSavedCallback = typeof options.onSaved === 'function' ? options.onSaved : null;
  const onWebEnabledChanged =
    typeof options.onWebEnabledChanged === 'function' ? options.onWebEnabledChanged : null;
  const onWebStateChanged =
    typeof options.onWebStateChanged === 'function' ? options.onWebStateChanged : null;

  function readWebStateSync() {
    let legacyEnabled = false;
    try {
      legacyEnabled = typeof prefsApi.webEnabled === 'function' ? Boolean(prefsApi.webEnabled()) : false;
    } catch (_) {
      legacyEnabled = false;
    }
    try {
      if (typeof prefsApi.webState === 'function') {
        return normalizeWebState(prefsApi.webState(), legacyEnabled);
      }
    } catch (_) {
      // Fall back to legacy webEnabled() flag.
    }
    return normalizeWebState(null, legacyEnabled);
  }

  const initialPrefs = normalizePreferences(null);
  const initialWebState = readWebStateSync();
  const store = createStore({
    loaded: false,
    loadFailed: false,
    saving: false,
    summarizing: false,
    dirty: false,
    saved: clonePreferences(initialPrefs),
    draft: clonePreferences(initialPrefs),
    webState: initialWebState,
    webEnabled: Boolean(initialWebState.enabled && !initialWebState.blocked),
    statusText: '',
    statusTone: '',
    jsonStatusText: '',
    jsonStatusTone: '',
    summaryStatusText: '',
    summaryStatusTone: '',
  });

  let loadSeq = 0;

  function setAdapters({ prefsApi: nextPrefs, contextApi: nextCtx } = {}) {
    if (nextPrefs && typeof nextPrefs === 'object') {
      prefsApi = nextPrefs;
    }
    if (nextCtx && typeof nextCtx === 'object') {
      contextApi = nextCtx;
    }
    refreshWebState();
  }

  function updateDraft(mutator, extra = {}) {
    store.setState((prev) => {
      const nextDraft = normalizePreferences(mutator(clonePreferences(prev.draft)));
      const dirty = !stablePrefsEqual(nextDraft, prev.saved);
      return {
        ...prev,
        ...extra,
        draft: nextDraft,
        dirty,
      };
    });
  }

  async function init() {
    loadSeq += 1;
    const seq = loadSeq;
    const webSt = readWebStateSync();
    try {
      const raw = await prefsApi.loadPreferences();
      if (seq !== loadSeq) return store.getState().saved;
      const loaded = normalizePreferences(raw);
      const latestWebSt = readWebStateSync();
      store.setState((prev) => ({
        ...prev,
        loaded: true,
        loadFailed: false,
        saved: clonePreferences(loaded),
        draft: prev.dirty ? prev.draft : clonePreferences(loaded),
        dirty: prev.dirty ? !stablePrefsEqual(prev.draft, loaded) : false,
        webState: latestWebSt,
        webEnabled: Boolean(latestWebSt.enabled && !latestWebSt.blocked),
      }));
      if (onSavedCallback) onSavedCallback(store.getState().saved);
      return loaded;
    } catch (err) {
      if (seq !== loadSeq) return store.getState().saved;
      store.setState((prev) => ({
        ...prev,
        loaded: false,
        loadFailed: true,
        webState: webSt,
        webEnabled: Boolean(webSt.enabled && !webSt.blocked),
        statusText: safeErrorMessage(err, '读取助手设置失败，当前使用临时默认设置。'),
        statusTone: 'warn',
      }));
      return store.getState().saved;
    }
  }

  function refreshWebState() {
    const prevState = store.getState();
    const prevWebState = prevState.webState;
    const prevWebEnabled = prevState.webEnabled;
    const nextWebState = readWebStateSync();
    const nextWebEnabled = Boolean(nextWebState.enabled && !nextWebState.blocked);
    const changed = !stableWebStateEqual(prevWebState, nextWebState);
    if (changed || nextWebEnabled !== prevWebEnabled) {
      store.setState((prev) => ({
        ...prev,
        webState: nextWebState,
        webEnabled: nextWebEnabled,
      }));
      if (onWebStateChanged) onWebStateChanged(nextWebState, prevWebState);
      if (nextWebEnabled !== prevWebEnabled && onWebEnabledChanged) {
        onWebEnabledChanged(nextWebEnabled);
      }
    }
    return nextWebState;
  }

  function refreshWebEnabled() {
    const next = refreshWebState();
    return Boolean(next.enabled && !next.blocked);
  }

  function getWebRoute() {
    return webRouteFlags(store.getState().webState);
  }

  // ==================== Draft Editors (No Auto-Save) ====================
  function setGlobalPrompt(text) {
    const safe = typeof text === 'string' ? text.slice(0, PREF_LIMITS.MAX_GLOBAL_PROMPT_CHARS) : '';
    updateDraft((d) => ({ ...d, globalPrompt: safe }), { statusText: '', statusTone: '' });
  }

  function setContextWindow(value) {
    const win = clampContextWindow(value);
    updateDraft((d) => ({ ...d, contextWindow: win }), { statusText: '', statusTone: '' });
  }

  function setAutoCompact(enabled) {
    updateDraft((d) => ({ ...d, autoCompact: Boolean(enabled) }), { statusText: '', statusTone: '' });
  }

  function selectPreset(presetId) {
    const id = typeof presetId === 'string' ? presetId.trim() : '';
    updateDraft(
      (d) => ({
        ...d,
        activePresetId: d.presets.some((p) => p.id === id) ? id : '',
      }),
      { statusText: '', statusTone: '' }
    );
  }

  function createPreset(name = '', prompt = '') {
    const current = store.getState().draft;
    if (current.presets.length >= PREF_LIMITS.MAX_PRESETS) {
      store.setState((prev) => ({
        ...prev,
        statusText: `最多只能创建 ${PREF_LIMITS.MAX_PRESETS} 个助手预设。`,
        statusTone: 'warn',
      }));
      return null;
    }
    const cleanName =
      typeof name === 'string' && name.trim()
        ? name.trim().slice(0, PREF_LIMITS.MAX_PRESET_NAME_CHARS)
        : `预设 ${current.presets.length + 1}`;
    const cleanPrompt =
      typeof prompt === 'string' ? prompt.slice(0, PREF_LIMITS.MAX_PRESET_PROMPT_CHARS) : '';
    const preset = {
      id: createPresetId('preset'),
      name: cleanName,
      prompt: cleanPrompt,
    };
    updateDraft(
      (d) => ({
        ...d,
        presets: [...d.presets, preset],
        activePresetId: preset.id,
      }),
      { statusText: '已新建预设草稿，请点击「保存设置」生效。', statusTone: '' }
    );
    return preset;
  }

  function updatePreset(presetId, patch = {}) {
    const id = typeof presetId === 'string' ? presetId.trim() : '';
    if (!id) return false;
    let found = false;
    updateDraft((d) => {
      const nextPresets = d.presets.map((p) => {
        if (p.id !== id) return p;
        found = true;
        const nextName =
          typeof patch.name === 'string'
            ? patch.name.replace(/\s+/g, ' ').trim().slice(0, PREF_LIMITS.MAX_PRESET_NAME_CHARS)
            : p.name;
        const nextPrompt =
          typeof patch.prompt === 'string'
            ? patch.prompt.slice(0, PREF_LIMITS.MAX_PRESET_PROMPT_CHARS)
            : p.prompt;
        return {
          id: p.id,
          name: nextName || p.name,
          prompt: nextPrompt,
        };
      });
      return { ...d, presets: nextPresets };
    });
    return found;
  }

  function deletePreset(presetId) {
    const id = typeof presetId === 'string' ? presetId.trim() : '';
    if (!id) return false;
    let removed = false;
    updateDraft(
      (d) => {
        const nextPresets = d.presets.filter((p) => {
          if (p.id === id) {
            removed = true;
            return false;
          }
          return true;
        });
        const nextActive = d.activePresetId === id ? '' : d.activePresetId;
        return { ...d, presets: nextPresets, activePresetId: nextActive };
      },
      { statusText: '已在草稿中移除预设，请点击「保存设置」生效。', statusTone: '' }
    );
    return removed;
  }

  function exportPresetsJson() {
    const text = serializePresetsJson(store.getState().draft);
    store.setState((prev) => ({
      ...prev,
      jsonStatusText: `已生成 ${prev.draft.presets.length} 个预设的导出 JSON。`,
      jsonStatusTone: 'ok',
    }));
    return text;
  }

  function importPresetsJson(jsonText, { replace = false } = {}) {
    const res = parsePresetsJson(jsonText);
    if (!res.ok) {
      store.setState((prev) => ({
        ...prev,
        jsonStatusText: res.error,
        jsonStatusTone: 'error',
      }));
      return res;
    }

    updateDraft(
      (d) => {
        let merged;
        if (replace) {
          merged = res.presets;
        } else {
          const map = new Map();
          for (const p of d.presets) map.set(p.id, p);
          for (const p of res.presets) map.set(p.id, p);
          merged = Array.from(map.values()).slice(0, PREF_LIMITS.MAX_PRESETS);
        }
        const nextActive =
          res.activePresetId && merged.some((p) => p.id === res.activePresetId)
            ? res.activePresetId
            : d.activePresetId && merged.some((p) => p.id === d.activePresetId)
              ? d.activePresetId
              : merged.length > 0
                ? merged[0].id
                : '';
        return { ...d, presets: merged, activePresetId: nextActive };
      },
      {
        jsonStatusText: `已导入 ${res.presets.length} 个预设到草稿，点击「保存设置」生效。`,
        jsonStatusTone: 'ok',
      }
    );
    return { ok: true, count: res.presets.length };
  }

  function setSessionInstruction(sessionId, text) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    if (!sid) return;
    const safe = typeof text === 'string' ? text.slice(0, PREF_LIMITS.MAX_INSTRUCTION_CHARS) : '';
    updateDraft(
      (d) => {
        const entry = getSessionEntry(d, sid);
        return writeSessionEntry(d, sid, { ...entry, instruction: safe });
      },
      { statusText: '', statusTone: '' }
    );
  }

  function setSessionSummary(sessionId, text) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    if (!sid) return;
    const safe = typeof text === 'string' ? text.slice(0, PREF_LIMITS.MAX_SUMMARY_CHARS) : '';
    updateDraft(
      (d) => {
        const entry = getSessionEntry(d, sid);
        return writeSessionEntry(d, sid, { ...entry, summary: safe });
      },
      { summaryStatusText: '', summaryStatusTone: '' }
    );
  }

  function setCompactedCount(sessionId, count) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    if (!sid) return;
    const n = Number(count);
    const safeCount = Number.isFinite(n) && n >= 0 ? Math.floor(n) : 0;
    updateDraft((d) => {
      const entry = getSessionEntry(d, sid);
      return writeSessionEntry(d, sid, { ...entry, compactedCount: safeCount });
    });
  }

  function clearSessionSummary(sessionId) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    if (!sid) return;
    updateDraft(
      (d) => {
        const entry = getSessionEntry(d, sid);
        return writeSessionEntry(d, sid, { ...entry, summary: '', compactedCount: 0 });
      },
      { summaryStatusText: '已清空摘要草稿，点击「保存设置」生效。', summaryStatusTone: '' }
    );
  }

  // ==================== Explicit Save / Discard ====================
  async function save() {
    const state = store.getState();
    if (state.saving) return { ok: false, error: '正在保存设置…' };
    const toSave = clonePreferences(state.draft);
    store.setState((prev) => ({ ...prev, saving: true, statusText: '正在保存…', statusTone: '' }));
    try {
      await prefsApi.savePreferences(toSave);
      store.setState((prev) => ({
        ...prev,
        loaded: true,
        loadFailed: false,
        saving: false,
        saved: clonePreferences(toSave),
        draft: clonePreferences(toSave),
        dirty: false,
        statusText: '设置已保存并应用到当前助手。',
        statusTone: 'ok',
      }));
      if (onSavedCallback) onSavedCallback(store.getState().saved);
      return { ok: true, saved: store.getState().saved };
    } catch (err) {
      const msg = safeErrorMessage(err, '保存助手设置失败，请重试。');
      store.setState((prev) => ({
        ...prev,
        saving: false,
        statusText: msg,
        statusTone: 'error',
      }));
      return { ok: false, error: msg };
    }
  }

  function discardDraft() {
    store.setState((prev) => ({
      ...prev,
      draft: clonePreferences(prev.saved),
      dirty: false,
      statusText: '已撤销未保存的更改。',
      statusTone: '',
      jsonStatusText: '',
      jsonStatusTone: '',
      summaryStatusText: '',
      summaryStatusTone: '',
    }));
  }

  // ==================== Explicit Direct Session Marks (Pin / Exclude) ====================
  // Persists ONLY the explicit session mark change on top of saved prefs without silently saving
  // unrelated unsaved edits in the Assistant editor draft.
  async function mutateSavedSessionMarks(sessionId, updater) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    if (!sid) return { ok: false, error: '当前没有活动会话。' };

    const prevState = store.getState();
    const prevSavedEntry = getSessionEntry(prevState.saved, sid);
    const nextEntry = normalizeSessionPrefs(updater(prevSavedEntry));

    const nextSaved = writeSessionEntry(prevState.saved, sid, nextEntry);
    const prevDraftEntry = getSessionEntry(prevState.draft, sid);
    const nextDraft = writeSessionEntry(prevState.draft, sid, {
      ...prevDraftEntry,
      pinned: nextEntry.pinned,
      excluded: nextEntry.excluded,
    });

    try {
      await prefsApi.savePreferences(nextSaved);
      store.setState((prev) => ({
        ...prev,
        saved: clonePreferences(nextSaved),
        draft: clonePreferences(nextDraft),
        dirty: !stablePrefsEqual(nextDraft, nextSaved),
      }));
      if (onSavedCallback) onSavedCallback(store.getState().saved);
      return { ok: true, entry: nextEntry };
    } catch (err) {
      return { ok: false, error: safeErrorMessage(err, '保存消息标记失败。') };
    }
  }

  function togglePin(sessionId, index) {
    if (typeof index !== 'number' || !Number.isInteger(index) || index < 0) {
      return Promise.resolve({ ok: false, error: '无效的消息索引。' });
    }
    return mutateSavedSessionMarks(sessionId, (entry) => {
      const pinnedSet = new Set(entry.pinned);
      const excludedSet = new Set(entry.excluded);
      if (pinnedSet.has(index)) {
        pinnedSet.delete(index);
      } else {
        pinnedSet.add(index);
        excludedSet.delete(index);
      }
      return {
        ...entry,
        pinned: Array.from(pinnedSet).sort((a, b) => a - b),
        excluded: Array.from(excludedSet).sort((a, b) => a - b),
      };
    });
  }

  function toggleExclude(sessionId, index) {
    if (typeof index !== 'number' || !Number.isInteger(index) || index < 0) {
      return Promise.resolve({ ok: false, error: '无效的消息索引。' });
    }
    return mutateSavedSessionMarks(sessionId, (entry) => {
      const pinnedSet = new Set(entry.pinned);
      const excludedSet = new Set(entry.excluded);
      if (excludedSet.has(index)) {
        excludedSet.delete(index);
      } else {
        excludedSet.add(index);
        pinnedSet.delete(index);
      }
      return {
        ...entry,
        pinned: Array.from(pinnedSet).sort((a, b) => a - b),
        excluded: Array.from(excludedSet).sort((a, b) => a - b),
      };
    });
  }

  function clearSessionMarks(sessionId) {
    return mutateSavedSessionMarks(sessionId, (entry) => ({
      ...entry,
      pinned: [],
      excluded: [],
    }));
  }

  // ==================== Session Lifecycle Hygiene (No Cross-Session Leaks) ====================
  async function onSessionFork({ sourceId, targetId, prefixLength }) {
    if (!sourceId || !targetId || sourceId === targetId) return false;
    const cap = typeof prefixLength === 'number' && prefixLength >= 0 ? Math.floor(prefixLength) : 0;
    const state = store.getState();
    const srcSaved = getSessionEntry(state.saved, sourceId);
    const forkedEntry = {
      instruction: srcSaved.instruction,
      pinned: srcSaved.pinned.filter((idx) => idx < cap),
      excluded: srcSaved.excluded.filter((idx) => idx < cap),
      summary: srcSaved.compactedCount > 0 && srcSaved.compactedCount <= cap ? srcSaved.summary : '',
      compactedCount:
        srcSaved.compactedCount > 0 && srcSaved.compactedCount <= cap ? srcSaved.compactedCount : 0,
    };
    if (
      !forkedEntry.instruction &&
      !forkedEntry.summary &&
      forkedEntry.pinned.length === 0 &&
      forkedEntry.excluded.length === 0
    ) {
      return false;
    }
    const nextSaved = writeSessionEntry(state.saved, targetId, forkedEntry);
    const nextDraft = writeSessionEntry(state.draft, targetId, forkedEntry);
    store.setState((prev) => ({
      ...prev,
      saved: clonePreferences(nextSaved),
      draft: clonePreferences(nextDraft),
      dirty: !stablePrefsEqual(nextDraft, nextSaved),
    }));
    if (onSavedCallback) onSavedCallback(store.getState().saved);
    try {
      await prefsApi.savePreferences(nextSaved);
    } catch (_) {
      // Best-effort persistence; forked in-memory state stays consistent.
    }
    return true;
  }

  async function onSessionsDeleted(removedIds) {
    if (!Array.isArray(removedIds) || removedIds.length === 0) return;
    const state = store.getState();
    let changed = false;
    const nextSaved = clonePreferences(state.saved);
    const nextDraft = clonePreferences(state.draft);
    for (const id of removedIds) {
      if (typeof id === 'string' && id) {
        if (nextSaved.sessions[id]) {
          delete nextSaved.sessions[id];
          changed = true;
        }
        if (nextDraft.sessions[id]) {
          delete nextDraft.sessions[id];
        }
      }
    }
    if (!changed) return;
    try {
      await prefsApi.savePreferences(nextSaved);
      store.setState((prev) => ({
        ...prev,
        saved: clonePreferences(nextSaved),
        draft: clonePreferences(nextDraft),
        dirty: !stablePrefsEqual(nextDraft, nextSaved),
      }));
    } catch (_) {
      // Best-effort cleanup.
    }
  }

  async function onMessagesTrimmed(sessionId, droppedCount) {
    if (!sessionId || typeof droppedCount !== 'number' || droppedCount <= 0) return;
    const state = store.getState();
    const cur = getSessionEntry(state.saved, sessionId);
    if (cur.pinned.length === 0 && cur.excluded.length === 0 && cur.compactedCount === 0) return;
    const shifted = {
      ...cur,
      pinned: cur.pinned.map((i) => i - droppedCount).filter((i) => i >= 0),
      excluded: cur.excluded.map((i) => i - droppedCount).filter((i) => i >= 0),
      compactedCount: Math.max(0, cur.compactedCount - droppedCount),
    };
    const nextSaved = writeSessionEntry(state.saved, sessionId, shifted);
    const curDraft = getSessionEntry(state.draft, sessionId);
    const nextDraft = writeSessionEntry(state.draft, sessionId, {
      ...curDraft,
      pinned: shifted.pinned,
      excluded: shifted.excluded,
      compactedCount: shifted.compactedCount,
    });
    try {
      await prefsApi.savePreferences(nextSaved);
      store.setState((prev) => ({
        ...prev,
        saved: clonePreferences(nextSaved),
        draft: clonePreferences(nextDraft),
        dirty: !stablePrefsEqual(nextDraft, nextSaved),
      }));
      if (onSavedCallback) onSavedCallback(store.getState().saved);
    } catch (_) {
      // Best-effort shift.
    }
  }

  // ==================== Summary Generation (Local vs Explicit Confirmed Model) ====================
  function buildCompactSlice(history, sessionId) {
    const list = Array.isArray(history) ? history : [];
    if (list.length === 0) return { slice: [], count: 0 };
    // Preserve the latest user+assistant pair when there are > 2 messages so active context stays fresh.
    const count = list.length > 2 ? list.length - 2 : list.length;
    const eff = getEffective(sessionId, { useDraft: true });
    const excludedSet = new Set(eff.excluded);
    const slice = [];
    for (let i = 0; i < count; i += 1) {
      if (excludedSet.has(i)) continue;
      const m = list[i];
      if (!m || (m.role !== 'user' && m.role !== 'assistant')) continue;
      slice.push({ role: m.role, text: String(m.text ?? '') });
    }
    return { slice, count };
  }

  function generateLocalSummary(sessionId, history) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    const { slice, count } = buildCompactSlice(history, sid);
    if (slice.length === 0) {
      store.setState((prev) => ({
        ...prev,
        summaryStatusText: '当前没有可供摘要的对话消息。',
        summaryStatusTone: 'warn',
      }));
      return { ok: false, error: '当前没有可供摘要的对话消息。' };
    }
    try {
      const summary = String(contextApi.summarizeHistory(slice) || '').slice(
        0,
        PREF_LIMITS.MAX_SUMMARY_CHARS
      );
      if (!summary.trim()) {
        store.setState((prev) => ({
          ...prev,
          summaryStatusText: '本地摘要结果为空。',
          summaryStatusTone: 'warn',
        }));
        return { ok: false, error: '本地摘要结果为空。' };
      }
      updateDraft(
        (d) => {
          const entry = getSessionEntry(d, sid);
          return writeSessionEntry(d, sid, {
            ...entry,
            summary,
            compactedCount: count,
          });
        },
        {
          summaryStatusText: `已生成本地摘要（覆盖前 ${count} 条消息），可手动编辑后点击「保存设置」。`,
          summaryStatusTone: 'ok',
        }
      );
      return { ok: true, summary, compactedCount: count };
    } catch (err) {
      const msg = safeErrorMessage(err, '本地摘要生成失败。');
      store.setState((prev) => ({
        ...prev,
        summaryStatusText: msg,
        summaryStatusTone: 'error',
      }));
      return { ok: false, error: msg };
    }
  }

  /**
   * Explicit user-confirmed model summary ONLY. Caller MUST obtain user confirmation first.
   */
  async function generateModelSummary(sessionId, history, { userConfirmed = false } = {}) {
    if (userConfirmed !== true) {
      return { ok: false, error: '模型摘要必须经用户明确确认后才能执行。' };
    }
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    const { slice, count } = buildCompactSlice(history, sid);
    if (slice.length === 0) {
      store.setState((prev) => ({
        ...prev,
        summaryStatusText: '当前没有可供摘要的对话消息。',
        summaryStatusTone: 'warn',
      }));
      return { ok: false, error: '当前没有可供摘要的对话消息。' };
    }
    if (store.getState().summarizing) {
      return { ok: false, error: '正在生成摘要，请稍候。' };
    }

    store.setState((prev) => ({
      ...prev,
      summarizing: true,
      summaryStatusText: '正在请求模型生成摘要…',
      summaryStatusTone: '',
    }));

    const payloadMessages = slice.map((m) => ({
      role: m.role,
      content: m.text,
    }));

    try {
      const resultText = await prefsApi.requestSummary(payloadMessages);
      const summary = typeof resultText === 'string'
        ? resultText.trim().slice(0, PREF_LIMITS.MAX_SUMMARY_CHARS)
        : '';
      if (!summary) {
        store.setState((prev) => ({
          ...prev,
          summarizing: false,
          summaryStatusText: '模型返回了空摘要，请重试或改用本地摘要。',
          summaryStatusTone: 'warn',
        }));
        return { ok: false, error: '模型返回了空摘要。' };
      }
      updateDraft(
        (d) => {
          const entry = getSessionEntry(d, sid);
          return writeSessionEntry(d, sid, {
            ...entry,
            summary,
            compactedCount: count,
          });
        },
        {
          summarizing: false,
          summaryStatusText: `模型摘要已生成（覆盖前 ${count} 条消息），可编辑后点击「保存设置」。`,
          summaryStatusTone: 'ok',
        }
      );
      return { ok: true, summary, compactedCount: count };
    } catch (err) {
      const msg = safeErrorMessage(err, '模型摘要请求失败，请重试或使用本地摘要。');
      store.setState((prev) => ({
        ...prev,
        summarizing: false,
        summaryStatusText: msg,
        summaryStatusTone: 'error',
      }));
      return { ok: false, error: msg };
    }
  }

  // ==================== Computed Previews & Web Actions ====================
  function getEffective(sessionId, { useDraft = false } = {}) {
    const sid = (typeof sessionId === 'string' ? sessionId.trim() : '') || resolveSessionId();
    const source = useDraft ? store.getState().draft : store.getState().saved;
    try {
      const eff = prefsApi.effectivePreferences(clonePreferences(source), sid);
      if (eff && typeof eff === 'object') {
        return {
          globalPrompt: typeof eff.globalPrompt === 'string' ? eff.globalPrompt : '',
          presetPrompt: typeof eff.presetPrompt === 'string' ? eff.presetPrompt : '',
          instruction: typeof eff.instruction === 'string' ? eff.instruction : '',
          pinned: sanitizeIndexList(eff.pinned),
          excluded: sanitizeIndexList(eff.excluded),
          summary: typeof eff.summary === 'string' ? eff.summary : '',
          compactedCount:
            typeof eff.compactedCount === 'number' && Number.isInteger(eff.compactedCount) && eff.compactedCount >= 0
              ? eff.compactedCount
              : 0,
          contextWindow: clampContextWindow(eff.contextWindow),
          autoCompact: eff.autoCompact === true,
        };
      }
    } catch (_) {
      // Fall through to normalized effective shape.
    }
    return createFallbackPreferencesApi().effectivePreferences(source, sid);
  }

  function getPromptPreview(
    sessionId,
    { runtimeReady = false, webEnabled, nativeWeb, useDraft = true } = {}
  ) {
    const eff = getEffective(sessionId, { useDraft });
    const route = getWebRoute();
    const resolvedNativeWeb = typeof nativeWeb === 'boolean' ? nativeWeb : route.nativeWeb;
    const resolvedWebEnabled =
      typeof webEnabled === 'boolean' ? webEnabled && !resolvedNativeWeb : route.webEnabled;
    let prompt = '';
    try {
      prompt = String(
        contextApi.buildSystemPrompt(eff, {
          runtimeReady: Boolean(runtimeReady),
          webEnabled: Boolean(resolvedWebEnabled),
          nativeWeb: Boolean(resolvedNativeWeb),
        }) || ''
      );
    } catch (_) {
      prompt = '';
    }
    let tokens = 0;
    try {
      tokens = Number(contextApi.estimateTokens(prompt)) || 0;
    } catch (_) {
      tokens = 0;
    }
    return {
      prompt,
      tokens,
      runtimeReady: Boolean(runtimeReady),
      webEnabled: Boolean(resolvedWebEnabled),
      nativeWeb: Boolean(resolvedNativeWeb),
    };
  }

  function getContextPreview(
    sessionId,
    history,
    { runtimeReady = false, webEnabled, nativeWeb, useDraft = true } = {}
  ) {
    const eff = getEffective(sessionId, { useDraft });
    const route = getWebRoute();
    const resolvedNativeWeb = typeof nativeWeb === 'boolean' ? nativeWeb : route.nativeWeb;
    const resolvedWebEnabled =
      typeof webEnabled === 'boolean' ? webEnabled && !resolvedNativeWeb : route.webEnabled;
    const safeHistory = Array.isArray(history)
      ? history
          .filter((m) => m && (m.role === 'user' || m.role === 'assistant') && typeof m.text === 'string')
          .map((m) => ({ role: m.role, text: m.text }))
      : [];
    const promptInfo = getPromptPreview(sessionId, {
      runtimeReady,
      webEnabled: resolvedWebEnabled,
      nativeWeb: resolvedNativeWeb,
      useDraft,
    });
    let preview = { messages: [], estimatedTokens: 0 };
    try {
      const raw = contextApi.previewContext(safeHistory, eff, {
        runtimeReady: Boolean(runtimeReady),
        webEnabled: Boolean(resolvedWebEnabled),
        nativeWeb: Boolean(resolvedNativeWeb),
      });
      if (raw && typeof raw === 'object') {
        preview = {
          messages: Array.isArray(raw.messages) ? raw.messages : [],
          estimatedTokens:
            typeof raw.estimatedTokens === 'number' && Number.isFinite(raw.estimatedTokens) && raw.estimatedTokens >= 0
              ? Math.round(raw.estimatedTokens)
              : 0,
        };
      }
    } catch (_) {
      preview = { messages: [], estimatedTokens: 0 };
    }
    const includesSystemMessage = preview.messages.some(
      (m) => m && m.role === 'system' && m.kind !== 'summary'
    );
    const totalTokens = includesSystemMessage
      ? preview.estimatedTokens
      : preview.estimatedTokens + promptInfo.tokens;
    const contextWindow = eff.contextWindow;
    const ratio = contextWindow > 0 ? Math.min(1, totalTokens / contextWindow) : 0;
    return {
      messages: preview.messages,
      historyTokens: preview.estimatedTokens,
      systemTokens: promptInfo.tokens,
      includesSystemMessage,
      estimatedTokens: totalTokens,
      contextWindow,
      ratio,
      overBudget: totalTokens > contextWindow,
      effective: eff,
    };
  }

  function toggleWeb() {
    try {
      if (typeof prefsApi.toggleWeb !== 'function') {
        return { ok: false, error: '当前宿主暂不支持快捷切换联网，请在联网设置中调整。' };
      }
      const res = prefsApi.toggleWeb();
      if (res === false) {
        return { ok: false, error: '当前宿主暂不支持快捷切换联网，请在联网设置中调整。' };
      }
      return { ok: true };
    } catch (err) {
      return { ok: false, error: safeErrorMessage(err, '无法切换联网状态。') };
    }
  }

  function openWebSettings() {
    try {
      prefsApi.openWebSettings();
      return { ok: true };
    } catch (err) {
      return { ok: false, error: safeErrorMessage(err, '无法打开联网搜索设置。') };
    }
  }

  function openSource(url) {
    const safeUrl = typeof url === 'string' ? url.trim() : '';
    if (!safeUrl || !/^https:\/\//i.test(safeUrl)) {
      return { ok: false, error: '仅支持打开已验证的 HTTPS 来源链接。' };
    }
    try {
      prefsApi.openSource(safeUrl);
      return { ok: true };
    } catch (err) {
      return { ok: false, error: safeErrorMessage(err, '无法打开该来源链接。') };
    }
  }

  return {
    store,
    subscribe: store.subscribe,
    getState: store.getState,
    setAdapters,
    init,
    refreshWebState,
    refreshWebEnabled,
    getWebRoute,
    toggleWeb,
    setGlobalPrompt,
    setContextWindow,
    setAutoCompact,
    selectPreset,
    createPreset,
    updatePreset,
    deletePreset,
    exportPresetsJson,
    importPresetsJson,
    setSessionInstruction,
    setSessionSummary,
    setCompactedCount,
    clearSessionSummary,
    save,
    discardDraft,
    togglePin,
    toggleExclude,
    clearSessionMarks,
    onSessionFork,
    onSessionsDeleted,
    onMessagesTrimmed,
    generateLocalSummary,
    generateModelSummary,
    getEffective,
    getPromptPreview,
    getContextPreview,
    openWebSettings,
    openSource,
  };
}
