// Miuin preview05 — Session task progress view (ESM)
// Pure rendering of tool-client todo events for the active session; no persistence, no raw data.

const STATUS_GLYPHS = Object.freeze({
  pending: '○',
  doing: '◐',
  done: '✓',
});

const STATUS_LABELS = Object.freeze({
  pending: '待处理',
  doing: '进行中',
  done: '完成',
});

/**
 * @param {{ root: HTMLElement|null, label: HTMLElement|null, list: HTMLElement|null }} elements
 * @param {Array<{ text: string, status: 'pending'|'doing'|'done' }>} items
 */
export function renderTaskProgress(elements, items) {
  const root = elements && elements.root;
  const label = elements && elements.label;
  const listEl = elements && elements.list;
  if (!root || !label || !listEl) return;

  const list = Array.isArray(items) ? items : [];
  if (list.length === 0) {
    root.hidden = true;
    label.textContent = '';
    listEl.replaceChildren();
    return;
  }

  const done = list.filter((item) => item && item.status === 'done').length;
  const doing = list.find((item) => item && item.status === 'doing');
  const prefix = `任务进度 ${done}/${list.length}`;
  label.textContent = doing && doing.text ? `${prefix} · 进行中：${doing.text}` : prefix;
  root.hidden = false;

  listEl.replaceChildren();
  for (let i = 0; i < list.length; i += 1) {
    const item = list[i];
    const status = item && (item.status === 'doing' || item.status === 'done') ? item.status : 'pending';
    const row = document.createElement('div');
    row.className = `task-item ${status}`;
    row.setAttribute('role', 'listitem');

    const glyph = document.createElement('span');
    glyph.className = 'task-item-glyph';
    glyph.setAttribute('aria-hidden', 'true');
    glyph.textContent = STATUS_GLYPHS[status];

    const text = document.createElement('span');
    text.className = 'task-item-text';
    text.textContent = item && typeof item.text === 'string' ? item.text : '';

    const stateEl = document.createElement('span');
    stateEl.className = 'task-item-status';
    stateEl.textContent = STATUS_LABELS[status];

    row.append(glyph, text, stateEl);
    listEl.append(row);
  }
}
