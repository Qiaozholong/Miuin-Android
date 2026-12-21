// Miuin Android 0.9.0-preview04 — Mobile Daily-Use Chat UI Controller (ESM)
// Imports shared persistence ({ loadHistory, saveHistory } from ./history.js),
// safe Markdown ({ renderMarkdown } from ./render.js), agent ({ createAgent } from ./agent.js),
// and native bridge (./bridge.js). Pure DOM text nodes only; never renders raw tool args/output.

import { createAgent } from './agent.js';
import { loadHistory, saveHistory } from './history.js';
import { renderMarkdown } from './render.js';
import {
  run,
  linux,
  pick,
  save,
  cancel,
  isHostAvailable,
  isLinuxAvailable,
  isRuntimeStatusAvailable,
  isModelBridgeAvailable,
  runtimeStatus,
  modelStatus,
  openSettings,
  openRuntime,
  askModel,
  LIMITS,
  utf8ByteLength,
} from './bridge.js';
import {
  HISTORY_LIMITS,
  createSessionId,
  deriveSessionTitle,
  deriveBranchTitle,
  normalizeLoadedStore,
  extractCompletedPairs,
  buildPersistableStore,
  renderHistoryList,
} from './view-history.js';
import {
  getFriendlyToolName,
  formatBytes,
  copyTextToClipboard,
  flashButtonFeedback,
  createEmptyStateNode,
  createToolActivityCard,
  buildMessageNode,
  buildErrorCard,
} from './view-chat.js';

const $ = (sel) => document.querySelector(sel);

// ==================== DOM References ====================
const historyBtn = $('#historyBtn');
const settingsBtn = $('#settingsBtn');
const modelDot = $('#modelDot');
const modelBadge = $('#modelBadge');
const toolsBtn = $('#toolsBtn');
const toolsIndicator = $('#toolsIndicator');
const newChatBtn = $('#newChatBtn');

const portraitWrap = $('#portraitWrap');
const portraitStage = $('#portraitStage');
const portraitFrame = $('#portraitFrame');
const togglePortraitBtn = $('#togglePortraitBtn');
const togglePortraitLabel = $('#togglePortraitLabel');

const chatNotice = $('#chatNotice');
const chatNoticeText = $('#chatNoticeText');
const chatNoticeClose = $('#chatNoticeClose');
const chatThread = $('#chatThread');
const activityStrip = $('#activityStrip');
const activityText = $('#activityText');

const attachStrip = $('#attachStrip');
const attachName = $('#attachName');
const attachSize = $('#attachSize');
const attachPreviewBtn = $('#attachPreviewBtn');
const attachRemoveBtn = $('#attachRemoveBtn');

const chatForm = $('#chatForm');
const quickAttachBtn = $('#quickAttachBtn');
const chatInput = $('#chatInput');
const sendBtn = $('#sendBtn');
const stopBtn = $('#stopBtn');

// History Drawer
const historyDrawer = $('#historyDrawer');
const historyMeta = $('#historyMeta');
const closeHistoryBtn = $('#closeHistoryBtn');
const drawerNewChatBtn = $('#drawerNewChatBtn');
const historyList = $('#historyList');

// Secondary Tools Sheet
const toolsSheet = $('#toolsSheet');
const closeToolsBtn = $('#closeToolsBtn');
const sheetTabBtns = Array.from(document.querySelectorAll('[data-sheet-tab]'));
const toolsPaneGeneral = $('#toolsPaneGeneral');
const toolsPaneSandbox = $('#toolsPaneSandbox');

const toolsFileEmpty = $('#toolsFileEmpty');
const toolsFileLoaded = $('#toolsFileLoaded');
const toolsFileName = $('#toolsFileName');
const toolsFileSize = $('#toolsFileSize');
const toolsPreviewFileBtn = $('#toolsPreviewFileBtn');
const toolsSummarizeFileBtn = $('#toolsSummarizeFileBtn');
const toolsClearFileBtn = $('#toolsClearFileBtn');
const toolsPickFileBtn = $('#toolsPickFileBtn');
const toolsSampleCsvBtn = $('#toolsSampleCsvBtn');

const runtimeStatePill = $('#runtimeStatePill');
const runtimeStatusDesc = $('#runtimeStatusDesc');
const runtimeOpenBtn = $('#runtimeOpenBtn');
const runtimeRecheckBtn = $('#runtimeRecheckBtn');

const toolsModelStatePill = $('#toolsModelStatePill');
const toolsModelDesc = $('#toolsModelDesc');
const toolsSettingsBtn = $('#toolsSettingsBtn');
const toolsHostStatus = $('#toolsHostStatus');

// Sandbox (inside Tools Sheet)
const exampleButtons = Array.from(document.querySelectorAll('[data-example]'));
const useFileInSandboxBtn = $('#useFileInSandboxBtn');
const sandboxCode = $('#sandboxCode');
const sandboxInput = $('#sandboxInput');
const codeBytesEl = $('#codeBytes');
const inputBytesEl = $('#inputBytes');
const runSandboxBtn = $('#runSandboxBtn');
const cancelSandboxBtn = $('#cancelSandboxBtn');
const clearSandboxBtn = $('#clearSandboxBtn');
const sandboxStatus = $('#sandboxStatus');
const sandboxResultCard = $('#sandboxResultCard');
const sandboxBadge = $('#sandboxBadge');
const sandboxTiming = $('#sandboxTiming');
const sandboxOutput = $('#sandboxOutput');
const sandboxExportName = $('#sandboxExportName');
const expandSandboxResultBtn = $('#expandSandboxResultBtn');
const exportSandboxResultBtn = $('#exportSandboxResultBtn');

// Modals
const editModal = $('#editModal');
const editCloseBtn = $('#editCloseBtn');
const editBranchNote = $('#editBranchNote');
const editTextarea = $('#editTextarea');
const editCancelBtn = $('#editCancelBtn');
const editConfirmBtn = $('#editConfirmBtn');

const confirmModal = $('#confirmModal');
const confirmTitle = $('#confirmTitle');
const confirmDesc = $('#confirmDesc');
const confirmCancelBtn = $('#confirmCancelBtn');
const confirmOkBtn = $('#confirmOkBtn');

const previewModal = $('#previewModal');
const previewTitle = $('#previewTitle');
const previewMeta = $('#previewMeta');
const previewBody = $('#previewBody');
const modalCopyBtn = $('#modalCopyBtn');
const modalExportBtn = $('#modalExportBtn');
const modalCloseBtn = $('#modalCloseBtn');

const SANDBOX_EXAMPLES = Object.freeze({
  reduce: {
    filename: 'sum-result.json',
    code: [
      '// ES5 函数体：对输入数组求和与统计',
      'var total = input.reduce(function (acc, n) {',
      '  return acc + Number(n);',
      '}, 0);',
      'return {',
      '  count: input.length,',
      '  total: total,',
      '  average: input.length ? total / input.length : 0',
      '};',
    ].join('\n'),
    input: '[12, 28, 35, 25]',
  },
  summary: {
    filename: 'rows-summary.json',
    code: [
      '// ES5 函数体：按列提取数值并汇总',
      'var values = input.rows.map(function (row) {',
      '  return Number(row.amount) || 0;',
      '});',
      'var sum = values.reduce(function (a, b) {',
      '  return a + b;',
      '}, 0);',
      'return {',
      '  itemCount: values.length,',
      '  sum: Math.round(sum * 100) / 100,',
      '  avg: values.length ? Math.round((sum / values.length) * 100) / 100 : 0',
      '};',
    ].join('\n'),
    input: JSON.stringify(
      {
        rows: [
          { item: '蓝莓冻干', amount: 18.5 },
          { item: '薄荷气泡水', amount: 9.5 },
          { item: '紫罗兰笔记本', amount: 24 },
        ],
      },
      null,
      2
    ),
  },
  lines: {
    filename: 'lines-stats.json',
    code: [
      '// ES5 函数体：过滤空行并统计文本',
      'var lines = String(input.text || "").split(/\\r?\\n/).filter(function (line) {',
      '  return line.trim().length > 0;',
      '});',
      'return {',
      '  nonEmptyLines: lines.length,',
      '  firstLine: lines.length ? lines[0] : "",',
      '  preview: lines.slice(0, 3)',
      '};',
    ].join('\n'),
    input: JSON.stringify(
      {
        text: '项目,数值\n苹果,12\n\n薄荷,18\n蓝莓,24',
      },
      null,
      2
    ),
  },
});

// ==================== Application State ====================
let agent = null;
let agentEpoch = 0;

let modelState = { ready: false, enabled: false, hasKey: false, model: '', host: '' };
let hasInitializedModelStatus = false;
let activeModelTargetKey = 'offline';

let runtimeState = { state: 'unknown', ready: false, installed: false, message: '' };

/** @type {Array<{ id: string, title: string, updatedAt: number, messages: Array<{ role: 'user'|'assistant', text: string }> }>} */
let sessions = [];
let activeSessionId = '';
let historyReady = false;
let historyLoadFailed = false;
let historyLoadPromise = Promise.resolve();

// Memory-only UI metadata per session (artifacts, tool summaries, attachment tags) — NEVER persisted
const sessionUiMeta = new Map();

let currentFile = null; // null | { name: string, text: string } — memory only, never persisted

let chatBusy = false;
let chatBusyIsLinux = false;
let chatEpoch = 0;
let turnSeq = 0;
let activeTurnSeq = 0;
let visibilityEpoch = 0;
let activePortraitTicket = null;
let activeStream = null; // { epoch, turnSeq, row, bubble, text, rafId }
let activeToolView = null; // { epoch, turnSeq, card, mounted }
let activeErrorCard = null;

let stickToBottom = true;
let noticeTimer = 0;

// Adaptive portrait state
let portraitCollapsed = false;
let inputFocused = false;
let maxObservedHeight = typeof window !== 'undefined' ? window.innerHeight || 800 : 800;

// Sandbox state
let sandboxBusy = false;
let sandboxRunSeq = 0;
let lastSandboxResultText = '';

// Modal states
let pendingEditIndex = null;
let pendingConfirmAction = null;
let modalExportPayload = null;
let modalPreviewText = '';

// ==================== Helpers ====================
function isLinuxLikeCommand(text) {
  return typeof text === 'string' && /^\s*\/linux(?:\s|$)/i.test(text);
}

function getModelTargetKey(st) {
  if (!st || !st.ready || !isModelBridgeAvailable()) {
    return 'offline';
  }
  const host = typeof st.host === 'string' ? st.host.trim().toLowerCase() : '';
  return `online:${host}`;
}

function getActiveSession() {
  return sessions.find((s) => s.id === activeSessionId) || null;
}

function ensureSessionMetaMap(sessionId) {
  let map = sessionUiMeta.get(sessionId);
  if (!map) {
    map = new Map();
    sessionUiMeta.set(sessionId, map);
  }
  return map;
}

function showNotice(text, tone = '', autoHideMs = 4200) {
  if (noticeTimer) {
    window.clearTimeout(noticeTimer);
    noticeTimer = 0;
  }
  if (!text) {
    chatNotice.hidden = true;
    chatNoticeText.textContent = '';
    return;
  }
  chatNoticeText.textContent = text;
  chatNotice.className = tone ? `notice-banner ${tone}` : 'notice-banner';
  chatNotice.hidden = false;
  if (autoHideMs > 0) {
    noticeTimer = window.setTimeout(() => {
      chatNotice.hidden = true;
      noticeTimer = 0;
    }, autoHideMs);
  }
}

function setReactiveState(state, text = '') {
  const safeState = state || 'idle';
  portraitWrap.dataset.state = safeState;
  if (safeState === 'idle' || safeState === 'error' || !text) {
    activityStrip.hidden = true;
    activityText.textContent = '';
    activityStrip.dataset.state = 'idle';
  } else {
    activityStrip.dataset.state = safeState;
    activityText.textContent = text;
    activityStrip.hidden = false;
  }
}

function scrollThreadToBottom(force = false) {
  if (force || stickToBottom) {
    chatThread.scrollTop = chatThread.scrollHeight;
  }
}

function autoResizeComposer() {
  chatInput.style.height = 'auto';
  const maxH = window.innerHeight <= 540 ? 76 : 112;
  const next = Math.min(Math.max(chatInput.scrollHeight, 36), maxH);
  chatInput.style.height = `${next}px`;
}

// ==================== Portrait Controls & Legacy Compatibility ====================
function getPortraitDialog() {
  try {
    const win = portraitFrame && portraitFrame.contentWindow;
    const dlg = win && win.miuin && win.miuin.dialog;
    if (
      dlg &&
      typeof dlg.begin === 'function' &&
      typeof dlg.play === 'function' &&
      typeof dlg.clear === 'function'
    ) {
      return dlg;
    }
  } catch (_) {
    // Iframe still loading or inaccessible
  }
  return null;
}

function adaptEmbeddedPortraitChrome() {
  try {
    const win = portraitFrame && portraitFrame.contentWindow;
    const doc = portraitFrame && portraitFrame.contentDocument;
    if (!win || !doc || !doc.head || !doc.body) return;
    // Preserve compatibility with legacy standalone canvas portraits that ship top-level header/footer
    const hasCanvasMain = Boolean(doc.querySelector('body > main > canvas'));
    const hasChrome = Boolean(doc.querySelector('body > header, body > footer'));
    if (!hasCanvasMain || !hasChrome) return;

    if (!doc.getElementById('miuin-embed-adapt')) {
      const style = doc.createElement('style');
      style.id = 'miuin-embed-adapt';
      style.textContent = [
        'html, body {',
        '  margin: 0 !important;',
        '  padding: 0 !important;',
        '  width: 100% !important;',
        '  height: 100% !important;',
        '  min-height: 0 !important;',
        '  display: block !important;',
        '  overflow: hidden !important;',
        '}',
        'body > header, body > footer {',
        '  display: none !important;',
        '}',
        'body > main {',
        '  position: relative !important;',
        '  width: 100% !important;',
        '  height: 100% !important;',
        '  min-height: 0 !important;',
        '  display: block !important;',
        '}',
      ].join('\n');
      doc.head.appendChild(style);
    }
    win.dispatchEvent(new Event('resize'));
  } catch (_) {
    // Ignore if iframe is still loading
  }
}

function notifyPortraitResize() {
  try {
    const win = portraitFrame && portraitFrame.contentWindow;
    if (win) win.dispatchEvent(new Event('resize'));
  } catch (_) {
    // Ignore
  }
}

function safeClearPortrait() {
  activePortraitTicket = null;
  try {
    const dlg = getPortraitDialog();
    if (dlg) dlg.clear();
  } catch (_) {
    // Ignore portrait clear errors
  }
}

function updateAdaptivePortrait() {
  const vv = window.visualViewport;
  const currentHeight = vv ? vv.height : window.innerHeight;
  if (!inputFocused && currentHeight > maxObservedHeight) {
    maxObservedHeight = currentHeight;
  }
  const shrunk = maxObservedHeight - currentHeight > 100;
  const compact = !portraitCollapsed && (shrunk || (inputFocused && currentHeight <= 620));
  const wasCompact = portraitWrap.classList.contains('compact');
  portraitWrap.classList.toggle('compact', compact);
  if (wasCompact !== compact) {
    window.requestAnimationFrame(notifyPortraitResize);
    window.setTimeout(notifyPortraitResize, 260);
  }
}

function setPortraitCollapsed(collapsed) {
  portraitCollapsed = Boolean(collapsed);
  portraitWrap.classList.toggle('collapsed', portraitCollapsed);
  togglePortraitBtn.setAttribute('aria-expanded', String(!portraitCollapsed));
  togglePortraitBtn.setAttribute('aria-label', portraitCollapsed ? '展开立绘' : '收起立绘');
  togglePortraitLabel.textContent = portraitCollapsed ? '展开立绘' : '收起';
  updateAdaptivePortrait();
  if (!portraitCollapsed) {
    window.requestAnimationFrame(notifyPortraitResize);
    window.setTimeout(notifyPortraitResize, 260);
  }
}

// ==================== Streaming & Agent Management ====================
function createNativeModelAdapter(boundEpoch) {
  return async function nativeModel({ messages, tools }) {
    const boundTurn = activeTurnSeq;
    const response = await askModel(messages, tools, (ev) => {
      if (boundEpoch !== chatEpoch || boundTurn !== activeTurnSeq) return;
      if (ev && ev.type === 'delta' && typeof ev.text === 'string') {
        appendStreamDelta(boundEpoch, boundTurn, ev.text);
      }
    });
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

function flushStreamRender(holder) {
  if (!holder) return;
  holder.rafId = 0;
  if (holder !== activeStream || holder.epoch !== chatEpoch || holder.turnSeq !== activeTurnSeq) return;
  if (!holder.row) {
    const { article, bubble } = buildMessageNode({
      role: 'assistant',
      text: holder.text,
      streaming: true,
      byteCounter: utf8ByteLength,
      onCopy: handleCopyText,
    });
    article.classList.add('streaming');
    holder.row = article;
    holder.bubble = bubble;
    chatThread.append(article);
  } else if (holder.bubble) {
    renderMarkdown(holder.bubble, holder.text);
  }
  scrollThreadToBottom(false);
}

function appendStreamDelta(reqEpoch, reqTurn, delta) {
  if (
    !activeStream ||
    activeStream.epoch !== reqEpoch ||
    activeStream.turnSeq !== reqTurn ||
    typeof delta !== 'string' ||
    delta.length === 0
  ) {
    return;
  }
  activeStream.text += delta;
  setReactiveState('streaming', '正在回复…');
  if (!activeStream.rafId) {
    const holder = activeStream;
    holder.rafId = window.requestAnimationFrame(() => flushStreamRender(holder));
  }
}

function clearActiveStream() {
  if (!activeStream) return;
  if (activeStream.rafId) {
    window.cancelAnimationFrame(activeStream.rafId);
    activeStream.rafId = 0;
  }
  if (activeStream.row && activeStream.row.parentNode) {
    activeStream.row.parentNode.removeChild(activeStream.row);
  }
  activeStream.row = null;
  activeStream.bubble = null;
  activeStream.text = '';
}

function clearActiveErrorCard() {
  if (activeErrorCard && activeErrorCard.parentNode) {
    activeErrorCard.parentNode.removeChild(activeErrorCard);
  }
  activeErrorCard = null;
}

function handleToolEvent(boundEpoch, ev) {
  if (
    boundEpoch !== chatEpoch ||
    !activeToolView ||
    activeToolView.epoch !== boundEpoch ||
    activeToolView.turnSeq !== activeTurnSeq
  ) {
    return;
  }
  activeToolView.card.recordEvent(ev);
  if (!activeToolView.mounted && activeToolView.card.hasEntries()) {
    activeToolView.mounted = true;
    chatThread.append(activeToolView.card.element);
  }
  if (ev && ev.phase === 'start') {
    if (ev.name === 'linux_shell') {
      setReactiveState('approval', '等待原生确认或执行 Linux 命令…');
    } else {
      setReactiveState('running', `正在调用 ${getFriendlyToolName(ev.name)}…`);
    }
  } else if (ev && ev.phase === 'end') {
    setReactiveState('thinking', '正在整理回复…');
  }
  scrollThreadToBottom(false);
}

/**
 * Constructs a fresh agent hydrated strictly from completed visible plain pairs.
 */
function rebuildAgentForSession(session) {
  agentEpoch += 1;
  const boundEpoch = chatEpoch;
  const pairs = session ? extractCompletedPairs(session.messages) : [];
  const useModel = modelState.ready && isModelBridgeAvailable();

  const opts = {
    run,
    linux,
    history: pairs,
    onTool: (ev) => handleToolEvent(boundEpoch, ev),
  };
  if (useModel) {
    opts.model = createNativeModelAdapter(boundEpoch);
  }

  agent = createAgent(opts);
  agent.__mode = useModel ? 'model' : 'offline';
  agent.__epoch = boundEpoch;
}

// ==================== History Persistence & Session Management ====================
function updateHistoryDrawerMeta() {
  const savedCount = sessions.filter((s) => s.messages.length > 0).length;
  if (historyLoadFailed) {
    historyMeta.textContent = '历史读取失败 · 当前仅内存会话';
  } else if (!historyReady) {
    historyMeta.textContent = '正在读取本地记录…';
  } else if (!isHostAvailable()) {
    historyMeta.textContent = `共 ${savedCount} 段对话 · 内存模式`;
  } else {
    historyMeta.textContent = `共 ${savedCount} 段对话 · 本地保存`;
  }
}

function refreshHistoryDrawer() {
  updateHistoryDrawerMeta();
  renderHistoryList(historyList, {
    sessions,
    activeId: activeSessionId,
    onSelect: (sessionId) => {
      closeHistoryDrawer();
      switchToSession(sessionId);
    },
    onRequestDelete: (sess) => {
      openConfirmModal({
        title: '删除这段对话？',
        desc: `确定删除「${sess.title || '新对话'}」吗？删除后无法恢复。`,
        okLabel: '确认删除',
        onConfirm: () => deleteSessionById(sess.id),
      });
    },
  });
}

async function persistHistory() {
  // Never overwrite existing storage before initial load completes or after a load failure.
  if (!historyReady || historyLoadFailed) {
    return;
  }
  const payload = buildPersistableStore(sessions, activeSessionId);
  try {
    await saveHistory(payload);
  } catch (err) {
    const msg = err && err.message ? err.message : '保存对话历史失败。';
    showNotice(msg, 'warn', 4500);
  }
}

function abortInFlightChatIfNeeded() {
  chatEpoch += 1;
  turnSeq += 1;
  activeTurnSeq = turnSeq;
  if (chatBusy) {
    clearActiveStream();
    activeToolView = null;
    setChatBusy(false);
    setReactiveState('idle');
    safeClearPortrait();
    cancel().catch(() => {});
  } else {
    safeClearPortrait();
  }
}

function renderActiveSessionThread() {
  clearActiveErrorCard();
  chatThread.replaceChildren();
  const sess = getActiveSession();
  if (!sess || sess.messages.length === 0) {
    chatThread.append(createEmptyStateNode());
    return;
  }
  const metaMap = sessionUiMeta.get(sess.id);
  for (let i = 0; i < sess.messages.length; i += 1) {
    const msg = sess.messages[i];
    const meta = metaMap ? metaMap.get(i) : null;
    const isLinuxOut = msg.role === 'assistant' && /\[exit code:\s*-?\d+\]/.test(msg.text);
    const { article } = buildMessageNode({
      role: msg.role,
      text: msg.text,
      index: i,
      fileName: meta ? meta.fileName : null,
      artifact: meta ? meta.artifact : null,
      toolEntries: meta ? meta.toolEntries : null,
      isLinuxOutput: isLinuxOut,
      byteCounter: utf8ByteLength,
      onCopy: handleCopyText,
      onEditResend: openEditModal,
      onRegenerate: handleRegenerate,
      onPreviewText: (title, text, exportName) => openPreviewModal({ title, text, exportName }),
      onExportArtifact: (art) => handleExportText(art.name, art.text, null),
    });
    chatThread.append(article);
  }
  stickToBottom = true;
  scrollThreadToBottom(true);
}

function startNewChat({ silent = false, skipPersist = false } = {}) {
  abortInFlightChatIfNeeded();

  // Reuse existing empty draft if we're already on one
  const current = getActiveSession();
  if (current && current.messages.length === 0) {
    rebuildAgentForSession(current);
    renderActiveSessionThread();
    if (!silent) {
      chatInput.focus();
    }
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
  renderActiveSessionThread();
  refreshHistoryDrawer();
  if (!skipPersist) {
    persistHistory();
  }
  if (!silent) {
    chatInput.focus();
  }
  return draft;
}

function switchToSession(sessionId) {
  if (sessionId === activeSessionId) return;
  const target = sessions.find((s) => s.id === sessionId);
  if (!target) return;

  abortInFlightChatIfNeeded();

  // Remove stale empty draft sessions when switching away
  sessions = sessions.filter((s) => s.id === target.id || s.messages.length > 0);
  activeSessionId = target.id;

  rebuildAgentForSession(target);
  renderActiveSessionThread();
  refreshHistoryDrawer();
  persistHistory();
}

function deleteSessionById(sessionId) {
  const idx = sessions.findIndex((s) => s.id === sessionId);
  if (idx === -1) return;

  const deletingActive = sessionId === activeSessionId;
  if (deletingActive) {
    abortInFlightChatIfNeeded();
  }

  sessions.splice(idx, 1);
  sessionUiMeta.delete(sessionId);

  if (deletingActive) {
    const nextSaved = sessions.find((s) => s.messages.length > 0);
    if (nextSaved) {
      activeSessionId = nextSaved.id;
      rebuildAgentForSession(nextSaved);
      renderActiveSessionThread();
    } else {
      activeSessionId = '';
      startNewChat({ silent: true });
    }
  }

  refreshHistoryDrawer();
  persistHistory();
}

function forkSessionAtPrefix(sourceSession, prefixLength, branchHintText) {
  abortInFlightChatIfNeeded();

  const prefixMessages = sourceSession.messages
    .slice(0, Math.max(0, prefixLength))
    .map((m) => ({ role: m.role, text: m.text }));

  const forked = {
    id: createSessionId(),
    title: deriveBranchTitle(sourceSession.title, branchHintText),
    updatedAt: Date.now(),
    messages: prefixMessages,
  };

  // Copy non-persistent UI metadata for the preserved prefix indices only
  const srcMeta = sessionUiMeta.get(sourceSession.id);
  if (srcMeta && prefixMessages.length > 0) {
    const dstMeta = ensureSessionMetaMap(forked.id);
    for (let i = 0; i < prefixMessages.length; i += 1) {
      if (srcMeta.has(i)) {
        dstMeta.set(i, { ...srcMeta.get(i) });
      }
    }
  }

  // Prune empty drafts, keep original session intact, insert fork at top
  sessions = sessions.filter((s) => s.messages.length > 0);
  sessions.unshift(forked);
  if (sessions.length > HISTORY_LIMITS.MAX_SESSIONS) {
    const removed = sessions.splice(HISTORY_LIMITS.MAX_SESSIONS);
    for (const r of removed) {
      sessionUiMeta.delete(r.id);
    }
  }

  activeSessionId = forked.id;
  rebuildAgentForSession(forked);
  renderActiveSessionThread();
  refreshHistoryDrawer();
  if (forked.messages.length > 0) {
    persistHistory();
  }
  return forked;
}

async function initHistory() {
  historyLoadPromise = (async () => {
    try {
      const raw = await loadHistory();
      const store = normalizeLoadedStore(raw);
      historyReady = true;
      historyLoadFailed = false;

      // Preserve any messages the user may have already sent while history was loading
      const inFlightNonEmpty = sessions.filter((s) => s.messages.length > 0);
      if (inFlightNonEmpty.length > 0) {
        const merged = [...inFlightNonEmpty];
        const existingIds = new Set(merged.map((s) => s.id));
        for (const s of store.sessions) {
          if (!existingIds.has(s.id)) merged.push(s);
        }
        merged.sort((a, b) => b.updatedAt - a.updatedAt);
        sessions = merged.slice(0, HISTORY_LIMITS.MAX_SESSIONS);
        refreshHistoryDrawer();
        persistHistory();
        return;
      }

      sessions = store.sessions;
      if (store.activeId && sessions.some((s) => s.id === store.activeId)) {
        activeSessionId = store.activeId;
        const active = getActiveSession();
        rebuildAgentForSession(active);
        renderActiveSessionThread();
      } else {
        activeSessionId = '';
        startNewChat({ silent: true, skipPersist: true });
      }
      refreshHistoryDrawer();
    } catch (_) {
      // Load failure MUST NOT overwrite existing persisted history.
      historyReady = false;
      historyLoadFailed = true;
      showNotice('本地对话历史读取失败，当前使用临时会话，不会覆盖已有记录。', 'warn', 6000);
      refreshHistoryDrawer();
    }
  })();
  return historyLoadPromise;
}

// ==================== Chat Submission & Branching ====================
function setChatBusy(busy, isLinux = false) {
  chatBusy = busy;
  chatBusyIsLinux = busy && isLinux;
  chatInput.readOnly = busy;
  sendBtn.hidden = busy;
  sendBtn.disabled = busy;
  stopBtn.hidden = !busy;
  stopBtn.setAttribute('aria-label', chatBusyIsLinux ? '停止 Linux 命令' : '停止生成');
}

async function submitChatMessage(explicitText) {
  if (chatBusy) {
    showNotice(chatBusyIsLinux ? 'Linux 命令仍在执行中，可点击「停止」。' : '正在回复中，请稍候或点击「停止」。', '', 2600);
    return;
  }

  const rawText = typeof explicitText === 'string' ? explicitText : chatInput.value;
  const trimmed = rawText.trim();
  if (!trimmed) {
    chatInput.focus();
    return;
  }

  if (typeof explicitText === 'string') {
    chatInput.value = explicitText;
    autoResizeComposer();
  }

  let sess = getActiveSession();
  if (!sess) {
    sess = startNewChat({ silent: true });
  }
  if (!agent) {
    rebuildAgentForSession(sess);
  }

  clearActiveErrorCard();
  const emptyEl = chatThread.querySelector('#emptyState');
  if (emptyEl) emptyEl.remove();

  const reqEpoch = chatEpoch;
  turnSeq += 1;
  activeTurnSeq = turnSeq;
  const reqTurn = activeTurnSeq;
  const reqSessionId = sess.id;
  const reqVisEpoch = visibilityEpoch;
  const isLinuxReq = isLinuxLikeCommand(trimmed);
  const fileSnapshot = !isLinuxReq && currentFile
    ? { name: currentFile.name, text: currentFile.text }
    : null;

  let portraitTicket = null;
  if (!document.hidden) {
    try {
      const dlg = getPortraitDialog();
      portraitTicket = dlg ? dlg.begin() : null;
    } catch (_) {
      portraitTicket = null;
    }
  }
  activePortraitTicket = portraitTicket;

  setChatBusy(true, isLinuxReq);
  setReactiveState(
    isLinuxReq ? 'approval' : 'thinking',
    isLinuxReq
      ? '等待原生确认或执行 Linux 命令…'
      : modelState.ready
        ? '正在思考…'
        : '正在处理…'
  );

  // Optimistic user bubble
  const optimisticIndex = sess.messages.length;
  const { article: optimisticRow } = buildMessageNode({
    role: 'user',
    text: trimmed,
    index: optimisticIndex,
    fileName: fileSnapshot ? fileSnapshot.name : null,
    streaming: true,
    byteCounter: utf8ByteLength,
    onCopy: handleCopyText,
  });
  chatThread.append(optimisticRow);
  stickToBottom = true;
  scrollThreadToBottom(true);

  const streamHolder = { epoch: reqEpoch, turnSeq: reqTurn, row: null, bubble: null, text: '', rafId: 0 };
  activeStream = streamHolder;

  const toolCard = createToolActivityCard();
  const toolTracker = { epoch: reqEpoch, turnSeq: reqTurn, card: toolCard, mounted: false };
  activeToolView = toolTracker;

  let succeeded = false;
  let failureMessage = '';
  let failureCancelled = false;

  try {
    const result = await agent.send(trimmed, fileSnapshot);
    if (reqEpoch !== chatEpoch || reqTurn !== activeTurnSeq || activeSessionId !== reqSessionId) {
      return; // Session switched, forked, or cleared while in flight; drop stale response.
    }

    if (!result || typeof result !== 'object') {
      failureMessage = '收到无效回复，原文已保留，请手动重试。';
      return;
    }

    if (result.status === 'ok') {
      succeeded = true;
      if (activeStream === streamHolder) {
        clearActiveStream();
      }
      if (toolTracker.mounted && toolCard.element.parentNode) {
        toolCard.element.parentNode.removeChild(toolCard.element);
      }

      const replyText = typeof result.text === 'string' ? result.text : '';
      const toolSnapshot = toolCard.hasEntries() ? toolCard.snapshot() : null;

      // Remove optimistic row and commit plain messages to session
      optimisticRow.remove();

      const wasEmpty = sess.messages.length === 0;
      const userIdx = sess.messages.length;
      sess.messages.push({ role: 'user', text: trimmed });
      const assistantIdx = sess.messages.length;
      sess.messages.push({ role: 'assistant', text: replyText });

      // Enforce 100-message cap per session cleanly
      if (sess.messages.length > HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION) {
        const dropCount = sess.messages.length - HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION;
        sess.messages.splice(0, dropCount);
        sessionUiMeta.delete(sess.id);
      } else {
        const metaMap = ensureSessionMetaMap(sess.id);
        if (fileSnapshot) {
          metaMap.set(userIdx, { fileName: fileSnapshot.name });
        }
        if (result.artifact || toolSnapshot) {
          metaMap.set(assistantIdx, {
            artifact: result.artifact || null,
            toolEntries: toolSnapshot,
          });
        }
      }

      if (wasEmpty || !sess.title || sess.title === '新对话') {
        sess.title = deriveSessionTitle(trimmed, '新对话');
      }
      sess.updatedAt = Date.now();

      // Re-order sessions chronologically and cap to 30
      sessions.sort((a, b) => b.updatedAt - a.updatedAt);
      if (sessions.length > HISTORY_LIMITS.MAX_SESSIONS) {
        const removed = sessions.splice(HISTORY_LIMITS.MAX_SESSIONS);
        for (const r of removed) {
          sessionUiMeta.delete(r.id);
        }
      }

      chatInput.value = '';
      autoResizeComposer();
      setReactiveState('idle');

      renderActiveSessionThread();
      refreshHistoryDrawer();
      persistHistory();

      // Subtle portrait reaction playback with strict epoch & foreground guard
      const reaction = result.reaction;
      const reactionValid = reaction === 'wink' || reaction === 'smile' || reaction === 'surprise';
      if (
        reactionValid &&
        portraitTicket &&
        activePortraitTicket === portraitTicket &&
        reqVisEpoch === visibilityEpoch &&
        reqEpoch === chatEpoch &&
        !document.hidden
      ) {
        activePortraitTicket = null;
        try {
          const dlg = getPortraitDialog();
          if (dlg) dlg.play(portraitTicket, reaction);
        } catch (_) {
          // Ignore portrait playback error
        }
      } else if (activePortraitTicket === portraitTicket) {
        activePortraitTicket = null;
      }
      return;
    }

    // Specific sanitized error message preserved verbatim
    failureMessage =
      typeof result.text === 'string' && result.text.trim().length > 0
        ? result.text.trim()
        : '本次请求未完成，原文已保留，请手动重试。';
    failureCancelled = /已取消|已停止/.test(failureMessage);
  } catch (err) {
    if (reqEpoch !== chatEpoch || reqTurn !== activeTurnSeq || activeSessionId !== reqSessionId) {
      return;
    }
    failureMessage =
      err && typeof err.message === 'string' && err.message.trim().length > 0
        ? err.message.trim()
        : '执行过程发生错误，原文已保留，请手动重试。';
    failureCancelled = Boolean(err && err.cancelled);
  } finally {
    if (reqEpoch === chatEpoch && reqTurn === activeTurnSeq && activeSessionId === reqSessionId) {
      if (activeStream === streamHolder) {
        clearActiveStream();
        activeStream = null;
      }
      if (activeToolView === toolTracker) {
        activeToolView = null;
      }
      setChatBusy(false);

      if (!succeeded) {
        optimisticRow.remove();
        if (toolTracker.mounted && toolCard.element.parentNode) {
          toolCard.element.parentNode.removeChild(toolCard.element);
        }
        if (activePortraitTicket === portraitTicket) {
          activePortraitTicket = null;
        }
        if (sess.messages.length === 0 && !chatThread.querySelector('#emptyState')) {
          chatThread.append(createEmptyStateNode());
        }

        const mentionsRuntime = /Miuin Runtime|Runtime/i.test(failureMessage);
        if (mentionsRuntime) {
          refreshRuntimeStatus();
        }

        // Preserve user's original prompt in composer and show specific error card with manual retry
        chatInput.value = trimmed;
        autoResizeComposer();
        setReactiveState(failureCancelled ? 'idle' : 'error');

        const errNode = buildErrorCard({
          message: failureMessage,
          isCancelled: failureCancelled,
          isLinux: isLinuxReq,
          mentionsRuntime,
          onRetry: () => {
            clearActiveErrorCard();
            setReactiveState('idle');
            if (isLinuxReq) {
              // Never auto-replay shell commands: fill composer for explicit manual send
              chatInput.value = trimmed;
              autoResizeComposer();
              chatInput.focus();
            } else {
              submitChatMessage(trimmed);
            }
          },
          onOpenRuntime: () => {
            openToolsSheet('general');
          },
          onDismiss: () => {
            clearActiveErrorCard();
            setReactiveState('idle');
          },
        });
        activeErrorCard = errNode;
        chatThread.append(errNode);
        scrollThreadToBottom(true);
      }
    }
  }
}

function openEditModal(msgIndex) {
  const sess = getActiveSession();
  if (!sess || typeof msgIndex !== 'number' || !sess.messages[msgIndex]) return;
  const msg = sess.messages[msgIndex];
  if (msg.role !== 'user') return;

  pendingEditIndex = msgIndex;
  editTextarea.value = msg.text;
  updateEditModalLabels(msg.text);
  editModal.hidden = false;
  editTextarea.focus();
  editTextarea.setSelectionRange(editTextarea.value.length, editTextarea.value.length);
}

function updateEditModalLabels(text) {
  const isLinux = isLinuxLikeCommand(text);
  if (isLinux) {
    editBranchNote.textContent =
      '原对话将完整保留；Linux 命令不会自动重放，确认后将创建分支并填入输入框供手动发送并确认。';
    editConfirmBtn.textContent = '分支并填入';
  } else {
    editBranchNote.textContent =
      '原对话将完整保留；修改后的内容会从此处创建新的分支对话并重新发送。';
    editConfirmBtn.textContent = '分支并发送';
  }
}

function closeEditModal() {
  editModal.hidden = true;
  pendingEditIndex = null;
}

function confirmEditBranch() {
  const sess = getActiveSession();
  const idx = pendingEditIndex;
  if (!sess || typeof idx !== 'number' || !sess.messages[idx]) {
    closeEditModal();
    return;
  }
  const newText = editTextarea.value.trim();
  if (!newText) {
    editTextarea.focus();
    return;
  }

  closeEditModal();
  forkSessionAtPrefix(sess, idx, newText);

  if (isLinuxLikeCommand(newText)) {
    chatInput.value = newText;
    autoResizeComposer();
    chatInput.focus();
    showNotice('已创建分支并保留原对话。Linux 命令不会自动重放，请手动点击发送。', 'ok', 5000);
  } else {
    submitChatMessage(newText);
  }
}

function handleRegenerate(assistantIndex) {
  const sess = getActiveSession();
  if (!sess || typeof assistantIndex !== 'number' || assistantIndex < 1) return;
  const userIndex = assistantIndex - 1;
  const userMsg = sess.messages[userIndex];
  if (!userMsg || userMsg.role !== 'user') return;

  const userText = userMsg.text;
  forkSessionAtPrefix(sess, userIndex, userText);

  if (isLinuxLikeCommand(userText)) {
    // Explicit rule: NEVER automatically replay shell commands on regenerate.
    chatInput.value = userText;
    autoResizeComposer();
    chatInput.focus();
    showNotice('已创建分支并保留原对话。Linux 命令不会自动重放，原命令已填入输入框，如需重跑请手动发送并确认。', 'warn', 5500);
    return;
  }

  submitChatMessage(userText);
}

// ==================== Model & Runtime Status ====================
function updateModelUI() {
  const online = Boolean(modelState.ready && isModelBridgeAvailable());
  modelDot.classList.toggle('online', online);
  if (online) {
    const label = modelState.model || modelState.host || '已连接模型';
    modelBadge.textContent = label;
    settingsBtn.title = `当前模型：${label}（${modelState.host || 'HTTPS'}）· 点击打开设置`;
    toolsModelStatePill.textContent = '已启用';
    toolsModelStatePill.className = 'status-pill ready';
    toolsModelDesc.textContent = `已连接 ${modelState.host || 'HTTPS 服务'}${modelState.model ? ` · ${modelState.model}` : ''}。API Key 仅加密保存在原生层。`;
  } else {
    modelBadge.textContent = '离线模式';
    settingsBtn.title = modelState.enabled
      ? '模型配置尚未就绪，当前使用离线模式 · 点击打开设置'
      : '当前使用本地离线模式 · 点击打开模型设置';
    toolsModelStatePill.textContent = '离线模式';
    toolsModelStatePill.className = 'status-pill';
    toolsModelDesc.textContent = modelState.enabled
      ? '模型开关已开启但尚未配置完整的 HTTPS 端点、模型或密钥，当前使用本地离线模式。'
      : '当前使用本地离线模式。可在设置中配置 OpenAI / DeepSeek 兼容 HTTPS 服务，密钥仅加密保存在原生层。';
  }
}

function updateRuntimeUI() {
  const st = runtimeState || {};
  const ready = st.state === 'ready';
  if (ready) {
    runtimeStatePill.textContent = '已就绪';
    runtimeStatePill.className = 'status-pill ready';
    runtimeStatusDesc.textContent =
      typeof st.message === 'string' && st.message.trim()
        ? st.message.trim()
        : 'Miuin Runtime 已连接，可通过 /linux <单行命令> 使用 Linux 工具。';
    runtimeOpenBtn.hidden = !st.installed;
  } else {
    runtimeStatePill.textContent = st.installed ? '需激活' : '未就绪';
    runtimeStatePill.className = 'status-pill warn';
    runtimeStatusDesc.textContent =
      typeof st.message === 'string' && st.message.trim()
        ? st.message.trim()
        : 'Linux 工具当前不可用。安装或激活可选的 Miuin Runtime 后点击「重新检测」。';
    runtimeOpenBtn.hidden = !st.installed;
  }

  const hostOk = isHostAvailable();
  const linuxOk = isLinuxAvailable();
  if (hostOk && linuxOk && ready) {
    toolsHostStatus.textContent = '宿主 · Runtime 已连接';
  } else if (hostOk) {
    toolsHostStatus.textContent = 'Android 宿主已连接';
  } else {
    toolsHostStatus.textContent = '浏览器离线预览';
  }
}

async function refreshModelStatus() {
  const prevTargetKey = activeModelTargetKey;
  const prevModelName = modelState.model;

  if (isHostAvailable()) {
    try {
      const st = await modelStatus();
      modelState = {
        ready: Boolean(st && st.ready),
        enabled: Boolean(st && st.enabled),
        hasKey: Boolean(st && st.hasKey),
        model: st && typeof st.model === 'string' ? st.model.trim() : '',
        host: st && typeof st.host === 'string' ? st.host.trim() : '',
      };
    } catch (_) {
      // Preserve last known state on transient query failure
    }
  }

  const nextTargetKey = getModelTargetKey(modelState);
  const hostChanged = hasInitializedModelStatus && nextTargetKey !== prevTargetKey;
  const modelChangedSameHost = hasInitializedModelStatus && !hostChanged && modelState.model !== prevModelName;
  hasInitializedModelStatus = true;
  activeModelTargetKey = nextTargetKey;

  updateModelUI();

  const active = getActiveSession();
  if (hostChanged && (chatBusy || (active && active.messages.length > 0))) {
    // Safety invariant: Model config host change NEVER silently sends prior context to a different host.
    startNewChat({ silent: true });
    const targetDesc = modelState.ready
      ? modelState.host || modelState.model || '新模型服务'
      : '离线模式';
    showNotice(
      `模型服务已切换为 ${targetDesc}，已自动开启空白新对话，避免将先前内容发送到新服务商；原对话已保存在历史记录中。`,
      'warn',
      6500
    );
    return;
  }

  const desiredMode = modelState.ready && isModelBridgeAvailable() ? 'model' : 'offline';
  if (!agent || hostChanged || modelChangedSameHost || agent.__mode !== desiredMode) {
    if (chatBusy) {
      abortInFlightChatIfNeeded();
    }
    rebuildAgentForSession(active);
  }
}

async function refreshRuntimeStatus() {
  if (!isRuntimeStatusAvailable()) {
    runtimeState = {
      state: 'error',
      ready: false,
      installed: false,
      message: '当前环境未连接支持 Miuin Runtime 的宿主，Linux 工具不可用。',
    };
    updateRuntimeUI();
    return;
  }
  try {
    const st = await runtimeStatus();
    runtimeState = st && typeof st === 'object' ? st : { state: 'error', ready: false };
  } catch (err) {
    runtimeState = {
      state: 'error',
      ready: false,
      installed: false,
      message: (err && err.message) || '检测 Miuin Runtime 状态失败，请重新检测。',
    };
  }
  updateRuntimeUI();
}

// ==================== File Attachment & Export ====================
function updateFileUI() {
  if (!currentFile) {
    attachStrip.hidden = true;
    toolsFileEmpty.hidden = false;
    toolsFileLoaded.hidden = true;
    toolsIndicator.hidden = true;
    useFileInSandboxBtn.disabled = true;
    return;
  }
  const bytes = utf8ByteLength(currentFile.text);
  const sizeLabel = formatBytes(bytes);

  attachStrip.hidden = false;
  attachName.textContent = currentFile.name;
  attachName.title = currentFile.name;
  attachSize.textContent = sizeLabel;

  toolsFileEmpty.hidden = true;
  toolsFileLoaded.hidden = false;
  toolsFileName.textContent = currentFile.name;
  toolsFileName.title = currentFile.name;
  toolsFileSize.textContent = sizeLabel;

  toolsIndicator.hidden = false;
  useFileInSandboxBtn.disabled = false;
}

async function handlePickFile() {
  try {
    const file = await pick();
    currentFile = { name: file.name, text: file.text };
    updateFileUI();
    showNotice(`已附加文件：${file.name}（${formatBytes(utf8ByteLength(file.text))}）`, 'ok', 3200);
  } catch (err) {
    const msg = err && err.message ? err.message : '未能导入文件。';
    showNotice(msg, err && err.cancelled ? '' : 'error', 4000);
  }
}

async function handleExportText(name, text, sandboxTargetEl = null) {
  const trimmedName = (name || '').trim() || 'export.txt';
  if (sandboxTargetEl) {
    setSandboxStatus(`正在导出 ${trimmedName}…`);
  }
  try {
    const saved = await save(trimmedName, text);
    if (saved) {
      if (sandboxTargetEl) setSandboxStatus(`已导出 ${trimmedName}。`, 'ok');
      else showNotice(`已成功导出 ${trimmedName}。`, 'ok', 3200);
    } else {
      if (sandboxTargetEl) setSandboxStatus('导出未完成，请重试。', 'error');
      else showNotice('导出未完成，请重试。', 'error', 3600);
    }
  } catch (err) {
    const msg = err && err.message ? err.message : '导出失败，请重试。';
    const tone = err && err.cancelled ? '' : 'error';
    if (sandboxTargetEl) setSandboxStatus(msg, tone);
    else showNotice(msg, tone, 3800);
  }
}

async function handleCopyText(text, triggerBtn = null) {
  const ok = await copyTextToClipboard(text);
  if (triggerBtn) {
    flashButtonFeedback(triggerBtn, '已复制', '复制失败', ok);
  } else {
    showNotice(ok ? '已复制到剪贴板。' : '复制失败，请手动选择文本。', ok ? 'ok' : 'warn', 2200);
  }
}

// ==================== Drawer, Sheet & Modals ====================
function openHistoryDrawer() {
  refreshHistoryDrawer();
  historyDrawer.hidden = false;
  historyBtn.setAttribute('aria-expanded', 'true');
  closeHistoryBtn.focus();
}

function closeHistoryDrawer() {
  historyDrawer.hidden = true;
  historyBtn.setAttribute('aria-expanded', 'false');
}

function switchToolsTab(tabName) {
  const isGeneral = tabName !== 'sandbox';
  for (const btn of sheetTabBtns) {
    const active = btn.dataset.sheetTab === (isGeneral ? 'general' : 'sandbox');
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-selected', String(active));
  }
  toolsPaneGeneral.hidden = !isGeneral;
  toolsPaneSandbox.hidden = isGeneral;
}

function openToolsSheet(tabName = 'general') {
  switchToolsTab(tabName);
  updateFileUI();
  updateModelUI();
  updateRuntimeUI();
  toolsSheet.hidden = false;
  toolsBtn.setAttribute('aria-expanded', 'true');
  closeToolsBtn.focus();
}

function closeToolsSheet() {
  toolsSheet.hidden = true;
  toolsBtn.setAttribute('aria-expanded', 'false');
}

function openConfirmModal({ title, desc, okLabel = '确认', onConfirm }) {
  confirmTitle.textContent = title;
  confirmDesc.textContent = desc;
  confirmOkBtn.textContent = okLabel;
  pendingConfirmAction = onConfirm;
  confirmModal.hidden = false;
  confirmCancelBtn.focus();
}

function closeConfirmModal() {
  confirmModal.hidden = true;
  pendingConfirmAction = null;
}

function openPreviewModal({ title, text, exportName = null }) {
  const safe = String(text ?? '');
  modalPreviewText = safe;
  previewTitle.textContent = title || '文本预览';
  previewMeta.textContent = `${formatBytes(utf8ByteLength(safe))} · 纯文本`;
  previewBody.textContent = safe;
  if (exportName) {
    modalExportPayload = { name: exportName, text: safe };
    modalExportBtn.hidden = false;
  } else {
    modalExportPayload = null;
    modalExportBtn.hidden = true;
  }
  previewModal.hidden = false;
  modalCloseBtn.focus();
}

function closePreviewModal() {
  previewModal.hidden = true;
  modalExportPayload = null;
  modalPreviewText = '';
}

// ==================== ES5 Sandbox Controller (Secondary Tools Sheet) ====================
function setSandboxStatus(text, tone = '') {
  sandboxStatus.textContent = text;
  sandboxStatus.className = tone ? `sandbox-status ${tone}` : 'sandbox-status';
}

function updateSandboxByteCounters() {
  const cBytes = utf8ByteLength(sandboxCode.value);
  codeBytesEl.textContent = `${cBytes} / ${LIMITS.CODE_BYTES} B`;
  codeBytesEl.classList.toggle('over', cBytes > LIMITS.CODE_BYTES);

  const iBytes = utf8ByteLength(sandboxInput.value);
  inputBytesEl.textContent = `${iBytes} / ${LIMITS.INPUT_BYTES} B`;
  inputBytesEl.classList.toggle('over', iBytes > LIMITS.INPUT_BYTES);
}

function setSandboxState(state, label, timingText = '') {
  sandboxBadge.className = `result-badge ${state}`;
  sandboxBadge.textContent = label;
  sandboxTiming.textContent = timingText;
}

function setSandboxBusy(busy) {
  sandboxBusy = busy;
  runSandboxBtn.disabled = busy;
  cancelSandboxBtn.disabled = !busy;
}

function loadSandboxExample(key) {
  const ex = SANDBOX_EXAMPLES[key];
  if (!ex) return;
  sandboxCode.value = ex.code;
  sandboxInput.value = ex.input;
  sandboxExportName.value = ex.filename;
  updateSandboxByteCounters();
  setSandboxStatus('已载入内置示例。', 'ok');
}

function setSandboxResult(text, allowExport) {
  lastSandboxResultText = text;
  sandboxOutput.textContent = text;
  expandSandboxResultBtn.disabled = !allowExport;
  exportSandboxResultBtn.disabled = !allowExport;
}

async function handleRunSandbox() {
  if (sandboxBusy) return;

  const code = sandboxCode.value;
  if (!code.trim()) {
    setSandboxStatus('请输入 ES5 函数体代码。', 'error');
    return;
  }
  if (utf8ByteLength(code) > LIMITS.CODE_BYTES) {
    setSandboxStatus('脚本代码超过 8 KiB UTF-8 限制，请精简后再运行。', 'error');
    return;
  }

  const rawJson = sandboxInput.value.trim();
  if (utf8ByteLength(rawJson || 'null') > LIMITS.INPUT_BYTES) {
    setSandboxStatus('输入 JSON 超过 64 KiB UTF-8 限制。', 'error');
    return;
  }

  let parsedInput;
  try {
    parsedInput = rawJson === '' ? null : JSON.parse(rawJson);
  } catch (err) {
    setSandboxStatus(`输入 JSON 格式错误：${err.message}`, 'error');
    setSandboxState('error', '输入无效');
    return;
  }

  sandboxRunSeq += 1;
  const seq = sandboxRunSeq;
  const startedAt = performance.now();

  setSandboxBusy(true);
  setSandboxState('running', '运行中…', '超时 3s');
  setSandboxStatus('正在通过隔离沙盒执行…');
  setSandboxResult('正在执行，请稍候…', false);

  try {
    const value = await run(code, parsedInput);
    if (seq !== sandboxRunSeq) return;

    const elapsed = Math.round(performance.now() - startedAt);
    const formatted = JSON.stringify(value === undefined ? null : value, null, 2);
    const outBytes = utf8ByteLength(formatted);

    setSandboxState('ok', '运行成功', `${elapsed} ms · ${formatBytes(outBytes)}`);
    setSandboxResult(formatted, true);
    setSandboxStatus('沙盒执行完成。', 'ok');
    sandboxResultCard.scrollIntoView({ behavior: 'auto', block: 'nearest' });
  } catch (err) {
    if (seq !== sandboxRunSeq) return;
    const elapsed = Math.round(performance.now() - startedAt);
    const isCancelled = Boolean(err && err.cancelled);
    const msg = err && err.message ? err.message : '沙盒运行失败。';

    setSandboxState(isCancelled ? 'cancelled' : 'error', isCancelled ? '已取消' : '运行失败', `${elapsed} ms`);
    setSandboxResult(msg, false);
    setSandboxStatus(msg, isCancelled ? '' : 'error');
    sandboxResultCard.scrollIntoView({ behavior: 'auto', block: 'nearest' });
  } finally {
    if (seq === sandboxRunSeq) {
      setSandboxBusy(false);
    }
  }
}

async function handleCancelSandbox() {
  if (!sandboxBusy) return;
  sandboxRunSeq += 1;
  setSandboxBusy(false);
  setSandboxState('cancelled', '已取消');
  setSandboxResult('已手动取消本次沙盒运行。', false);
  setSandboxStatus('已取消本次沙盒运行。');
  try {
    await cancel();
  } catch (_) {
    // Ignore
  }
}

// ==================== Event Wiring ====================
portraitFrame.addEventListener('load', adaptEmbeddedPortraitChrome);

togglePortraitBtn.addEventListener('click', () => {
  setPortraitCollapsed(!portraitCollapsed);
});

historyBtn.addEventListener('click', openHistoryDrawer);
closeHistoryBtn.addEventListener('click', closeHistoryDrawer);
historyDrawer.addEventListener('click', (e) => {
  if (e.target === historyDrawer) closeHistoryDrawer();
});
drawerNewChatBtn.addEventListener('click', () => {
  closeHistoryDrawer();
  startNewChat();
});

newChatBtn.addEventListener('click', () => startNewChat());

function handleOpenSettings() {
  try {
    openSettings();
  } catch (err) {
    showNotice((err && err.message) || '无法打开模型设置页。', 'error', 4000);
  }
}

settingsBtn.addEventListener('click', handleOpenSettings);
toolsSettingsBtn.addEventListener('click', handleOpenSettings);

toolsBtn.addEventListener('click', () => openToolsSheet('general'));
closeToolsBtn.addEventListener('click', closeToolsSheet);
toolsSheet.addEventListener('click', (e) => {
  if (e.target === toolsSheet) closeToolsSheet();
});
for (const btn of sheetTabBtns) {
  btn.addEventListener('click', () => switchToolsTab(btn.dataset.sheetTab));
}

chatNoticeClose.addEventListener('click', () => showNotice(''));

chatThread.addEventListener('scroll', () => {
  const distanceToBottom = chatThread.scrollHeight - chatThread.scrollTop - chatThread.clientHeight;
  stickToBottom = distanceToBottom < 48;
});

quickAttachBtn.addEventListener('click', handlePickFile);
toolsPickFileBtn.addEventListener('click', handlePickFile);

function handlePreviewCurrentFile() {
  if (!currentFile) return;
  openPreviewModal({ title: currentFile.name, text: currentFile.text });
}

function handleClearCurrentFile() {
  currentFile = null;
  updateFileUI();
  showNotice('已移除附加文件。', '', 2200);
}

attachPreviewBtn.addEventListener('click', handlePreviewCurrentFile);
toolsPreviewFileBtn.addEventListener('click', handlePreviewCurrentFile);
attachRemoveBtn.addEventListener('click', handleClearCurrentFile);
toolsClearFileBtn.addEventListener('click', handleClearCurrentFile);

toolsSummarizeFileBtn.addEventListener('click', () => {
  if (!currentFile) return;
  closeToolsSheet();
  submitChatMessage('汇总当前 CSV');
});

toolsSampleCsvBtn.addEventListener('click', () => {
  closeToolsSheet();
  submitChatMessage('汇总示例 CSV');
});

runtimeOpenBtn.addEventListener('click', () => {
  try {
    openRuntime();
  } catch (err) {
    showNotice((err && err.message) || '无法打开 Miuin Runtime。', 'error', 4000);
    refreshRuntimeStatus();
  }
});

runtimeRecheckBtn.addEventListener('click', async () => {
  runtimeRecheckBtn.disabled = true;
  runtimeStatusDesc.textContent = '正在重新检测 Miuin Runtime…';
  await refreshRuntimeStatus();
  runtimeRecheckBtn.disabled = false;
});

chatForm.addEventListener('submit', (e) => {
  e.preventDefault();
  submitChatMessage();
});

chatInput.addEventListener('input', autoResizeComposer);
chatInput.addEventListener('focus', () => {
  inputFocused = true;
  updateAdaptivePortrait();
});
chatInput.addEventListener('blur', () => {
  inputFocused = false;
  window.setTimeout(updateAdaptivePortrait, 120);
});
chatInput.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    if (!e.repeat) {
      submitChatMessage();
    }
  }
});

stopBtn.addEventListener('click', async () => {
  if (!chatBusy) return;
  setReactiveState('thinking', chatBusyIsLinux ? '正在停止 Linux 命令…' : '正在停止…');
  try {
    await cancel();
  } catch (_) {
    // Ignore cancellation error
  }
});

// Edit & Branch modal
editTextarea.addEventListener('input', () => updateEditModalLabels(editTextarea.value));
editCloseBtn.addEventListener('click', closeEditModal);
editCancelBtn.addEventListener('click', closeEditModal);
editConfirmBtn.addEventListener('click', confirmEditBranch);
editModal.addEventListener('click', (e) => {
  if (e.target === editModal) closeEditModal();
});

// Confirm modal
confirmCancelBtn.addEventListener('click', closeConfirmModal);
confirmOkBtn.addEventListener('click', () => {
  const fn = pendingConfirmAction;
  closeConfirmModal();
  if (typeof fn === 'function') fn();
});
confirmModal.addEventListener('click', (e) => {
  if (e.target === confirmModal) closeConfirmModal();
});

// Preview modal
modalCopyBtn.addEventListener('click', () => handleCopyText(modalPreviewText, modalCopyBtn));
modalCloseBtn.addEventListener('click', closePreviewModal);
modalExportBtn.addEventListener('click', () => {
  if (!modalExportPayload) return;
  handleExportText(
    modalExportPayload.name,
    modalExportPayload.text,
    !toolsSheet.hidden && !toolsPaneSandbox.hidden ? sandboxStatus : null
  );
});
previewModal.addEventListener('click', (e) => {
  if (e.target === previewModal) closePreviewModal();
});

// Sandbox events
for (const btn of exampleButtons) {
  btn.addEventListener('click', () => loadSandboxExample(btn.dataset.example));
}

useFileInSandboxBtn.addEventListener('click', () => {
  if (!currentFile) return;
  const payload = JSON.stringify({ name: currentFile.name, text: currentFile.text }, null, 2);
  if (utf8ByteLength(payload) > LIMITS.INPUT_BYTES) {
    setSandboxStatus('当前文件序列化后超过 64 KiB 限制，无法填入。', 'error');
    return;
  }
  sandboxInput.value = payload;
  updateSandboxByteCounters();
  setSandboxStatus(`已将 ${currentFile.name} 填入输入 JSON。`, 'ok');
});

sandboxCode.addEventListener('input', updateSandboxByteCounters);
sandboxInput.addEventListener('input', updateSandboxByteCounters);
runSandboxBtn.addEventListener('click', handleRunSandbox);
cancelSandboxBtn.addEventListener('click', handleCancelSandbox);
clearSandboxBtn.addEventListener('click', () => {
  if (sandboxBusy) return;
  setSandboxState('idle', '待运行');
  setSandboxResult('点击「运行沙盒」查看返回结果。', false);
  setSandboxStatus('');
});

expandSandboxResultBtn.addEventListener('click', () => {
  if (!lastSandboxResultText) return;
  const name = (sandboxExportName.value || '').trim() || 'sandbox-result.json';
  openPreviewModal({ title: name, text: lastSandboxResultText, exportName: name });
});

exportSandboxResultBtn.addEventListener('click', () => {
  if (!lastSandboxResultText) return;
  const name = (sandboxExportName.value || '').trim() || 'sandbox-result.json';
  handleExportText(name, lastSandboxResultText, sandboxStatus);
});

// Escape key dismissal
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Escape') return;
  if (!confirmModal.hidden) {
    closeConfirmModal();
  } else if (!editModal.hidden) {
    closeEditModal();
  } else if (!previewModal.hidden) {
    closePreviewModal();
  } else if (!toolsSheet.hidden) {
    closeToolsSheet();
  } else if (!historyDrawer.hidden) {
    closeHistoryDrawer();
  }
});

// Adaptive keyboard/viewport listeners
window.addEventListener('resize', updateAdaptivePortrait);
if (window.visualViewport) {
  window.visualViewport.addEventListener('resize', updateAdaptivePortrait);
}

// Background expiration & host resume lifecycle
function handleBackgroundHidden() {
  visibilityEpoch += 1;
  safeClearPortrait();
}

document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    handleBackgroundHidden();
  } else {
    refreshRuntimeStatus();
    refreshModelStatus();
  }
});
window.addEventListener('pagehide', handleBackgroundHidden);

window.onMiuinHostResume = () => {
  refreshModelStatus();
  refreshRuntimeStatus();
};
window.onMiuinHostNotice = (ev) => {
  if (ev && typeof ev.message === 'string' && ev.message.trim().length > 0) {
    showNotice(ev.message.trim(), 'warn', 5000);
  }
  refreshRuntimeStatus();
};

// ==================== Initial Bootstrap ====================
adaptEmbeddedPortraitChrome();
updateFileUI();
loadSandboxExample('reduce');
setSandboxStatus('');
// Start with clean empty draft immediately (zero auto-send), then reconcile once loadHistory() resolves
startNewChat({ silent: true, skipPersist: true });
updateModelUI();
updateRuntimeUI();
initHistory();
refreshModelStatus();
refreshRuntimeStatus();
