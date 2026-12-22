// Miuin Android 0.9.0-preview06 — Mobile Daily-Use Chat UI Orchestration (ESM)
// This module only binds DOM events and renders state. Portable state and data flow live in
// render-independent controllers:
//   - ui-chat-controller.js        (sessions, history, turns, streaming, reasoning, sources, branching)
//   - ui-tools-controller.js       (shared tool client, policy, session sync, task progress)
//   - ui-workspace-controller.js   (workspace navigation, preview/paging, create/edit/move/delete)
//   - ui-preferences-controller.js (assistant settings, presets CRUD/JSON, context window, summary, pin/exclude)
// Views (view-*.js) render DOM with text nodes only; raw tool args/output are never rendered.

import { renderMarkdown } from './render.js';
import {
  run,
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
  LIMITS,
  utf8ByteLength,
} from './bridge.js';
import { createChatController, getLocalCommandKind } from './ui-chat-controller.js';
import { createToolsController } from './ui-tools-controller.js';
import { createWorkspaceController } from './ui-workspace-controller.js';
import { createPreferencesController } from './ui-preferences-controller.js';
import { loadPreview06Adapters } from './ui-preview06-adapters.js';
import { workspaceAvailability } from './ui-tool-policy.js';
import {
  getFriendlyToolName,
  formatBytes,
  copyTextToClipboard,
  flashButtonFeedback,
  createEmptyStateNode,
  createToolActivityCard,
  createReasoningFoldout,
  buildSourcesStrip,
  buildMessageNode,
  buildErrorCard,
} from './view-chat.js';
import { renderHistoryList } from './view-history.js';
import { renderTaskProgress } from './view-tasks.js';
import { renderToolsPolicy } from './view-tools.js';
import { createWorkspaceView } from './view-workspace.js';
import { createAssistantView } from './view-assistant.js';

const $ = (sel) => document.querySelector(sel);

// ==================== DOM References ====================
const historyBtn = $('#historyBtn');
const settingsBtn = $('#settingsBtn');
const modelDot = $('#modelDot');
const modelBadge = $('#modelBadge');
const modeIndicatorBtn = $('#modeIndicatorBtn');
const modeIndicatorLabel = $('#modeIndicatorLabel');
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

// Session Task Progress
const taskProgressEl = $('#taskProgress');
const taskProgressLabel = $('#taskProgressLabel');
const taskProgressList = $('#taskProgressList');
const taskEls = { root: taskProgressEl, label: taskProgressLabel, list: taskProgressList };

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
const toolsPaneWorkspace = $('#toolsPaneWorkspace');
const toolsPaneSandbox = $('#toolsPaneSandbox');

// General pane: Files / Runtime / Policy / Model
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
const runtimePolicyHint = $('#runtimePolicyHint');

const policyCard = $('#policyCard');
const policyModePill = $('#policyModePill');
const policyDesc = $('#policyDesc');
const policyBudget = $('#policyBudget');
const policyStatus = $('#policyStatus');
const managePolicyBtn = $('#managePolicyBtn');
const refreshPolicyBtn = $('#refreshPolicyBtn');

const toolsModelStatePill = $('#toolsModelStatePill');
const toolsModelDesc = $('#toolsModelDesc');
const toolsSettingsBtn = $('#toolsSettingsBtn');
const toolsHostStatus = $('#toolsHostStatus');

const policyEls = {
  modeIndicatorBtn,
  modeIndicatorLabel,
  policyModePill,
  policyDesc,
  policyBudget,
  policyStatus,
  managePolicyBtn,
  refreshPolicyBtn,
  runtimePolicyHint,
};

// Workspace pane elements
const wsEls = {
  unavailableCard: $('#wsUnavailableCard'),
  unavailablePill: $('#wsUnavailablePill'),
  unavailableDesc: $('#wsUnavailableDesc'),
  openRuntimeBtn: $('#wsOpenRuntimeBtn'),
  managePolicyBtn: $('#wsManagePolicyBtn'),
  retryBtn: $('#wsRetryBtn'),
  browser: $('#wsBrowser'),
  pathLabel: $('#wsPathLabel'),
  upBtn: $('#wsUpBtn'),
  refreshBtn: $('#wsRefreshBtn'),
  importBtn: $('#wsImportBtn'),
  createBtn: $('#wsCreateBtn'),
  status: $('#wsStatus'),
  previewCard: $('#wsPreviewCard'),
  previewTitle: $('#wsPreviewTitle'),
  previewMeta: $('#wsPreviewMeta'),
  previewCloseBtn: $('#wsPreviewCloseBtn'),
  exportBtn: $('#wsExportBtn'),
  editBtn: $('#wsEditBtn'),
  moveBtn: $('#wsMoveBtn'),
  deleteBtn: $('#wsDeleteBtn'),
  prevPageBtn: $('#wsPrevPageBtn'),
  nextPageBtn: $('#wsNextPageBtn'),
  pageInfo: $('#wsPageInfo'),
  previewError: $('#wsPreviewError'),
  previewText: $('#wsPreviewText'),
  createCard: $('#wsCreateCard'),
  createCloseBtn: $('#wsCreateCloseBtn'),
  createPath: $('#wsCreatePath'),
  createText: $('#wsCreateText'),
  createCount: $('#wsCreateCount'),
  createError: $('#wsCreateError'),
  createSubmitBtn: $('#wsCreateSubmitBtn'),
  createCancelBtn: $('#wsCreateCancelBtn'),
  editCard: $('#wsEditCard'),
  editCloseBtn: $('#wsEditCloseBtn'),
  editPathLabel: $('#wsEditPathLabel'),
  editUsePreviewBtn: $('#wsEditUsePreviewBtn'),
  editOld: $('#wsEditOld'),
  editNew: $('#wsEditNew'),
  editError: $('#wsEditError'),
  editPreviewBtn: $('#wsEditPreviewBtn'),
  editConfirmBtn: $('#wsEditConfirmBtn'),
  editCancelBtn: $('#wsEditCancelBtn'),
  editDiff: $('#wsEditDiff'),
  editDiffMeta: $('#wsEditDiffMeta'),
  editDiffBody: $('#wsEditDiffBody'),
  moveCard: $('#wsMoveCard'),
  moveCloseBtn: $('#wsMoveCloseBtn'),
  moveFromLabel: $('#wsMoveFromLabel'),
  moveTo: $('#wsMoveTo'),
  moveError: $('#wsMoveError'),
  moveSubmitBtn: $('#wsMoveSubmitBtn'),
  moveCancelBtn: $('#wsMoveCancelBtn'),
  list: $('#wsList'),
  listHint: $('#wsListHint'),
  listError: $('#wsListError'),
  moreBtn: $('#wsMoreBtn'),
};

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

// Assistant & Context Sheet
const assistantSheet = $('#assistantSheet');
const assistantEls = {
  sheetBackdrop: assistantSheet,
  closeSheetBtn: $('#closeAssistantBtn'),
  assistantBtn: $('#assistantBtn'),
  assistantBtnLabel: $('#assistantBtnLabel'),
  assistantDirtyDot: $('#assistantDirtyDot'),
  contextMeterBtn: $('#contextMeterBtn'),
  contextMeterFill: $('#contextMeterFill'),
  contextMeterLabel: $('#contextMeterLabel'),
  webIndicatorBtn: $('#webIndicatorBtn'),
  webIndicatorLabel: $('#webIndicatorLabel'),
  policyWebSummary: $('#policyWebSummary'),
  policyWebSettingsBtn: $('#policyWebSettingsBtn'),
  toolsWebStatePill: $('#toolsWebStatePill'),
  toolsWebDesc: $('#toolsWebDesc'),
  toolsWebToggleBtn: $('#toolsWebToggleBtn'),
  toolsWebSettingsBtn: $('#toolsWebSettingsBtn'),
  tabSettings: $('#assistantTabSettings'),
  tabContext: $('#assistantTabContext'),
  paneSettings: $('#assistantPaneSettings'),
  paneContext: $('#assistantPaneContext'),
  prefDirtyPill: $('#prefDirtyPill'),
  prefSaveBtn: $('#prefSaveBtn'),
  prefDiscardBtn: $('#prefDiscardBtn'),
  prefSaveStatus: $('#prefSaveStatus'),
  prefGlobalPrompt: $('#prefGlobalPrompt'),
  prefGlobalTokens: $('#prefGlobalTokens'),
  presetCountHint: $('#presetCountHint'),
  presetList: $('#presetList'),
  presetNewBtn: $('#presetNewBtn'),
  presetEditorCard: $('#presetEditorCard'),
  presetNameInput: $('#presetNameInput'),
  presetPromptInput: $('#presetPromptInput'),
  presetDeleteBtn: $('#presetDeleteBtn'),
  presetJsonArea: $('#presetJsonArea'),
  presetExportBtn: $('#presetExportBtn'),
  presetCopyJsonBtn: $('#presetCopyJsonBtn'),
  presetImportBtn: $('#presetImportBtn'),
  presetJsonStatus: $('#presetJsonStatus'),
  prefSessionTitleHint: $('#prefSessionTitleHint'),
  prefSessionInstruction: $('#prefSessionInstruction'),
  promptPreviewTokens: $('#promptPreviewTokens'),
  promptPreviewCaps: $('#promptPreviewCaps'),
  promptPreviewText: $('#promptPreviewText'),
  promptPreviewExpandBtn: $('#promptPreviewExpandBtn'),
  ctxMeterBarFill: $('#ctxMeterBarFill'),
  ctxMeterDetail: $('#ctxMeterDetail'),
  ctxWindowPresetBtns: Array.from(document.querySelectorAll('[data-ctx-window]')),
  prefContextWindow: $('#prefContextWindow'),
  prefAutoCompact: $('#prefAutoCompact'),
  ctxCompactedBadge: $('#ctxCompactedBadge'),
  prefSessionSummary: $('#prefSessionSummary'),
  prefCompactedCount: $('#prefCompactedCount'),
  ctxLocalSummaryBtn: $('#ctxLocalSummaryBtn'),
  ctxModelSummaryBtn: $('#ctxModelSummaryBtn'),
  ctxClearSummaryBtn: $('#ctxClearSummaryBtn'),
  ctxSummaryStatus: $('#ctxSummaryStatus'),
  ctxMarksCount: $('#ctxMarksCount'),
  ctxClearMarksBtn: $('#ctxClearMarksBtn'),
  ctxMsgList: $('#ctxMsgList'),
  ctxPreviewMeta: $('#ctxPreviewMeta'),
  ctxPreviewList: $('#ctxPreviewList'),
  ctxPreviewExpandBtn: $('#ctxPreviewExpandBtn'),
};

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

// ==================== Shared Controllers ====================
let chatController = null;
let assistantView = null;
let runtimeState = { state: 'unknown', ready: false, installed: false, message: '' };
let lastKnownRuntimeReady = false;

const toolsController = createToolsController({
  getSessionId: () => (chatController ? chatController.getActiveSessionId() : '') || '',
});

function computeRuntimeReady() {
  const policy = toolsController.getState().policy;
  if (policy && typeof policy.runtimeReady === 'boolean') {
    return policy.runtimeReady;
  }
  return Boolean(runtimeState && (runtimeState.state === 'ready' || runtimeState.ready === true));
}

const preferencesController = createPreferencesController({
  getActiveSessionId: () => (chatController ? chatController.getActiveSessionId() : '') || '',
  onSaved: () => {
    if (chatController) chatController.recreateAgent();
    renderActiveSessionThread();
    if (assistantView) assistantView.render();
  },
  onWebStateChanged: () => {
    if (chatController) chatController.recreateAgent();
    if (assistantView) assistantView.render();
  },
});

chatController = createChatController({
  toolClient: toolsController.client,
  beforeTurn: (sessionId) => toolsController.ensureSession(sessionId),
  getEffectivePreferences: (sessionId) =>
    preferencesController.getEffective(sessionId, { useDraft: false }),
  getRuntimeReady: () => computeRuntimeReady(),
  getWebState: () => preferencesController.getState().webState,
  getWebEnabled: () => preferencesController.getWebRoute().webEnabled,
  getNativeWeb: () => preferencesController.getWebRoute().nativeWeb,
});
const workspaceController = createWorkspaceController({
  client: toolsController.client,
  getAvailability: () => workspaceAvailability(toolsController.getState()),
});

// ==================== UI-Only Transient State ====================
let activeSessionId = '';
let modelState = { ready: false, enabled: false, hasKey: false, model: '', host: '' };

// Memory-only UI metadata per session (artifacts, tool summaries, reasoning, sources, attachment tags) — NEVER persisted
const sessionUiMeta = new Map();

let currentFile = null; // null | { name: string, text: string } — memory only, never persisted

let chatBusy = false;
let chatBusyKind = '';
let activeTurnId = 0;
let visibilityEpoch = 0;
let turnToolTimeline = null; // { turnId }
let activePortraitTicket = null;
let activeTurnTicket = null; // { turnId, ticket, visibilityEpoch }
let activeStream = null; // { turnId, row, bubble, text, rafId }
let activeToolView = null; // { turnId, card, mounted }
let activeReasoningView = null; // { turnId, foldout, mounted }
let activeSourcesView = null; // { turnId, node }
let optimisticRow = null;
let activeErrorCard = null;

let stickToBottom = true;
let noticeTimer = 0;
let activeToolsTab = 'general';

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

// ==================== Helpers ====================
function getActiveSession() {
  return chatController.getActiveSession();
}

function ensureSessionMetaMap(sessionId) {
  let map = sessionUiMeta.get(sessionId);
  if (!map) {
    map = new Map();
    sessionUiMeta.set(sessionId, map);
  }
  return map;
}

function findPortraitDialog() {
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
  const maxH = window.innerHeight <= 540 ? 96 : 132;
  const next = Math.min(Math.max(chatInput.scrollHeight, 36), maxH);
  chatInput.style.height = `${next}px`;
}

function setChatBusy(busy, kind = '') {
  chatBusy = Boolean(busy);
  chatBusyKind = chatBusy ? kind : '';
  chatInput.readOnly = chatBusy;
  sendBtn.hidden = chatBusy;
  sendBtn.disabled = chatBusy;
  stopBtn.hidden = !chatBusy;
  stopBtn.setAttribute(
    'aria-label',
    chatBusyKind === 'local-linux'
      ? '停止 Linux 命令'
      : chatBusyKind === 'local-python'
        ? '停止 Python 脚本'
        : chatBusyKind === 'local-files'
          ? '停止读取文件'
          : '停止生成'
  );
  if (assistantView) assistantView.render();
}

// ==================== Portrait Controls & Legacy Compatibility ====================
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
    // Ignore iframe still loading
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
    const dlg = findPortraitDialog();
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

// ==================== Chat Event Rendering (View Layer) ====================
function clearActiveErrorCard() {
  if (activeErrorCard && activeErrorCard.parentNode) {
    activeErrorCard.parentNode.removeChild(activeErrorCard);
  }
  activeErrorCard = null;
}

function clearStreamDom() {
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

function flushStreamRender(holder) {
  if (!holder) return;
  holder.rafId = 0;
  if (holder !== activeStream || holder.turnId !== activeTurnId) return;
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

function handleToolViewEvent(ev) {
  const toolEv = ev && ev.ev;
  if (!toolEv || !activeToolView || activeToolView.turnId !== ev.turnId) return;
  activeToolView.card.recordEvent(toolEv);
  if (!activeToolView.mounted && activeToolView.card.hasEntries()) {
    activeToolView.mounted = true;
    chatThread.append(activeToolView.card.element);
  }
  if (toolEv.phase === 'start') {
    if (toolEv.name === 'linux_shell') {
      setReactiveState('approval', '等待原生确认或执行 Linux 命令…');
    } else if (toolEv.name === 'execute_python') {
      setReactiveState('approval', '等待原生确认或执行 Python 脚本…');
    } else {
      setReactiveState('running', `正在调用 ${getFriendlyToolName(toolEv.name)}…`);
    }
  } else if (toolEv.phase === 'end') {
    setReactiveState('thinking', '正在整理回复…');
  }
  scrollThreadToBottom(false);
}

function clearLiveTurnOverlays() {
  if (activeReasoningView && activeReasoningView.foldout.element.parentNode) {
    activeReasoningView.foldout.element.parentNode.removeChild(activeReasoningView.foldout.element);
  }
  activeReasoningView = null;
  if (activeSourcesView && activeSourcesView.node && activeSourcesView.node.parentNode) {
    activeSourcesView.node.parentNode.removeChild(activeSourcesView.node);
  }
  activeSourcesView = null;
}

function handleReasoningEvent(ev) {
  if (!ev || ev.turnId !== activeTurnId || typeof ev.text !== 'string') return;
  if (!activeReasoningView || activeReasoningView.turnId !== ev.turnId) {
    activeReasoningView = {
      turnId: ev.turnId,
      foldout: createReasoningFoldout(ev.text, { streaming: true }),
      mounted: false,
    };
  } else {
    activeReasoningView.foldout.setText(ev.text, true);
  }
  if (!activeReasoningView.mounted && activeReasoningView.foldout.hasText()) {
    activeReasoningView.mounted = true;
    if (activeStream && activeStream.row && activeStream.row.parentNode === chatThread) {
      chatThread.insertBefore(activeReasoningView.foldout.element, activeStream.row);
    } else {
      chatThread.append(activeReasoningView.foldout.element);
    }
  }
  scrollThreadToBottom(false);
}

function handleSourcesEvent(ev) {
  if (!ev || ev.turnId !== activeTurnId) return;
  const hasSources = Array.isArray(ev.sources) && ev.sources.length > 0;
  const hasServerWeb = Boolean(ev.serverWeb && typeof ev.serverWeb === 'object');
  if (!hasSources && !hasServerWeb) {
    return;
  }
  if (activeSourcesView && activeSourcesView.node && activeSourcesView.node.parentNode) {
    activeSourcesView.node.parentNode.removeChild(activeSourcesView.node);
  }
  const node = buildSourcesStrip(ev.sources, {
    onOpenSource: handleOpenSource,
    serverWeb: ev.serverWeb || null,
  });
  if (node) {
    activeSourcesView = { turnId: ev.turnId, node };
    chatThread.append(node);
    scrollThreadToBottom(false);
  }
}

function handleOpenSource(url) {
  const res = preferencesController.openSource(url);
  if (!res || !res.ok) {
    showNotice((res && res.error) || '无法打开该来源链接。', 'error', 4000);
  }
}

function handleTurnStart(ev) {
  activeTurnId = ev.turnId;
  activeTurnTicket = null;
  clearActiveErrorCard();
  clearLiveTurnOverlays();
  const emptyEl = chatThread.querySelector('#emptyState');
  if (emptyEl) emptyEl.remove();

  const reqVisEpoch = visibilityEpoch;
  let portraitTicket = null;
  if (!document.hidden) {
    try {
      const dlg = findPortraitDialog();
      portraitTicket = dlg ? dlg.begin() : null;
    } catch (_) {
      portraitTicket = null;
    }
  }
  activePortraitTicket = portraitTicket;
  activeTurnTicket = { turnId: ev.turnId, ticket: portraitTicket, visibilityEpoch: reqVisEpoch };

  let stateName = 'thinking';
  let stateText = ev.modelReady ? '正在思考…' : '正在处理…';
  if (ev.localKind === 'linux') {
    stateName = 'approval';
    stateText = '等待原生确认或执行 Linux 命令…';
  } else if (ev.localKind === 'python') {
    stateName = 'approval';
    stateText = '等待原生确认或执行 Python 脚本…';
  } else if (ev.localKind === 'files') {
    stateName = 'running';
    stateText = '正在读取工作区文件…';
  }
  setReactiveState(stateName, stateText);

  const sess = getActiveSession();
  const optimisticIndex = sess ? sess.messages.length : 0;
  const { article: optimistic } = buildMessageNode({
    role: 'user',
    text: ev.trimmed,
    index: optimisticIndex,
    fileName: ev.fileSnapshot ? ev.fileSnapshot.name : null,
    streaming: true,
    byteCounter: utf8ByteLength,
    onCopy: handleCopyText,
  });
  optimisticRow = optimistic;
  chatThread.append(optimistic);
  stickToBottom = true;
  scrollThreadToBottom(true);

  activeStream = { turnId: ev.turnId, row: null, bubble: null, text: '', rafId: 0 };

  const toolCard = createToolActivityCard();
  activeToolView = { turnId: ev.turnId, card: toolCard, mounted: false };
  turnToolTimeline = { turnId: ev.turnId };
}

function handleTurnEnd(ev) {
  if (ev.turnId !== activeTurnId) return;
  const toolTracker = activeToolView;
  const toolSnapshot =
    toolTracker && toolTracker.card.hasEntries() ? toolTracker.card.snapshot() : null;

  if (ev.succeeded) {
    if (activeStream && activeStream.turnId === ev.turnId) {
      clearStreamDom();
      activeStream = null;
    }
    if (optimisticRow && optimisticRow.parentNode) {
      optimisticRow.parentNode.removeChild(optimisticRow);
    }
    optimisticRow = null;
    if (toolTracker && toolTracker.card.element.parentNode) {
      toolTracker.card.element.parentNode.removeChild(toolTracker.card.element);
    }
    activeToolView = null;
    clearLiveTurnOverlays();
    turnToolTimeline = null;

    if (ev.droppedCount > 0) {
      sessionUiMeta.delete(ev.sessionId);
      preferencesController.onMessagesTrimmed(ev.sessionId, ev.droppedCount);
    } else {
      const metaMap = ensureSessionMetaMap(ev.sessionId);
      if (ev.fileSnapshot) {
        metaMap.set(ev.userIdx, { fileName: ev.fileSnapshot.name });
      }
      const hasReasoning = typeof ev.reasoning === 'string' && ev.reasoning.trim().length > 0;
      const hasSources = Array.isArray(ev.sources) && ev.sources.length > 0;
      const hasServerWeb = Boolean(ev.serverWeb && typeof ev.serverWeb === 'object');
      if (ev.result.artifact || toolSnapshot || hasReasoning || hasSources || hasServerWeb) {
        metaMap.set(ev.assistantIdx, {
          artifact: ev.result.artifact || null,
          toolEntries: toolSnapshot,
          reasoning: hasReasoning ? ev.reasoning : '',
          sources: hasSources ? ev.sources : null,
          serverWeb: hasServerWeb ? ev.serverWeb : null,
        });
      }
    }
    if (Array.isArray(ev.removedIds) && ev.removedIds.length > 0) {
      for (const id of ev.removedIds) sessionUiMeta.delete(id);
      preferencesController.onSessionsDeleted(ev.removedIds);
    }

    chatInput.value = '';
    autoResizeComposer();
    setReactiveState('idle');
    renderActiveSessionThread();
    refreshHistoryDrawer();
    if (assistantView) assistantView.render();

    const reaction = ev.result && ev.result.reaction;
    const reactionValid = reaction === 'wink' || reaction === 'smile' || reaction === 'surprise';
    const ticketInfo = activeTurnTicket && activeTurnTicket.turnId === ev.turnId ? activeTurnTicket : null;
    if (
      reactionValid &&
      ticketInfo &&
      ticketInfo.ticket &&
      activePortraitTicket === ticketInfo.ticket &&
      ticketInfo.visibilityEpoch === visibilityEpoch &&
      !document.hidden
    ) {
      activePortraitTicket = null;
      try {
        const dlg = findPortraitDialog();
        if (dlg) dlg.play(ticketInfo.ticket, reaction);
      } catch (_) {
        // Ignore portrait playback error
      }
    } else if (ticketInfo && activePortraitTicket === ticketInfo.ticket) {
      activePortraitTicket = null;
    }
    activeTurnTicket = null;
    scrollThreadToBottom(true);
    return;
  }

  // Failure / cancellation path
  if (activeStream && activeStream.turnId === ev.turnId) {
    clearStreamDom();
    activeStream = null;
  }
  if (optimisticRow && optimisticRow.parentNode) {
    optimisticRow.parentNode.removeChild(optimisticRow);
  }
  optimisticRow = null;
  if (toolTracker && toolTracker.card.element.parentNode) {
    toolTracker.card.element.parentNode.removeChild(toolTracker.card.element);
  }
  activeToolView = null;
  clearLiveTurnOverlays();
  turnToolTimeline = null;
  if (activeTurnTicket && activePortraitTicket === activeTurnTicket.ticket) {
    activePortraitTicket = null;
  }
  activeTurnTicket = null;

  const sess = getActiveSession();
  if (sess && sess.messages.length === 0 && !chatThread.querySelector('#emptyState')) {
    chatThread.append(createEmptyStateNode());
  }

  const mentionsRuntime = /Miuin Runtime|Runtime/i.test(ev.message || '');
  if (mentionsRuntime) {
    refreshRuntimeStatus();
    toolsController.refreshPolicy();
  }

  chatInput.value = ev.trimmed;
  autoResizeComposer();
  setReactiveState(ev.cancelled ? 'idle' : 'error');

  const errNode = buildErrorCard({
    message: ev.message,
    isCancelled: ev.cancelled,
    isLinux: ev.isLocal,
    mentionsRuntime,
    onRetry: () => {
      clearActiveErrorCard();
      setReactiveState('idle');
      if (ev.isLocal) {
        // Never auto-replay explicit local commands: fill composer for explicit manual send
        chatInput.value = ev.trimmed;
        autoResizeComposer();
        chatInput.focus();
      } else {
        submitChatMessage(ev.trimmed);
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

function handleAborted(ev) {
  clearStreamDom();
  activeStream = null;
  if (optimisticRow && optimisticRow.parentNode) {
    optimisticRow.parentNode.removeChild(optimisticRow);
  }
  optimisticRow = null;
  if (activeToolView && activeToolView.card.element.parentNode) {
    activeToolView.card.element.parentNode.removeChild(activeToolView.card.element);
  }
  activeToolView = null;
  clearLiveTurnOverlays();
  turnToolTimeline = null;
  activeTurnTicket = null;
  if (ev && ev.wasBusy) {
    setChatBusy(false);
  }
  setReactiveState('idle');
  safeClearPortrait();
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
  const effPrefs = preferencesController.getEffective(sess.id, { useDraft: false });
  const pinnedSet = new Set(effPrefs.pinned);
  const excludedSet = new Set(effPrefs.excluded);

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
      reasoning: meta ? meta.reasoning : '',
      sources: meta ? meta.sources : null,
      serverWeb: meta ? meta.serverWeb : null,
      isPinned: pinnedSet.has(i),
      isExcluded: excludedSet.has(i),
      isLinuxOutput: isLinuxOut,
      byteCounter: utf8ByteLength,
      onCopy: handleCopyText,
      onEditResend: openEditModal,
      onRegenerate: handleRegenerate,
      onTogglePin: async (msgIdx) => {
        const res = await preferencesController.togglePin(sess.id, msgIdx);
        if (!res || !res.ok) showNotice((res && res.error) || '更新固定状态失败。', 'error', 3600);
      },
      onToggleExclude: async (msgIdx) => {
        const res = await preferencesController.toggleExclude(sess.id, msgIdx);
        if (!res || !res.ok) showNotice((res && res.error) || '更新排除状态失败。', 'error', 3600);
      },
      onOpenSource: handleOpenSource,
      onPreviewText: (title, text, exportName) => openPreviewModal({ title, text, exportName }),
      onExportArtifact: (art) => handleExportText(art.name, art.text, null),
    });
    chatThread.append(article);
  }
  stickToBottom = true;
  scrollThreadToBottom(true);
}

function updateHistoryDrawerMeta() {
  const state = chatController.getState();
  const savedCount = state.sessions.filter((s) => s.messages.length > 0).length;
  if (state.historyLoadFailed) {
    historyMeta.textContent = '历史读取失败 · 当前仅内存会话';
  } else if (!state.historyReady) {
    historyMeta.textContent = '正在读取本地记录…';
  } else if (!isHostAvailable()) {
    historyMeta.textContent = `共 ${savedCount} 段对话 · 内存模式`;
  } else {
    historyMeta.textContent = `共 ${savedCount} 段对话 · 本地保存`;
  }
}

function refreshHistoryDrawer() {
  updateHistoryDrawerMeta();
  const state = chatController.getState();
  renderHistoryList(historyList, {
    sessions: state.sessions,
    activeId: state.activeSessionId,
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

function handleChatEvent(ev) {
  if (!ev || typeof ev !== 'object') return;
  switch (ev.type) {
    case 'notice':
      showNotice(ev.text, ev.tone || '', typeof ev.autoHideMs === 'number' ? ev.autoHideMs : 4200);
      break;
    case 'busy':
      setChatBusy(ev.busy, ev.kind || '');
      break;
    case 'turn-start':
      handleTurnStart(ev);
      break;
    case 'stream': {
      if (!activeStream || activeStream.turnId !== ev.turnId) break;
      if (typeof ev.text !== 'string') break;
      activeStream.text = ev.text;
      setReactiveState('streaming', '正在回复…');
      if (!activeStream.rafId) {
        const holder = activeStream;
        holder.rafId = window.requestAnimationFrame(() => flushStreamRender(holder));
      }
      break;
    }
    case 'stream-clear':
      if (activeStream && activeStream.turnId === ev.turnId) {
        clearStreamDom();
      }
      break;
    case 'tool':
      handleToolViewEvent(ev);
      break;
    case 'reasoning':
      handleReasoningEvent(ev);
      break;
    case 'sources':
      handleSourcesEvent(ev);
      break;
    case 'turn-end':
      handleTurnEnd(ev);
      break;
    case 'aborted':
      handleAborted(ev);
      break;
    case 'session':
      handleSessionEvent(ev);
      break;
    case 'history':
      refreshHistoryDrawer();
      break;
    default:
      break;
  }
}

function handleSessionEvent(ev) {
  activeSessionId = chatController.getActiveSessionId();

  if (ev && ev.reason === 'fork') {
    const srcMeta = sessionUiMeta.get(ev.sourceId);
    if (srcMeta && ev.prefixLength > 0) {
      const dstMeta = ensureSessionMetaMap(ev.sessionId);
      for (let i = 0; i < ev.prefixLength; i += 1) {
        if (srcMeta.has(i)) dstMeta.set(i, { ...srcMeta.get(i) });
      }
    }
    preferencesController.onSessionFork({
      sourceId: ev.sourceId,
      targetId: ev.sessionId,
      prefixLength: ev.prefixLength,
    });
  }
  if (ev && Array.isArray(ev.removedIds) && ev.removedIds.length > 0) {
    for (const id of ev.removedIds) sessionUiMeta.delete(id);
    preferencesController.onSessionsDeleted(ev.removedIds);
  }
  if (ev && ev.reason === 'delete-switch' && ev.removedId) {
    sessionUiMeta.delete(ev.removedId);
    preferencesController.onSessionsDeleted([ev.removedId]);
  }
  if (ev && ev.reason === 'delete' && ev.removedId) {
    sessionUiMeta.delete(ev.removedId);
    preferencesController.onSessionsDeleted([ev.removedId]);
  }

  toolsController.setActiveSession(activeSessionId);
  renderTaskProgress(taskEls, toolsController.getTodos(activeSessionId));
  renderActiveSessionThread();
  refreshHistoryDrawer();
  if (assistantView) assistantView.render();

  if (activeSessionId) {
    toolsController.ensureSession(activeSessionId);
  }
  if (ev && ev.reason === 'new' && !ev.silent) {
    chatInput.focus();
  }
  if (ev && ev.reason === 'switch') {
    stickToBottom = true;
  }
}

function startNewChat(opts = {}) {
  return chatController.startNewChat(opts);
}

function switchToSession(sessionId) {
  return chatController.switchToSession(sessionId);
}

function deleteSessionById(sessionId) {
  return chatController.deleteSessionById(sessionId);
}

// ==================== Chat Submission & Branching ====================
async function submitChatMessage(explicitText) {
  const state = chatController.getState();
  if (state.busy) {
    const isLocalBusy = typeof state.busyKind === 'string' && state.busyKind.startsWith('local-');
    showNotice(isLocalBusy ? '本地命令仍在执行中，可点击「停止」。' : '正在回复中，请稍候或点击「停止」。', '', 2600);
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

  const fileSnapshot = currentFile ? { name: currentFile.name, text: currentFile.text } : null;
  try {
    await chatController.submit(trimmed, fileSnapshot);
  } catch (err) {
    const msg = err && typeof err.message === 'string' && err.message.trim().length > 0
      ? err.message.trim()
      : '执行过程发生错误，原文已保留，请手动重试。';
    showNotice(msg, 'error', 4200);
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
  const isLocal = getLocalCommandKind(text) !== null;
  if (isLocal) {
    editBranchNote.textContent =
      '原对话将完整保留；本地显式命令不会自动重放，确认后将创建分支并填入输入框供手动发送并确认。';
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
  chatController.forkSessionAtPrefix(sess, idx, newText);

  if (getLocalCommandKind(newText) !== null) {
    chatInput.value = newText;
    autoResizeComposer();
    chatInput.focus();
    showNotice('已创建分支并保留原对话。本地命令不会自动重放，请手动点击发送。', 'ok', 5000);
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
  chatController.forkSessionAtPrefix(sess, userIndex, userText);

  if (getLocalCommandKind(userText) !== null) {
    // Explicit rule: NEVER automatically replay local shell/python/file commands.
    chatInput.value = userText;
    autoResizeComposer();
    chatInput.focus();
    showNotice('已创建分支并保留原对话。本地命令不会自动重放，原命令已填入输入框，如需重跑请手动发送并确认。', 'warn', 5500);
    return;
  }

  submitChatMessage(userText);
}

// ==================== Model, Runtime & Tool Policy Status ====================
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
        : 'Miuin Runtime 已连接，可通过 /linux <单行命令>、/python 与 /files 使用本地工具。';
    runtimeOpenBtn.hidden = !st.installed;
  } else {
    runtimeStatePill.textContent = st.installed ? '需激活' : '未就绪';
    runtimeStatePill.className = 'status-pill warn';
    runtimeStatusDesc.textContent =
      typeof st.message === 'string' && st.message.trim()
        ? st.message.trim()
        : 'Linux/Python/工作区工具当前不可用。安装或激活可选的 Miuin Runtime 后点击「重新检测」。';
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
  updateModelUI();
  chatController.applyModelStatus(modelState);
  if (assistantView) assistantView.render();
}

function syncRuntimeReadyChange() {
  const nextReady = computeRuntimeReady();
  if (nextReady !== lastKnownRuntimeReady) {
    lastKnownRuntimeReady = nextReady;
    chatController.recreateAgent();
  }
  if (assistantView) assistantView.render();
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
    syncRuntimeReadyChange();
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
  syncRuntimeReadyChange();
}

function handleToolsState(toolsState) {
  renderToolsPolicy(policyEls, toolsState);
  const activeId = chatController.getActiveSessionId();
  renderTaskProgress(taskEls, toolsController.getTodos(activeId));
  workspaceController.refreshAvailability();
  syncRuntimeReadyChange();
  if (!toolsSheet.hidden && activeToolsTab === 'workspace' && toolsState.policyLoaded) {
    workspaceController.syncAvailability().catch(() => {});
  }
}

async function handleManagePolicy() {
  const res = await toolsController.managePolicy();
  if (!res || !res.ok) {
    showNotice((res && res.error) || '无法打开工具权限设置。', 'error', 4200);
  }
}

async function handleRefreshPolicy() {
  await toolsController.refreshPolicy();
}

function handleOpenRuntime() {
  try {
    openRuntime();
  } catch (err) {
    showNotice((err && err.message) || '无法打开 Miuin Runtime。', 'error', 4000);
    refreshRuntimeStatus();
  }
}

async function handleRetryTools() {
  await refreshRuntimeStatus();
  await toolsController.refreshPolicy();
  await workspaceController.syncAvailability();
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
  const valid = tabName === 'workspace' || tabName === 'sandbox' ? tabName : 'general';
  activeToolsTab = valid;
  for (const btn of sheetTabBtns) {
    const isActive = btn.dataset.sheetTab === valid;
    btn.classList.toggle('active', isActive);
    btn.setAttribute('aria-selected', String(isActive));
  }
  toolsPaneGeneral.hidden = valid !== 'general';
  toolsPaneWorkspace.hidden = valid !== 'workspace';
  toolsPaneSandbox.hidden = valid !== 'sandbox';
  if (valid === 'workspace') {
    workspaceController.syncAvailability().catch(() => {});
  }
}

function openToolsSheet(tabName = 'general') {
  switchToolsTab(tabName);
  updateFileUI();
  updateModelUI();
  updateRuntimeUI();
  preferencesController.refreshWebState();
  renderToolsPolicy(policyEls, toolsController.getState());
  if (assistantView) assistantView.render();
  toolsSheet.hidden = false;
  toolsBtn.setAttribute('aria-expanded', 'true');
  closeToolsBtn.focus();
}

function closeToolsSheet() {
  toolsSheet.hidden = true;
  toolsBtn.setAttribute('aria-expanded', 'false');
}

function openAssistantSheet(tab = 'settings') {
  preferencesController.refreshWebState();
  if (assistantView) {
    assistantView.switchTab(tab);
    assistantView.render();
  }
  assistantSheet.hidden = false;
  if (assistantEls.assistantBtn) assistantEls.assistantBtn.setAttribute('aria-expanded', 'true');
  if (assistantEls.contextMeterBtn) assistantEls.contextMeterBtn.setAttribute('aria-expanded', 'true');
  if (assistantEls.closeSheetBtn) assistantEls.closeSheetBtn.focus();
}

function closeAssistantSheet() {
  assistantSheet.hidden = true;
  if (assistantEls.assistantBtn) assistantEls.assistantBtn.setAttribute('aria-expanded', 'false');
  if (assistantEls.contextMeterBtn) assistantEls.contextMeterBtn.setAttribute('aria-expanded', 'false');
}

function handleToggleWeb() {
  if (chatBusy || (chatController && chatController.getState().busy)) {
    showNotice('回复进行中，暂不可切换联网状态。', 'warn', 3000);
    return;
  }
  const res = preferencesController.toggleWeb();
  if (!res || !res.ok) {
    showNotice((res && res.error) || '无法切换联网状态。', 'error', 4000);
  }
}

function handleOpenWebSettings() {
  const res = preferencesController.openWebSettings();
  if (!res || !res.ok) {
    showNotice((res && res.error) || '无法打开联网搜索设置。', 'error', 4000);
  }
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

// ==================== Assistant & Context View ====================
assistantView = createAssistantView({
  controller: preferencesController,
  elements: assistantEls,
  getActiveSession,
  getRuntimeReady: () => computeRuntimeReady(),
  isModelOnline: () => Boolean(modelState.ready && isModelBridgeAvailable()),
  isChatBusy: () => chatBusy,
  onOpenSheet: (tab) => openAssistantSheet(tab),
  onCloseSheet: closeAssistantSheet,
  onCopyText: handleCopyText,
  onPreviewText: (title, text) => openPreviewModal({ title, text, exportName: null }),
  onRequestDeletePreset: (preset) => {
    openConfirmModal({
      title: '删除助手预设？',
      desc: `确定从草稿中删除预设「${preset.name}」吗？点击「保存设置」后正式生效。`,
      okLabel: '确认删除',
      onConfirm: () => {
        preferencesController.deletePreset(preset.id);
      },
    });
  },
  onRequestModelSummary: (sessionId, messages) => {
    openConfirmModal({
      title: '确认使用模型生成摘要？',
      desc: '将把当前对话的历史消息发送给已启用的模型服务以生成摘要，可能产生一次模型请求与费用。请确认是否继续？',
      okLabel: '确认生成',
      onConfirm: () => {
        preferencesController.generateModelSummary(sessionId, messages, { userConfirmed: true });
      },
    });
  },
  onToggleWeb: handleToggleWeb,
  onOpenWebSettings: handleOpenWebSettings,
  onNotice: (text, tone) => showNotice(text, tone || '', 3400),
});

// ==================== Workspace View ====================
const workspaceView = createWorkspaceView({
  controller: workspaceController,
  elements: wsEls,
  onRequestDelete: (path) => {
    openConfirmModal({
      title: '删除工作区文件？',
      desc: `确定删除「${path}」吗？删除后无法恢复；原生层还会再次确认。`,
      okLabel: '确认删除',
      onConfirm: () => {
        workspaceController.submitDelete(path).catch(() => {});
      },
    });
  },
  onOpenRuntime: handleOpenRuntime,
  onManagePolicy: () => {
    handleManagePolicy();
  },
  onRetryRuntime: () => {
    handleRetryTools();
  },
});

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
chatController.subscribe(handleChatEvent);
toolsController.subscribe(handleToolsState);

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

modeIndicatorBtn.addEventListener('click', () => {
  openToolsSheet('general');
  if (policyCard && typeof policyCard.scrollIntoView === 'function') {
    policyCard.scrollIntoView({ behavior: 'auto', block: 'nearest' });
  }
});
toolsBtn.addEventListener('click', () => openToolsSheet('general'));
closeToolsBtn.addEventListener('click', closeToolsSheet);
toolsSheet.addEventListener('click', (e) => {
  if (e.target === toolsSheet) closeToolsSheet();
});
for (const btn of sheetTabBtns) {
  btn.addEventListener('click', () => switchToolsTab(btn.dataset.sheetTab));
}

managePolicyBtn.addEventListener('click', () => {
  handleManagePolicy();
});
refreshPolicyBtn.addEventListener('click', () => {
  handleRefreshPolicy();
});

chatNoticeClose.addEventListener('click', () => showNotice(''));

// Follow viewport changes while the IME and portrait finish resizing.
if (typeof ResizeObserver === 'function') {
  new ResizeObserver(() => scrollThreadToBottom(false)).observe(chatThread);
}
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

runtimeOpenBtn.addEventListener('click', handleOpenRuntime);

runtimeRecheckBtn.addEventListener('click', async () => {
  runtimeRecheckBtn.disabled = true;
  runtimeStatusDesc.textContent = '正在重新检测 Miuin Runtime…';
  await refreshRuntimeStatus();
  await toolsController.refreshPolicy();
  if (!toolsSheet.hidden && activeToolsTab === 'workspace') {
    await workspaceController.syncAvailability();
  }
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

function insertComposerNewline() {
  const start = typeof chatInput.selectionStart === 'number' ? chatInput.selectionStart : chatInput.value.length;
  const end = typeof chatInput.selectionEnd === 'number' ? chatInput.selectionEnd : chatInput.value.length;
  chatInput.value = `${chatInput.value.slice(0, start)}\n${chatInput.value.slice(end)}`;
  const pos = start + 1;
  try {
    chatInput.setSelectionRange(pos, pos);
  } catch (_) {
    // Ignore selection errors in unusual WebView states.
  }
}

chatInput.addEventListener('keydown', (e) => {
  if (e.key !== 'Enter') return;
  if (e.isComposing || e.keyCode === 229) return;
  const pythonMultiline = getLocalCommandKind(chatInput.value) === 'python';
  if (pythonMultiline && !e.ctrlKey && !e.metaKey) {
    if (!e.shiftKey) {
      e.preventDefault();
      insertComposerNewline();
      autoResizeComposer();
    }
    return;
  }
  if (e.shiftKey) return;
  e.preventDefault();
  if (!e.repeat) {
    submitChatMessage();
  }
});

stopBtn.addEventListener('click', async () => {
  if (!chatBusy) return;
  const stopText =
    chatBusyKind === 'local-linux'
      ? '正在停止 Linux 命令…'
      : chatBusyKind === 'local-python'
        ? '正在停止 Python 脚本…'
        : '正在停止…';
  setReactiveState('thinking', stopText);
  try {
    await chatController.cancelActive();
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
  } else if (!assistantSheet.hidden) {
    closeAssistantSheet();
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
    toolsController.refreshPolicy();
    preferencesController.refreshWebState();
  }
});
window.addEventListener('pagehide', handleBackgroundHidden);

window.onMiuinHostResume = () => {
  refreshModelStatus();
  refreshRuntimeStatus();
  toolsController.refreshPolicy();
  preferencesController.refreshWebState();
  if (assistantView) assistantView.render();
};

window.onMiuinHostNotice = (ev) => {
  if (ev && typeof ev.message === 'string' && ev.message.trim().length > 0) {
    showNotice(ev.message.trim(), 'warn', 5000);
  }
  refreshRuntimeStatus();
  toolsController.refreshPolicy();
  preferencesController.refreshWebState();
};

// ==================== Initial Bootstrap ====================
adaptEmbeddedPortraitChrome();
updateFileUI();
loadSandboxExample('reduce');
setSandboxStatus('');
renderToolsPolicy(policyEls, toolsController.getState());
renderTaskProgress(taskEls, []);
// Start with clean empty draft immediately (zero auto-send), then reconcile once loadHistory() resolves
chatController.startNewChat({ silent: true, skipPersist: true });
updateModelUI();
updateRuntimeUI();
chatController.init();
refreshModelStatus();
refreshRuntimeStatus();
toolsController.init();
loadPreview06Adapters()
  .then((adapters) => {
    preferencesController.setAdapters(adapters);
    return preferencesController.init();
  })
  .then(() => {
    chatController.recreateAgent();
    renderActiveSessionThread();
    if (assistantView) assistantView.render();
  })
  .catch(() => {
    // Fallback adapters already active; keep UI responsive.
  });
