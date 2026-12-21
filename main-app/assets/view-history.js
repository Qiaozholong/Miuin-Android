// Miuin Android 0.9.0-preview04 — Local Session State & History Drawer View (ESM)
// Enforces shared history contract limits: max 30 sessions, max 100 messages/session,
// plain { role: 'user'|'assistant', text: string } messages only (no raw attachments).

export const HISTORY_LIMITS = Object.freeze({
  MAX_SESSIONS: 30,
  MAX_MESSAGES_PER_SESSION: 100,
  MAX_TITLE_CHARS: 28,
});

const ID_CLEAN_RE = /[^A-Za-z0-9-]/g;

export function createSessionId() {
  let rand = '';
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    const buf = new Uint8Array(6);
    crypto.getRandomValues(buf);
    for (let i = 0; i < buf.length; i += 1) {
      rand += buf[i].toString(16).padStart(2, '0');
    }
  } else {
    rand = Math.floor(Math.random() * 0xffffffffffff)
      .toString(16)
      .padStart(12, '0');
  }
  const ts = Date.now().toString(36);
  return `s-${ts}-${rand}`.slice(0, 48);
}

export function deriveSessionTitle(text, fallback = '新对话') {
  const raw = typeof text === 'string' ? text.replace(/\s+/g, ' ').trim() : '';
  if (!raw) return fallback;
  if (raw.length <= HISTORY_LIMITS.MAX_TITLE_CHARS) return raw;
  return `${raw.slice(0, HISTORY_LIMITS.MAX_TITLE_CHARS - 1)}…`;
}

export function deriveBranchTitle(baseTitle, editedText) {
  const cleanBase = typeof baseTitle === 'string' ? baseTitle.trim() : '';
  const source = cleanBase && cleanBase !== '新对话'
    ? cleanBase.replace(/^分支\s*·\s*/, '')
    : deriveSessionTitle(editedText, '新对话');
  const combined = `分支 · ${source}`;
  if (combined.length <= HISTORY_LIMITS.MAX_TITLE_CHARS) return combined;
  return `${combined.slice(0, HISTORY_LIMITS.MAX_TITLE_CHARS - 1)}…`;
}

export function sanitizePersistedMessages(messages) {
  if (!Array.isArray(messages)) return [];
  const out = [];
  for (let i = 0; i < messages.length; i += 1) {
    const item = messages[i];
    if (!item || typeof item !== 'object') continue;
    if (item.role !== 'user' && item.role !== 'assistant') continue;
    if (typeof item.text !== 'string') continue;
    out.push({
      role: item.role,
      text: item.text,
    });
  }
  if (out.length > HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION) {
    return out.slice(out.length - HISTORY_LIMITS.MAX_MESSAGES_PER_SESSION);
  }
  return out;
}

export function normalizeLoadedStore(raw) {
  const fallback = { version: 1, activeId: '', sessions: [] };
  if (!raw || typeof raw !== 'object') return fallback;

  const rawSessions = Array.isArray(raw.sessions) ? raw.sessions : [];
  const seenIds = new Set();
  const sessions = [];

  for (let i = 0; i < rawSessions.length; i += 1) {
    const s = rawSessions[i];
    if (!s || typeof s !== 'object') continue;
    const rawId = typeof s.id === 'string' ? s.id.replace(ID_CLEAN_RE, '').slice(0, 64) : '';
    const id = rawId && !seenIds.has(rawId) ? rawId : createSessionId();
    seenIds.add(id);

    const messages = sanitizePersistedMessages(s.messages);
    const updatedAt =
      typeof s.updatedAt === 'number' && Number.isFinite(s.updatedAt) && s.updatedAt > 0
        ? Math.floor(s.updatedAt)
        : Date.now() - i;

    const firstUser = messages.find((m) => m.role === 'user');
    const title =
      typeof s.title === 'string' && s.title.trim().length > 0
        ? deriveSessionTitle(s.title)
        : deriveSessionTitle(firstUser ? firstUser.text : '', '新对话');

    sessions.push({
      id,
      title,
      updatedAt,
      messages,
    });
  }

  sessions.sort((a, b) => b.updatedAt - a.updatedAt);
  const capped = sessions.slice(0, HISTORY_LIMITS.MAX_SESSIONS);
  const rawActiveId = typeof raw.activeId === 'string' ? raw.activeId : '';
  const activeId = capped.some((s) => s.id === rawActiveId) ? rawActiveId : '';

  return {
    version: 1,
    activeId,
    sessions: capped,
  };
}

/**
 * Extracts completed visible plain {role, text} pairs for agent hydration.
 * Only keeps contiguous user -> assistant pairs so incomplete turns are never hydrated.
 */
export function extractCompletedPairs(messages) {
  if (!Array.isArray(messages) || messages.length < 2) return [];
  const pairs = [];
  for (let i = 0; i + 1 < messages.length; i += 1) {
    const u = messages[i];
    const a = messages[i + 1];
    if (
      u &&
      a &&
      u.role === 'user' &&
      a.role === 'assistant' &&
      typeof u.text === 'string' &&
      typeof a.text === 'string'
    ) {
      pairs.push({ role: 'user', text: u.text });
      pairs.push({ role: 'assistant', text: a.text });
      i += 1;
    }
  }
  return pairs;
}

/**
 * Builds the exact shared-contract payload for saveHistory(state).
 * Drops empty draft sessions, caps to 30 sessions / 100 messages, strips attachments/transient fields.
 */
export function buildPersistableStore(sessions, activeId) {
  const nonEmpty = [];
  for (let i = 0; i < sessions.length; i += 1) {
    const s = sessions[i];
    if (!s || !Array.isArray(s.messages) || s.messages.length === 0) continue;
    const cleanMessages = sanitizePersistedMessages(s.messages);
    if (cleanMessages.length === 0) continue;
    const firstUser = cleanMessages.find((m) => m.role === 'user');
    const title =
      typeof s.title === 'string' && s.title.trim().length > 0 && s.title.trim() !== '新对话'
        ? deriveSessionTitle(s.title)
        : deriveSessionTitle(firstUser ? firstUser.text : '', '新对话');
    nonEmpty.push({
      id: s.id,
      title,
      updatedAt:
        typeof s.updatedAt === 'number' && Number.isFinite(s.updatedAt)
          ? Math.floor(s.updatedAt)
          : Date.now(),
      messages: cleanMessages,
    });
  }

  nonEmpty.sort((a, b) => b.updatedAt - a.updatedAt);
  const capped = nonEmpty.slice(0, HISTORY_LIMITS.MAX_SESSIONS);
  const validActive = capped.some((s) => s.id === activeId) ? activeId : '';

  return {
    version: 1,
    activeId: validActive,
    sessions: capped,
  };
}

export function formatSessionTime(ts) {
  if (typeof ts !== 'number' || !Number.isFinite(ts) || ts <= 0) return '';
  const now = new Date();
  const d = new Date(ts);
  const pad = (n) => String(n).padStart(2, '0');
  const sameDay =
    now.getFullYear() === d.getFullYear() &&
    now.getMonth() === d.getMonth() &&
    now.getDate() === d.getDate();
  if (sameDay) {
    return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
  const sameYear = now.getFullYear() === d.getFullYear();
  if (sameYear) {
    return `${d.getMonth() + 1}/${d.getDate()} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }
  return `${d.getFullYear()}/${d.getMonth() + 1}/${d.getDate()}`;
}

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
