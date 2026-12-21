// Miuin Android 0.9.0-preview05 — Local Session History Drawer View (ESM)
// Domain helpers live in DOM-free ui-session-model.js and are re-exported here for compatibility.
// Enforces shared history contract limits: max 30 sessions, max 100 messages/session,
// plain { role: 'user'|'assistant', text: string } messages only (no raw attachments).

import {
  HISTORY_LIMITS,
  createSessionId,
  deriveSessionTitle,
  deriveBranchTitle,
  sanitizePersistedMessages,
  normalizeLoadedStore,
  extractCompletedPairs,
  buildPersistableStore,
  formatSessionTime,
} from './ui-session-model.js';

export {
  HISTORY_LIMITS,
  createSessionId,
  deriveSessionTitle,
  deriveBranchTitle,
  sanitizePersistedMessages,
  normalizeLoadedStore,
  extractCompletedPairs,
  buildPersistableStore,
  formatSessionTime,
};

export function renderHistoryList(container, { sessions, activeId, onSelect, onRequestDelete }) {
  container.replaceChildren();

  const saved = sessions
    .filter((s) => s && Array.isArray(s.messages) && s.messages.length > 0)
    .slice()
    .sort((a, b) => b.updatedAt - a.updatedAt);

  if (saved.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'history-empty';
    empty.textContent = '还没有保存的对话。发送消息后会自动记录在这里。';
    container.append(empty);
    return 0;
  }

  for (let i = 0; i < saved.length; i += 1) {
    const sess = saved[i];
    const isActive = sess.id === activeId;

    const item = document.createElement('div');
    item.className = isActive ? 'history-item active' : 'history-item';
    item.setAttribute('role', 'listitem');
    item.dataset.sessionId = sess.id;

    const selectBtn = document.createElement('button');
    selectBtn.type = 'button';
    selectBtn.className = 'history-item-main';
    selectBtn.setAttribute('aria-current', isActive ? 'true' : 'false');

    const titleEl = document.createElement('span');
    titleEl.className = 'history-item-title';
    titleEl.textContent = sess.title || '新对话';

    const metaEl = document.createElement('span');
    metaEl.className = 'history-item-meta';
    const countText = `${sess.messages.length} 条消息`;
    const timeText = formatSessionTime(sess.updatedAt);
    metaEl.textContent = timeText ? `${countText} · ${timeText}` : countText;

    selectBtn.append(titleEl, metaEl);
    selectBtn.addEventListener('click', () => onSelect(sess.id));

    const delBtn = document.createElement('button');
    delBtn.type = 'button';
    delBtn.className = 'history-del-btn';
    delBtn.textContent = '删除';
    delBtn.setAttribute('aria-label', `删除对话：${sess.title || '新对话'}`);
    delBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      onRequestDelete(sess);
    });

    item.append(selectBtn, delBtn);
    container.append(item);
  }

  return saved.length;
}
