// Miuin Android 0.9.0-preview01 — Mobile UI Controller (ESM)
// Uses createAgent({ run }) from ./agent.js and host bridge from ./bridge.js.
// Interacts with /portrait.html ONLY through contentWindow.miuin.dialog.{begin,play,clear}.

import { createAgent } from './agent.js';
import {
  run,
  pick,
  save,
  cancel,
  isHostAvailable,
  LIMITS,
  utf8ByteLength,
} from './bridge.js';

const $ = (sel) => document.querySelector(sel);

// DOM references
const portraitStage = $('#portraitStage');
const portraitFrame = $('#portraitFrame');
const togglePortraitBtn = $('#togglePortraitBtn');
const resetBtn = $('#resetBtn');
const hostBadge = $('#hostBadge');

const tabButtons = Array.from(document.querySelectorAll('.tab-btn'));
const panelChat = $('#panelChat');
const panelSandbox = $('#panelSandbox');

const pickFileBtn = $('#pickFileBtn');
const fileChipEmpty = $('#fileChipEmpty');
const fileChipLoaded = $('#fileChipLoaded');
const fileChipName = $('#fileChipName');
const fileChipSize = $('#fileChipSize');
const previewFileBtn = $('#previewFileBtn');
const clearFileBtn = $('#clearFileBtn');

const quickButtons = Array.from(document.querySelectorAll('[data-quick]'));
const chatThread = $('#chatThread');
const chatStatus = $('#chatStatus');
const chatForm = $('#chatForm');
const chatInput = $('#chatInput');
const sendBtn = $('#sendBtn');
const cancelChatBtn = $('#cancelChatBtn');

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

const previewModal = $('#previewModal');
const previewTitle = $('#previewTitle');
const previewMeta = $('#previewMeta');
const previewBody = $('#previewBody');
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

const WELCOME_TEXT =
  '你好，我是 Miuin（离线 Mock 尝鲜版，仅本次内存会话、不联网也不保存历史）。\n' +
  '可点上方快捷体验，或导入 CSV / TXT / JSON 让本地沙盒汇总。';

// Runtime state (memory-only; no persistence)
const agent = createAgent({ run });
let currentFile = null; // null | { name: string, text: string }
let chatBusy = false;
let chatEpoch = 0;
let visibilityEpoch = 0;
let activePortraitTicket = null;

let sandboxBusy = false;
let sandboxRunSeq = 0;
let lastSandboxResultText = '';

let modalExportPayload = null; // null | { name: string, text: string }

function formatBytes(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  return `${(bytes / 1024).toFixed(1)} KiB`;
}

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
    // Apply minimal display adaptation only for optional same-origin canvas portraits
    // that ship standalone top-level <header>/<footer> controls around <main><canvas>.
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
    // Ignore if iframe is still loading or inaccessible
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

function updateHostIndicator() {
  const ready = isHostAvailable();
  hostBadge.textContent = ready ? '本地沙盒就绪' : '未连接宿主';
  hostBadge.classList.toggle('offline', !ready);
  hostBadge.title = ready
    ? '已连接到 Android MiuinHost 沙盒与文件桥接'
    : '未检测到 window.MiuinHost；沙盒运行与文件读写需在 Android 宿主中执行';
}

function setStatus(el, text, tone = '') {
  el.textContent = text;
  el.classList.remove('error', 'ok');
  if (tone === 'error' || tone === 'ok') {
    el.classList.add(tone);
  }
}

function updateFileBar() {
  if (!currentFile) {
    fileChipEmpty.hidden = false;
    fileChipLoaded.hidden = true;
    useFileInSandboxBtn.disabled = true;
    return;
  }
  const bytes = utf8ByteLength(currentFile.text);
  fileChipEmpty.hidden = true;
  fileChipLoaded.hidden = false;
  fileChipName.textContent = currentFile.name;
  fileChipName.title = currentFile.name;
  fileChipSize.textContent = formatBytes(bytes);
  useFileInSandboxBtn.disabled = false;
}

function openPreviewModal({ title, text, exportName = null }) {
  const bytes = utf8ByteLength(text);
  previewTitle.textContent = title;
  previewMeta.textContent = `${formatBytes(bytes)} · 纯文本`;
  previewBody.textContent = text;
  if (exportName) {
    modalExportPayload = { name: exportName, text };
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
}

async function handleExportText(name, text, statusTarget) {
  const trimmedName = (name || '').trim() || 'export.txt';
  setStatus(statusTarget, `正在导出 ${trimmedName}…`);
  try {
    const saved = await save(trimmedName, text);
    if (saved) {
      setStatus(statusTarget, `已成功导出 ${trimmedName}。`, 'ok');
    } else {
      setStatus(statusTarget, '导出未完成，请重试。', 'error');
    }
  } catch (err) {
    const msg = err && err.message ? err.message : '导出失败，请重试。';
    setStatus(statusTarget, msg, err && err.cancelled ? '' : 'error');
  }
}

function buildArtifactCard(artifact) {
  const card = document.createElement('div');
  card.className = 'artifact-card';

  const head = document.createElement('div');
  head.className = 'artifact-head';

  const info = document.createElement('div');
  info.className = 'artifact-info';

  const nameEl = document.createElement('span');
  nameEl.className = 'artifact-name';
  nameEl.textContent = artifact.name;
  nameEl.title = artifact.name;

  const sizeEl = document.createElement('span');
  sizeEl.className = 'artifact-size';
  sizeEl.textContent = formatBytes(utf8ByteLength(artifact.text));

  info.append(nameEl, sizeEl);

  const actions = document.createElement('div');
  actions.className = 'artifact-actions';

  const expandBtn = document.createElement('button');
  expandBtn.type = 'button';
  expandBtn.className = 'mini-btn';
  expandBtn.textContent = '放大预览';
  expandBtn.addEventListener('click', () => {
    openPreviewModal({
      title: artifact.name,
      text: artifact.text,
      exportName: artifact.name,
    });
  });

  const exportBtn = document.createElement('button');
  exportBtn.type = 'button';
  exportBtn.className = 'mini-btn mint';
  exportBtn.textContent = '保存导出';
  exportBtn.addEventListener('click', () => {
    handleExportText(artifact.name, artifact.text, chatStatus);
  });

  actions.append(expandBtn, exportBtn);
  head.append(info, actions);

  const pre = document.createElement('pre');
  pre.className = 'artifact-pre';
  pre.textContent = artifact.text;

  card.append(head, pre);
  return card;
}

function appendMessage({ role, text, fileName = null, artifact = null }) {
  const article = document.createElement('article');
  article.className = `msg ${role}`;

  const meta = document.createElement('div');
  meta.className = 'msg-meta';

  const author = document.createElement('span');
  author.className = 'msg-author';
  author.textContent = role === 'assistant' ? 'Miuin' : '我';
  meta.append(author);

  if (fileName) {
    const tag = document.createElement('span');
    tag.className = 'msg-tag';
    tag.textContent = `附带：${fileName}`;
    meta.append(tag);
  }

  const bubble = document.createElement('p');
  bubble.className = 'msg-bubble';
  bubble.textContent = String(text ?? '');

  article.append(meta, bubble);

  if (
    artifact &&
    typeof artifact === 'object' &&
    typeof artifact.name === 'string' &&
    typeof artifact.text === 'string'
  ) {
    article.append(buildArtifactCard(artifact));
  }

  chatThread.append(article);
  if (chatThread.children.length > 1) {
    chatThread.scrollTop = chatThread.scrollHeight;
  } else {
    chatThread.scrollTop = 0;
  }
  return article;
}

function setChatBusy(busy) {
  chatBusy = busy;
  chatInput.readOnly = busy;
  sendBtn.disabled = busy;
  cancelChatBtn.hidden = !busy;
  for (const btn of quickButtons) {
    btn.disabled = busy;
  }
}

async function submitChatMessage(explicitText) {
  if (chatBusy) {
    setStatus(chatStatus, '上一条消息仍在处理中，请稍候或点击「取消」。');
    return;
  }

  const rawText = typeof explicitText === 'string' ? explicitText : chatInput.value;
  const trimmed = rawText.trim();
  if (!trimmed) {
    setStatus(chatStatus, '请输入内容后再发送。');
    chatInput.focus();
    return;
  }

  // Keep user text in input until confirmed success so failure preserves original text.
  if (typeof explicitText === 'string') {
    chatInput.value = explicitText;
  }

  const reqChatEpoch = chatEpoch;
  const reqVisEpoch = visibilityEpoch;
  const fileSnapshot = currentFile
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

  setChatBusy(true);
  setStatus(chatStatus, '正在思考并调用本地离线能力…');
  const optimisticRow = appendMessage({
    role: 'user',
    text: trimmed,
    fileName: fileSnapshot ? fileSnapshot.name : null,
  });

  let succeeded = false;
  try {
    const result = await agent.send(trimmed, fileSnapshot);
    if (reqChatEpoch !== chatEpoch) {
      return; // Session was reset while in flight; drop stale response.
    }

    if (!result || typeof result !== 'object') {
      setStatus(chatStatus, '收到无效回复，原文已保留，可重试。', 'error');
      return;
    }

    if (result.status === 'ok') {
      succeeded = true;
      appendMessage({
        role: 'assistant',
        text: typeof result.text === 'string' ? result.text : '',
        artifact: result.artifact || null,
      });
      chatInput.value = '';
      setStatus(chatStatus, '');

      const reaction = result.reaction;
      const reactionValid =
        reaction === 'wink' || reaction === 'smile' || reaction === 'surprise';
      if (
        reactionValid &&
        portraitTicket &&
        activePortraitTicket === portraitTicket &&
        reqVisEpoch === visibilityEpoch &&
        reqChatEpoch === chatEpoch &&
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

    if (result.status === 'busy') {
      setStatus(
        chatStatus,
        (result.text && result.text.trim()) || '当前正在处理上一条请求，原文已保留。',
        'error'
      );
      return;
    }

    setStatus(
      chatStatus,
      (result.text && result.text.trim()) || '处理失败，原文已保留，可修改后重试。',
      'error'
    );
  } catch (err) {
    if (reqChatEpoch !== chatEpoch) {
      return;
    }
    const msg =
      err && err.message
        ? err.message
        : '执行过程发生错误，原文已保留，可重试。';
    setStatus(chatStatus, msg, err && err.cancelled ? '' : 'error');
  } finally {
    if (reqChatEpoch === chatEpoch) {
      if (!succeeded) {
        optimisticRow.remove();
        if (activePortraitTicket === portraitTicket) {
          activePortraitTicket = null;
        }
      }
      setChatBusy(false);
    }
  }
}

function handleResetSession() {
  let resetOk = false;
  try {
    resetOk = Boolean(agent.reset());
  } catch (_) {
    resetOk = false;
  }

  if (!resetOk) {
    setStatus(chatStatus, '当前正在处理消息，请先点击「取消」或等待完成后再重置。', 'error');
    return;
  }

  chatEpoch += 1;
  setChatBusy(false);
  safeClearPortrait();
  chatThread.replaceChildren();
  appendMessage({ role: 'assistant', text: WELCOME_TEXT });
  setStatus(chatStatus, '已重置当前内存会话。', 'ok');
}

// Sandbox Helpers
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
  setStatus(sandboxStatus, '已载入内置 ES5 示例。', 'ok');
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
    setStatus(sandboxStatus, '请输入 ES5 函数体代码。', 'error');
    return;
  }
  if (utf8ByteLength(code) > LIMITS.CODE_BYTES) {
    setStatus(sandboxStatus, '脚本代码超过 8 KiB UTF-8 限制，请精简后再运行。', 'error');
    return;
  }

  const rawJson = sandboxInput.value.trim();
  if (utf8ByteLength(rawJson || 'null') > LIMITS.INPUT_BYTES) {
    setStatus(sandboxStatus, '输入 JSON 超过 64 KiB UTF-8 限制。', 'error');
    return;
  }

  let parsedInput;
  try {
    parsedInput = rawJson === '' ? null : JSON.parse(rawJson);
  } catch (err) {
    setStatus(sandboxStatus, `输入 JSON 格式错误：${err.message}`, 'error');
    setSandboxState('error', '输入无效');
    return;
  }

  sandboxRunSeq += 1;
  const seq = sandboxRunSeq;
  const startedAt = performance.now();

  setSandboxBusy(true);
  setSandboxState('running', '运行中…', '超时 3s');
  setStatus(sandboxStatus, '正在通过 MiuinHost 隔离沙盒执行…');
  setSandboxResult('正在执行，请稍候…', false);

  try {
    const value = await run(code, parsedInput);
    if (seq !== sandboxRunSeq) return; // Cancelled or superseded

    const elapsed = Math.round(performance.now() - startedAt);
    const formatted = JSON.stringify(value === undefined ? null : value, null, 2);
    const outBytes = utf8ByteLength(formatted);

    setSandboxState('ok', '运行成功', `${elapsed} ms · ${formatBytes(outBytes)}`);
    setSandboxResult(formatted, true);
    setStatus(sandboxStatus, '沙盒执行完成。', 'ok');
    sandboxResultCard.scrollIntoView({ behavior: 'auto', block: 'nearest' });
  } catch (err) {
    if (seq !== sandboxRunSeq) return;
    const elapsed = Math.round(performance.now() - startedAt);
    const isCancelled = Boolean(err && err.cancelled);
    const msg = err && err.message ? err.message : '沙盒运行失败。';

    setSandboxState(isCancelled ? 'cancelled' : 'error', isCancelled ? '已取消' : '运行失败', `${elapsed} ms`);
    setSandboxResult(msg, false);
    setStatus(sandboxStatus, msg, isCancelled ? '' : 'error');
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
  setStatus(sandboxStatus, '已取消本次沙盒运行。');
  try {
    await cancel();
  } catch (_) {
    // Ignore cancellation error
  }
}

function switchTab(targetTab) {
  const isChat = targetTab === 'chat';
  for (const btn of tabButtons) {
    const active = btn.dataset.tab === targetTab;
    btn.classList.toggle('active', active);
    btn.setAttribute('aria-selected', String(active));
  }
  panelChat.hidden = !isChat;
  panelChat.classList.toggle('active', isChat);
  panelSandbox.hidden = isChat;
  panelSandbox.classList.toggle('active', !isChat);
}

// Event Wiring
portraitFrame.addEventListener('load', adaptEmbeddedPortraitChrome);

togglePortraitBtn.addEventListener('click', () => {
  const collapsed = portraitStage.classList.toggle('collapsed');
  togglePortraitBtn.setAttribute('aria-expanded', String(!collapsed));
  togglePortraitBtn.textContent = collapsed ? '展开立绘' : '收起立绘';
  if (!collapsed) {
    window.requestAnimationFrame(notifyPortraitResize);
    window.setTimeout(notifyPortraitResize, 260);
  }
});

resetBtn.addEventListener('click', handleResetSession);

for (const btn of tabButtons) {
  btn.addEventListener('click', () => switchTab(btn.dataset.tab));
}

pickFileBtn.addEventListener('click', async () => {
  setStatus(chatStatus, '正在打开系统文件选择器…');
  try {
    const file = await pick();
    currentFile = { name: file.name, text: file.text };
    updateFileBar();
    setStatus(
      chatStatus,
      `已导入文件：${file.name}（${formatBytes(utf8ByteLength(file.text))}）`,
      'ok'
    );
  } catch (err) {
    const msg = err && err.message ? err.message : '未能导入文件。';
    setStatus(chatStatus, msg, err && err.cancelled ? '' : 'error');
  }
});

previewFileBtn.addEventListener('click', () => {
  if (!currentFile) return;
  openPreviewModal({
    title: currentFile.name,
    text: currentFile.text,
  });
});

clearFileBtn.addEventListener('click', () => {
  currentFile = null;
  updateFileBar();
  setStatus(chatStatus, '已移除当前导入文件。');
});

for (const btn of quickButtons) {
  btn.addEventListener('click', () => {
    const prompt = btn.dataset.quick;
    if (prompt) {
      submitChatMessage(prompt);
    }
  });
}

chatForm.addEventListener('submit', (e) => {
  e.preventDefault();
  submitChatMessage();
});

chatInput.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault();
    if (!e.repeat) {
      submitChatMessage();
    }
  }
});

cancelChatBtn.addEventListener('click', async () => {
  if (!chatBusy) return;
  setStatus(chatStatus, '正在取消本次请求…');
  try {
    await cancel();
  } catch (_) {
    // Ignore cancellation error
  }
});

for (const btn of exampleButtons) {
  btn.addEventListener('click', () => loadSandboxExample(btn.dataset.example));
}

useFileInSandboxBtn.addEventListener('click', () => {
  if (!currentFile) return;
  const payload = JSON.stringify(
    { name: currentFile.name, text: currentFile.text },
    null,
    2
  );
  if (utf8ByteLength(payload) > LIMITS.INPUT_BYTES) {
    setStatus(sandboxStatus, '当前导入文件序列化后超过 64 KiB 限制，无法直接填入。', 'error');
    return;
  }
  sandboxInput.value = payload;
  updateSandboxByteCounters();
  setStatus(sandboxStatus, `已将 ${currentFile.name} 填入沙盒输入 JSON。`, 'ok');
});

sandboxCode.addEventListener('input', updateSandboxByteCounters);
sandboxInput.addEventListener('input', updateSandboxByteCounters);
runSandboxBtn.addEventListener('click', handleRunSandbox);
cancelSandboxBtn.addEventListener('click', handleCancelSandbox);
clearSandboxBtn.addEventListener('click', () => {
  if (sandboxBusy) return;
  setSandboxState('idle', '待运行');
  setSandboxResult('点击「运行沙盒」查看返回结果。', false);
  setStatus(sandboxStatus, '');
});

expandSandboxResultBtn.addEventListener('click', () => {
  if (!lastSandboxResultText) return;
  openPreviewModal({
    title: (sandboxExportName.value || '').trim() || 'sandbox-result.json',
    text: lastSandboxResultText,
    exportName: (sandboxExportName.value || '').trim() || 'sandbox-result.json',
  });
});

exportSandboxResultBtn.addEventListener('click', () => {
  if (!lastSandboxResultText) return;
  const name = (sandboxExportName.value || '').trim() || 'sandbox-result.json';
  handleExportText(name, lastSandboxResultText, sandboxStatus);
});

modalCloseBtn.addEventListener('click', closePreviewModal);
modalExportBtn.addEventListener('click', () => {
  if (!modalExportPayload) return;
  const activeStatus = panelSandbox.hidden ? chatStatus : sandboxStatus;
  handleExportText(modalExportPayload.name, modalExportPayload.text, activeStatus);
});
previewModal.addEventListener('click', (e) => {
  if (e.target === previewModal) closePreviewModal();
});
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && !previewModal.hidden) {
    closePreviewModal();
  }
});

// Background expiration & lifecycle guard
function handleBackgroundHidden() {
  visibilityEpoch += 1;
  safeClearPortrait();
}

document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    handleBackgroundHidden();
  } else {
    updateHostIndicator();
  }
});
window.addEventListener('pagehide', handleBackgroundHidden);

// Initial render
adaptEmbeddedPortraitChrome();
updateHostIndicator();
updateFileBar();
loadSandboxExample('reduce');
setStatus(sandboxStatus, '');
appendMessage({ role: 'assistant', text: WELCOME_TEXT });
