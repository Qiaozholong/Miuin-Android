// Miuin Android 0.9.0-preview05 — Chat Message, Tool Activity & Error View Helpers (ESM)
// Strict DOM text nodes & renderMarkdown only; never interprets raw HTML or renders raw tool args/output.

import { renderMarkdown } from './render.js';
import { formatBytes, formatDurationMs } from './ui-format.js';

export { formatBytes, formatDurationMs };

const TOOL_LABELS = Object.freeze({
  linux_shell: 'Linux 命令',
  execute_python: 'Python 脚本',
  summarize_csv: 'CSV 数值汇总',
  get_local_hour: '读取本机时间',
  request_reaction: '立绘表情互动',
  list_directory: '浏览目录',
  read_file: '读取文件',
  file_info: '文件信息',
  search_files: '搜索文件名',
  grep: '搜索文件内容',
  write_file: '创建文件',
  edit_file: '编辑文件',
  move_file: '移动文件',
  delete_file: '删除文件',
  import_file: '导入文件',
  export_file: '导出文件',
  get_environment: '检测运行环境',
  get_datetime: '读取时间',
  calculator: '数值计算',
  execute_javascript: '隔离沙盒脚本',
  ask_user: '询问用户',
  todo_list: '任务清单',
});

export function getFriendlyToolName(name) {
  if (typeof name === 'string' && Object.prototype.hasOwnProperty.call(TOOL_LABELS, name)) {
    return TOOL_LABELS[name];
  }
  return typeof name === 'string' && name.trim() ? name.trim().slice(0, 40) : '本地工具';
}

export async function copyTextToClipboard(text) {
  const safe = String(text ?? '');
  if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
    try {
      await navigator.clipboard.writeText(safe);
      return true;
    } catch (_) {
      // Fall back to execCommand below
    }
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = safe;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.left = '-9999px';
    ta.style.top = '0';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    const ok = document.execCommand('copy');
    ta.remove();
    return Boolean(ok);
  } catch (_) {
    return false;
  }
}

export function flashButtonFeedback(btn, okText = '已复制', failText = '复制失败', ok = true) {
  if (!btn) return;
  const orig = btn.dataset.origLabel || btn.textContent;
  btn.dataset.origLabel = orig;
  btn.textContent = ok ? okText : failText;
  btn.classList.toggle('copied', ok);
  if (btn.__feedbackTimer) {
    window.clearTimeout(btn.__feedbackTimer);
  }
  btn.__feedbackTimer = window.setTimeout(() => {
    btn.textContent = orig;
    btn.classList.remove('copied');
    btn.__feedbackTimer = 0;
  }, 1600);
}

export function createEmptyStateNode() {
  const wrap = document.createElement('div');
  wrap.className = 'empty-state';
  wrap.id = 'emptyState';

  const title = document.createElement('p');
  title.className = 'empty-title';
  title.textContent = '你好，有什么想聊的？';

  const sub = document.createElement('p');
  sub.className = 'empty-sub';
  sub.textContent = '支持日常对话、导入文件分析与本地工具协作。';

  wrap.append(title, sub);
  return wrap;
}

/**
 * Expandable tool activity widget.
 * Strictly displays friendly tool name, status, duration, and safe summary text.
 * NEVER accesses or renders raw args or raw tool output.
 */
export function createToolActivityCard(initialEntries = []) {
  const details = document.createElement('details');
  details.className = 'tool-activity';

  const summary = document.createElement('summary');
  summary.className = 'tool-activity-summary';

  const dot = document.createElement('span');
  dot.className = 'tool-activity-dot';
  dot.setAttribute('aria-hidden', 'true');

  const label = document.createElement('span');
  label.className = 'tool-activity-label';

  const chevron = document.createElement('span');
  chevron.className = 'tool-activity-chevron';
  chevron.setAttribute('aria-hidden', 'true');
  chevron.textContent = '▾';

  summary.append(dot, label, chevron);

  const list = document.createElement('div');
  list.className = 'tool-activity-list';

  details.append(summary, list);

  /** @type {Array<{ id: string, name: string, status: 'running'|'ok'|'error', startedAt: number, elapsedMs: number|null, summary: string, details: string }>} */
  const entries = [];

  function render() {
    if (entries.length === 0) {
      details.hidden = true;
      return;
    }
    details.hidden = false;

    const running = entries.filter((e) => e.status === 'running');
    const failed = entries.filter((e) => e.status === 'error');
    const totalMs = entries.reduce((acc, e) => acc + (typeof e.elapsedMs === 'number' ? e.elapsedMs : 0), 0);

    details.classList.toggle('is-running', running.length > 0);
    details.classList.toggle('has-error', running.length === 0 && failed.length > 0);

    if (running.length > 0) {
      const current = running[running.length - 1];
      label.textContent =
        current.name === 'linux_shell'
          ? '正在等待确认或执行 Linux 命令…'
          : current.name === 'execute_python'
            ? '正在等待确认或执行 Python 脚本…'
            : `正在调用 ${getFriendlyToolName(current.name)}…`;
    } else if (failed.length > 0) {
      const dur = totalMs > 0 ? ` · ${formatDurationMs(totalMs)}` : '';
      label.textContent = `工具活动（${entries.length} 项，${failed.length} 项未完成）${dur}`;
    } else {
      const dur = totalMs > 0 ? ` · ${formatDurationMs(totalMs)}` : '';
      label.textContent = `已完成 ${entries.length} 项工具调用${dur}`;
    }

    list.replaceChildren();
    for (let i = 0; i < entries.length; i += 1) {
      const item = entries[i];
      const row = document.createElement('div');
      row.className = `tool-step ${item.status}`;

      const head = document.createElement('div');
      head.className = 'tool-step-head';

      const nameEl = document.createElement('span');
      nameEl.className = 'tool-step-name';
      nameEl.textContent = getFriendlyToolName(item.name);

      const metaEl = document.createElement('span');
      metaEl.className = 'tool-step-meta';
      const stText = item.status === 'running' ? '进行中' : item.status === 'ok' ? '完成' : '未完成';
      const durText = typeof item.elapsedMs === 'number' ? formatDurationMs(item.elapsedMs) : '';
      metaEl.textContent = durText ? `${stText} · ${durText}` : stText;

      head.append(nameEl, metaEl);
      row.append(head);

      if (item.summary) {
        const sumEl = document.createElement('p');
        sumEl.className = 'tool-step-summary';
        sumEl.textContent = item.summary;
        row.append(sumEl);
      }

      if (item.details) {
        const detailBox = document.createElement('div');
        detailBox.className = 'tool-step-details';
        const toggle = document.createElement('button');
        toggle.type = 'button';
        toggle.className = 'tool-step-details-toggle';
        toggle.setAttribute('aria-expanded', 'false');
        toggle.textContent = '输入/输出摘要';
        const detailText = document.createElement('p');
        detailText.className = 'tool-step-details-text';
        detailText.textContent = item.details;
        detailText.hidden = true;
        toggle.addEventListener('click', () => {
          const open = toggle.getAttribute('aria-expanded') === 'true';
          toggle.setAttribute('aria-expanded', String(!open));
          detailText.hidden = open;
        });
        detailBox.append(toggle, detailText);
        row.append(detailBox);
      }

      list.append(row);
    }
  }

  function recordEvent(ev) {
    if (!ev || typeof ev !== 'object') return;
    const id = typeof ev.id === 'string' && ev.id ? ev.id : `tool-${entries.length + 1}`;
    const name = typeof ev.name === 'string' ? ev.name : 'tool';
    const safeSummary =
      typeof ev.summary === 'string' && ev.summary.trim().length > 0
        ? ev.summary.trim().slice(0, 160)
        : '';
    const safeDetails =
      typeof ev.details === 'string' && ev.details.trim().length > 0
        ? ev.details.trim().slice(0, 600)
        : '';

    let existing = entries.find((e) => e.id === id && e.name === name && e.status === 'running');
    if (ev.phase === 'start') {
      if (!existing) {
        entries.push({
          id,
          name,
          status: 'running',
          startedAt: Date.now(),
          elapsedMs: null,
          summary: safeSummary,
          details: safeDetails,
        });
      } else {
        if (safeSummary) existing.summary = safeSummary;
        if (safeDetails) existing.details = safeDetails;
      }
      render();
      return;
    }

    // phase === 'end' or legacy single-event callback
    const ok = ev.ok !== false;
    if (existing) {
      existing.status = ok ? 'ok' : 'error';
      existing.elapsedMs =
        typeof ev.elapsedMs === 'number' && Number.isFinite(ev.elapsedMs)
          ? Math.max(0, Math.round(ev.elapsedMs))
          : Math.max(0, Date.now() - existing.startedAt);
      if (safeSummary) existing.summary = safeSummary;
      if (safeDetails) existing.details = safeDetails;
    } else {
      entries.push({
        id,
        name,
        status: ok ? 'ok' : 'error',
        startedAt: Date.now(),
        elapsedMs:
          typeof ev.elapsedMs === 'number' && Number.isFinite(ev.elapsedMs)
            ? Math.max(0, Math.round(ev.elapsedMs))
          : null,
        summary: safeSummary,
        details: safeDetails,
      });
    }
    render();
  }

  function snapshot() {
    return entries.map((e) => ({
      id: e.id,
      name: e.name,
      status: e.status,
      elapsedMs: e.elapsedMs,
      summary: e.summary,
      details: e.details,
    }));
  }

  if (Array.isArray(initialEntries) && initialEntries.length > 0) {
    for (let i = 0; i < initialEntries.length; i += 1) {
      const e = initialEntries[i];
      if (!e || typeof e !== 'object') continue;
      entries.push({
        id: e.id || `t-${i}`,
        name: e.name || 'tool',
        status: e.status === 'error' ? 'error' : e.status === 'running' ? 'running' : 'ok',
        startedAt: Date.now(),
        elapsedMs: typeof e.elapsedMs === 'number' ? e.elapsedMs : null,
        summary: typeof e.summary === 'string' ? e.summary.slice(0, 160) : '',
        details: typeof e.details === 'string' ? e.details.slice(0, 600) : '',
      });
    }
  }
  render();

  return {
    element: details,
    recordEvent,
    snapshot,
    hasEntries: () => entries.length > 0,
  };
}

export function buildArtifactCard(artifact, { byteCounter, onPreview, onExport }) {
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
  sizeEl.textContent = formatBytes(byteCounter(artifact.text));

  info.append(nameEl, sizeEl);

  const actions = document.createElement('div');
  actions.className = 'artifact-actions';

  const previewBtn = document.createElement('button');
  previewBtn.type = 'button';
  previewBtn.className = 'mini-pill-btn';
  previewBtn.textContent = '预览';
  previewBtn.addEventListener('click', () => onPreview(artifact));

  const exportBtn = document.createElement('button');
  exportBtn.type = 'button';
  exportBtn.className = 'mini-pill-btn mint';
  exportBtn.textContent = '导出';
  exportBtn.addEventListener('click', () => onExport(artifact));

  actions.append(previewBtn, exportBtn);
  head.append(info, actions);

  const pre = document.createElement('pre');
  pre.className = 'artifact-pre';
  pre.textContent = artifact.text;

  card.append(head, pre);
  return card;
}

export function buildMessageNode({
  role,
  text,
  index,
  fileName = null,
  artifact = null,
  toolEntries = null,
  isLinuxOutput = false,
  streaming = false,
  byteCounter,
  onCopy,
  onEditResend,
  onRegenerate,
  onPreviewText,
  onExportArtifact,
}) {
  const article = document.createElement('article');
  article.className = `msg ${role}`;
  if (typeof index === 'number') {
    article.dataset.msgIndex = String(index);
  }

  const safeText = String(text ?? '');

  if (role === 'assistant' && Array.isArray(toolEntries) && toolEntries.length > 0) {
    const toolView = createToolActivityCard(toolEntries);
    article.append(toolView.element);
  }

  if (role === 'user' && fileName) {
    const fileBadge = document.createElement('div');
    fileBadge.className = 'msg-file-tag';
    fileBadge.textContent = `附件：${fileName}`;
    article.append(fileBadge);
  }

  const bubble = document.createElement('div');
  if (role === 'assistant' && isLinuxOutput) {
    bubble.className = 'msg-bubble linux-output';
    bubble.textContent = safeText;
  } else if (role === 'assistant') {
    bubble.className = 'msg-bubble md-body';
    renderMarkdown(bubble, safeText);
  } else {
    bubble.className = 'msg-bubble user-text';
    bubble.textContent = safeText;
  }

  article.append(bubble);

  if (
    role === 'assistant' &&
    artifact &&
    typeof artifact === 'object' &&
    typeof artifact.name === 'string' &&
    typeof artifact.text === 'string'
  ) {
    article.append(
      buildArtifactCard(artifact, {
        byteCounter,
        onPreview: (art) => onPreviewText(art.name, art.text, art.name),
        onExport: onExportArtifact,
      })
    );
  }

  if (!streaming) {
    const actions = document.createElement('div');
    actions.className = 'msg-actions';

    const copyBtn = document.createElement('button');
    copyBtn.type = 'button';
    copyBtn.className = 'msg-act-btn';
    copyBtn.textContent = '复制';
    copyBtn.setAttribute('aria-label', role === 'user' ? '复制我的消息' : '复制回复');
    copyBtn.addEventListener('click', () => onCopy(safeText, copyBtn));
    actions.append(copyBtn);

    if (role === 'user' && typeof onEditResend === 'function') {
      const editBtn = document.createElement('button');
      editBtn.type = 'button';
      editBtn.className = 'msg-act-btn';
      editBtn.textContent = '编辑重发';
      editBtn.setAttribute('aria-label', '编辑此消息并分支重发');
      editBtn.addEventListener('click', () => onEditResend(index));
      actions.append(editBtn);
    }

    if (role === 'assistant') {
      if (isLinuxOutput && typeof onPreviewText === 'function') {
        const zoomBtn = document.createElement('button');
        zoomBtn.type = 'button';
        zoomBtn.className = 'msg-act-btn';
        zoomBtn.textContent = '全屏查看';
        zoomBtn.addEventListener('click', () => onPreviewText('Linux 命令输出', safeText, null));
        actions.append(zoomBtn);
      }
      if (typeof onRegenerate === 'function' && typeof index === 'number' && index > 0) {
        const regenBtn = document.createElement('button');
        regenBtn.type = 'button';
        regenBtn.className = 'msg-act-btn';
        regenBtn.textContent = '重新生成';
        regenBtn.setAttribute('aria-label', '创建分支并重新生成此回复');
        regenBtn.addEventListener('click', () => onRegenerate(index));
        actions.append(regenBtn);
      }
    }

    article.append(actions);
  }

  return { article, bubble };
}

export function buildErrorCard({
  message,
  isCancelled = false,
  isLinux = false,
  mentionsRuntime = false,
  onRetry,
  onOpenRuntime,
  onDismiss,
}) {
  const card = document.createElement('div');
  card.className = isCancelled ? 'error-card cancelled' : 'error-card';
  card.setAttribute('role', 'alert');

  const title = document.createElement('div');
  title.className = 'error-card-title';
  title.textContent = isCancelled ? '已停止本次操作' : '未能完成请求';

  const body = document.createElement('p');
  body.className = 'error-card-body';
  body.textContent = String(message || '发生未知错误，请重试。');

  const actions = document.createElement('div');
  actions.className = 'error-card-actions';

  if (typeof onRetry === 'function') {
    const retryBtn = document.createElement('button');
    retryBtn.type = 'button';
    retryBtn.className = 'mini-pill-btn mint';
    retryBtn.textContent = isLinux ? '填回输入框' : '手动重试';
    retryBtn.addEventListener('click', () => onRetry());
    actions.append(retryBtn);
  }

  if (mentionsRuntime && typeof onOpenRuntime === 'function') {
    const rtBtn = document.createElement('button');
    rtBtn.type = 'button';
    rtBtn.className = 'mini-pill-btn';
    rtBtn.textContent = '检查 Runtime';
    rtBtn.addEventListener('click', () => onOpenRuntime());
    actions.append(rtBtn);
  }

  if (typeof onDismiss === 'function') {
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'mini-pill-btn';
    closeBtn.textContent = '收起';
    closeBtn.addEventListener('click', () => onDismiss());
    actions.append(closeBtn);
  }

  card.append(title, body, actions);
  return card;
}
