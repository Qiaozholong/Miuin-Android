// Miuin preview05 — DOM-free workspace browser controller (ESM)
// Owns workspace navigation, text preview paging, create/edit/move/delete/import/export state
// and data flow through the shared tool client. No DOM, no storage, no duplicated path/policy
// validation: runtime and native reject invalid calls and the controller surfaces their errors.

import { createStore, safeErrorMessage } from './ui-observe.js';
import { buildLineDiff } from './ui-diff.js';
import { formatBytes } from './ui-format.js';

export const WORKSPACE_PAGE_BYTES = 16 * 1024;

function emptyPreview() {
  return {
    path: '',
    size: 0,
    pages: [],
    pageIndex: 0,
    loading: false,
    error: '',
  };
}

function emptyCreate() {
  return { path: '', text: '', busy: false, error: '' };
}

function emptyEdit() {
  return {
    path: '',
    oldText: '',
    newText: '',
    previewed: false,
    diff: null,
    busy: false,
    error: '',
  };
}

function emptyMove() {
  return { path: '', to: '', busy: false, error: '' };
}

function initialAvailability() {
  return {
    available: false,
    pending: true,
    needsRuntime: false,
    needsPolicy: false,
    reason: '正在读取工具权限与 Runtime 状态…',
  };
}

function createInitialState() {
  return {
    availability: initialAvailability(),
    path: '',
    entries: [],
    listLoaded: false,
    listLoading: false,
    listError: '',
    nextOffset: null,
    mode: 'browse',
    status: { text: '', tone: '' },
    importing: false,
    exporting: false,
    deleting: false,
    preview: emptyPreview(),
    create: emptyCreate(),
    edit: emptyEdit(),
    move: emptyMove(),
  };
}

export function parentPath(path) {
  const clean = String(path ?? '')
    .replace(/\\/g, '/')
    .replace(/^\/+|\/+$/g, '');
  if (!clean) return '';
  const idx = clean.lastIndexOf('/');
  return idx <= 0 ? '' : clean.slice(0, idx);
}

export function joinWorkspacePath(dir, name) {
  const cleanDir = String(dir ?? '').replace(/\/+$/g, '');
  const cleanName = String(name ?? '').replace(/^\/+/g, '');
  if (!cleanDir) return cleanName;
  if (!cleanName) return cleanDir;
  return `${cleanDir}/${cleanName}`;
}

function normalizeEntry(raw) {
  if (!raw || typeof raw !== 'object') return null;
  const name = typeof raw.name === 'string' ? raw.name.trim() : '';
  if (!name) return null;
  const type = raw.type === 'dir' ? 'dir' : 'file';
  const path = typeof raw.path === 'string' && raw.path ? raw.path : name;
  const size =
    typeof raw.size === 'number' && Number.isFinite(raw.size) && raw.size >= 0
      ? Math.floor(raw.size)
      : 0;
  return { name, path, type, size };
}

function normalizePageResponse(res, offset) {
  const text = res && typeof res.text === 'string' ? res.text : '';
  const size =
    res && typeof res.size === 'number' && Number.isFinite(res.size) && res.size >= 0
      ? Math.floor(res.size)
      : 0;
  const nextOffset =
    res && typeof res.nextOffset === 'number' && Number.isFinite(res.nextOffset) && res.nextOffset >= 0
      ? Math.floor(res.nextOffset)
      : null;
  return { offset, text, size, nextOffset };
}

/**
 * @param {{ client: { call: Function }, getAvailability?: () => object }} options
 */
export function createWorkspaceController(options = {}) {
  const client = options.client;
  if (!client || typeof client.call !== 'function') {
    throw new TypeError('createWorkspaceController requires a tool client with call()');
  }

  const store = createStore(createInitialState());

  function availabilityNow() {
    if (typeof options.getAvailability === 'function') {
      try {
        const value = options.getAvailability();
        if (value && typeof value === 'object') {
          return {
            available: value.available === true,
            pending: value.pending === true,
            needsRuntime: value.needsRuntime === true,
            needsPolicy: value.needsPolicy === true,
            reason: typeof value.reason === 'string' ? value.reason : '',
          };
        }
      } catch (_) {
        // Fall through to default availability.
      }
    }
    return {
      available: true,
      pending: false,
      needsRuntime: false,
      needsPolicy: false,
      reason: '',
    };
  }

  function sameAvailability(a, b) {
    return (
      a.available === b.available &&
      a.pending === b.pending &&
      a.needsRuntime === b.needsRuntime &&
      a.needsPolicy === b.needsPolicy &&
      a.reason === b.reason
    );
  }

  function refreshAvailabilityState() {
    const avail = availabilityNow();
    const prev = store.getState().availability;
    if (!sameAvailability(prev, avail)) {
      store.setState((s) => ({ ...s, availability: avail }));
    }
    return avail;
  }

  async function syncAvailability() {
    const avail = refreshAvailabilityState();
    const st = store.getState();
    if (avail.available && !st.listLoaded && !st.listLoading && !st.listError) {
      await list(st.path);
    }
    return avail;
  }

  function clearStatus() {
    store.setState((prev) => ({ ...prev, status: { text: '', tone: '' } }));
  }

  function setStatus(text, tone = '') {
    store.setState((prev) => ({ ...prev, status: { text: String(text ?? ''), tone } }));
  }

  function setCreateError(error) {
    store.setState((prev) => ({ ...prev, create: { ...prev.create, error } }));
  }

  function setEditError(error) {
    store.setState((prev) => ({ ...prev, edit: { ...prev.edit, error } }));
  }

  function setMoveError(error) {
    store.setState((prev) => ({ ...prev, move: { ...prev.move, error } }));
  }

  async function list(path, opts = {}) {
    const append = opts.append === true;
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    if (store.getState().listLoading) return false;

    const target = typeof path === 'string' ? path : '';
    store.setState((prev) => ({
      ...prev,
      listLoading: true,
      listError: '',
    }));

    try {
      const args = { path: target };
      if (typeof opts.offset === 'number' && Number.isFinite(opts.offset)) {
        args.offset = Math.max(0, Math.floor(opts.offset));
      }
      const res = await client.call('list_directory', args);
      const rawEntries = res && Array.isArray(res.entries) ? res.entries : [];
      const incoming = [];
      for (let i = 0; i < rawEntries.length; i += 1) {
        const entry = normalizeEntry(rawEntries[i]);
        if (entry) incoming.push(entry);
      }
      const nextOffset =
        res && typeof res.nextOffset === 'number' && Number.isFinite(res.nextOffset)
          ? Math.floor(res.nextOffset)
          : null;

      store.setState((prev) => {
        const base = append ? prev.entries.slice() : [];
        const seen = new Set(base.map((e) => `${e.type}|${e.path}`));
        for (let i = 0; i < incoming.length; i += 1) {
          const entry = incoming[i];
          const key = `${entry.type}|${entry.path}`;
          if (seen.has(key)) continue;
          seen.add(key);
          base.push(entry);
        }
        return {
          ...prev,
          path: append ? prev.path : target,
          entries: base,
          nextOffset,
          listLoading: false,
          listError: '',
          listLoaded: true,
        };
      });
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        listLoading: false,
        listError: safeErrorMessage(err, '读取工作区目录失败。'),
      }));
      return false;
    }
  }

  async function enter(path) {
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    clearStatus();
    store.setState((prev) => ({
      ...prev,
      mode: 'browse',
      preview: emptyPreview(),
      create: emptyCreate(),
      edit: emptyEdit(),
      move: emptyMove(),
      nextOffset: null,
    }));
    return list(typeof path === 'string' ? path : '');
  }

  async function goUp() {
    const current = store.getState().path;
    if (!current) return false;
    return enter(parentPath(current));
  }

  async function refresh() {
    return list(store.getState().path);
  }

  async function loadMore() {
    const st = store.getState();
    if (st.nextOffset == null || st.listLoading) return false;
    return list(st.path, { append: true, offset: st.nextOffset });
  }

  async function readPage(path, offset) {
    const args = { path, offset: Math.max(0, Math.floor(offset)), limit: WORKSPACE_PAGE_BYTES };
    const res = await client.call('read_file', args);
    return normalizePageResponse(res, args.offset);
  }

  async function openFile(path, opts = {}) {
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    const target = typeof path === 'string' ? path : '';
    if (!target) return false;
    if (opts.preserveStatus !== true) clearStatus();
    store.setState((prev) => ({
      ...prev,
      mode: 'preview',
      preview: { ...emptyPreview(), path: target, loading: true },
      edit: emptyEdit(),
      move: emptyMove(),
      create: emptyCreate(),
    }));
    try {
      const page = await readPage(target, 0);
      store.setState((prev) => ({
        ...prev,
        preview: {
          ...prev.preview,
          path: target,
          size: page.size,
          pages: [page],
          pageIndex: 0,
          loading: false,
          error: '',
        },
      }));
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        preview: {
          ...prev.preview,
          path: target,
          loading: false,
          error: safeErrorMessage(err, '读取文件内容失败。'),
        },
      }));
      return false;
    }
  }

  function currentPreviewPage() {
    const preview = store.getState().preview;
    if (!preview.pages || preview.pages.length === 0) return null;
    const index = Math.min(Math.max(0, preview.pageIndex), preview.pages.length - 1);
    return preview.pages[index] || null;
  }

  async function previewNext() {
    const st = store.getState();
    const preview = st.preview;
    if (preview.loading || !preview.path) return false;
    if (!preview.pages || preview.pages.length === 0) return false;
    if (preview.pageIndex + 1 < preview.pages.length) {
      store.setState((prev) => ({
        ...prev,
        preview: { ...prev.preview, pageIndex: prev.preview.pageIndex + 1, error: '' },
      }));
      return true;
    }
    const current = preview.pages[preview.pageIndex];
    if (!current || current.nextOffset == null) return false;
    store.setState((prev) => ({
      ...prev,
      preview: { ...prev.preview, loading: true, error: '' },
    }));
    try {
      const page = await readPage(preview.path, current.nextOffset);
      store.setState((prev) => {
        const p = prev.preview;
        if (p.path !== preview.path) return prev;
        const pages = p.pages.slice();
        pages.push(page);
        return {
          ...prev,
          preview: {
            ...p,
            pages,
            pageIndex: pages.length - 1,
            size: page.size || p.size,
            loading: false,
            error: '',
          },
        };
      });
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        preview: {
          ...prev.preview,
          loading: false,
          error: safeErrorMessage(err, '读取下一页失败。'),
        },
      }));
      return false;
    }
  }

  function previewPrev() {
    const preview = store.getState().preview;
    if (preview.loading || preview.pageIndex <= 0) return false;
    store.setState((prev) => ({
      ...prev,
      preview: { ...prev.preview, pageIndex: prev.preview.pageIndex - 1, error: '' },
    }));
    return true;
  }

  function closePreview() {
    store.setState((prev) => ({
      ...prev,
      mode: 'browse',
      preview: emptyPreview(),
      edit: emptyEdit(),
      move: emptyMove(),
    }));
  }

  function startCreate() {
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    store.setState((prev) => ({
      ...prev,
      mode: 'create',
      create: emptyCreate(),
      edit: emptyEdit(),
      move: emptyMove(),
    }));
    return true;
  }

  function updateCreate(field, value) {
    if (field !== 'path' && field !== 'text') return;
    store.setState((prev) => ({
      ...prev,
      create: { ...prev.create, [field]: String(value ?? ''), error: '' },
    }));
  }

  async function submitCreate() {
    const st = store.getState();
    if (st.create.busy) return false;
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      setCreateError(avail.reason || '工作区当前不可用。');
      return false;
    }
    const path = st.create.path.trim();
    if (!path) {
      setCreateError('请输入要创建的文件路径。');
      return false;
    }
    store.setState((prev) => ({ ...prev, create: { ...prev.create, busy: true, error: '' } }));
    try {
      const res = await client.call('write_file', { path, text: st.create.text });
      const createdPath = res && typeof res.path === 'string' && res.path ? res.path : path;
      const size =
        res && typeof res.size === 'number' && Number.isFinite(res.size) ? res.size : null;
      store.setState((prev) => ({
        ...prev,
        mode: 'browse',
        create: emptyCreate(),
        status: {
          text: `已创建 ${createdPath}${size != null ? `（${formatBytes(size)}）` : ''}`,
          tone: 'ok',
        },
      }));
      await list(store.getState().path);
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        create: {
          ...prev.create,
          busy: false,
          error: safeErrorMessage(err, '创建文件失败。'),
        },
      }));
      return false;
    }
  }

  function cancelCreate() {
    store.setState((prev) => ({ ...prev, mode: 'browse', create: emptyCreate() }));
  }

  function startEdit(path) {
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    const target =
      typeof path === 'string' && path ? path : store.getState().preview.path;
    if (!target) return false;
    store.setState((prev) => ({
      ...prev,
      mode: 'edit',
      edit: { ...emptyEdit(), path: target },
    }));
    return true;
  }

  function updateEdit(field, value) {
    if (field !== 'oldText' && field !== 'newText') return;
    store.setState((prev) => ({
      ...prev,
      edit: {
        ...prev.edit,
        [field]: String(value ?? ''),
        previewed: false,
        diff: null,
        error: '',
      },
    }));
  }

  function fillOldFromPreview() {
    const page = currentPreviewPage();
    if (!page) return false;
    store.setState((prev) => ({
      ...prev,
      edit: {
        ...prev.edit,
        oldText: page.text,
        previewed: false,
        diff: null,
        error: '',
      },
    }));
    return true;
  }

  function previewEdit() {
    const edit = store.getState().edit;
    if (typeof edit.oldText !== 'string' || edit.oldText.length === 0) {
      setEditError('请输入要替换的原文片段。');
      return false;
    }
    if (edit.oldText === edit.newText) {
      setEditError('新内容与原文相同，无需替换。');
      return false;
    }
    const diff = buildLineDiff(edit.oldText, edit.newText);
    if (!diff.changed) {
      setEditError('新内容与原文相同，无需替换。');
      return false;
    }
    store.setState((prev) => ({
      ...prev,
      edit: { ...prev.edit, previewed: true, diff, error: '' },
    }));
    return true;
  }

  async function submitEdit() {
    const st = store.getState();
    if (st.edit.busy) return false;
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      setEditError(avail.reason || '工作区当前不可用。');
      return false;
    }
    if (!st.edit.path) {
      setEditError('没有可编辑的目标文件。');
      return false;
    }
    if (!st.edit.oldText) {
      setEditError('请输入要替换的原文片段。');
      return false;
    }
    if (!st.edit.previewed) {
      setEditError('请先预览差异，再确认替换。');
      return false;
    }
    const path = st.edit.path;
    const oldText = st.edit.oldText;
    const newText = st.edit.newText;
    store.setState((prev) => ({ ...prev, edit: { ...prev.edit, busy: true, error: '' } }));
    try {
      const res = await client.call('edit_file', { path, oldText, newText });
      const editedPath = res && typeof res.path === 'string' && res.path ? res.path : path;
      store.setState((prev) => ({
        ...prev,
        mode: 'preview',
        edit: emptyEdit(),
        status: { text: `已替换 ${editedPath}`, tone: 'ok' },
      }));
      await openFile(editedPath, { preserveStatus: true });
      await list(store.getState().path);
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        edit: {
          ...prev.edit,
          busy: false,
          error: safeErrorMessage(err, '替换失败，请检查原文片段是否唯一。'),
        },
      }));
      return false;
    }
  }

  function cancelEdit() {
    store.setState((prev) => ({
      ...prev,
      mode: prev.preview.path ? 'preview' : 'browse',
      edit: emptyEdit(),
    }));
  }

  function startMove(path) {
    const avail = refreshAvailabilityState();
    if (!avail.available) return false;
    const target =
      typeof path === 'string' && path ? path : store.getState().preview.path;
    if (!target) return false;
    store.setState((prev) => ({
      ...prev,
      mode: 'move',
      move: { ...emptyMove(), path: target },
    }));
    return true;
  }

  function updateMoveTo(value) {
    store.setState((prev) => ({
      ...prev,
      move: { ...prev.move, to: String(value ?? ''), error: '' },
    }));
  }

  async function submitMove() {
    const st = store.getState();
    if (st.move.busy) return false;
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      setMoveError(avail.reason || '工作区当前不可用。');
      return false;
    }
    if (!st.move.path) {
      setMoveError('没有可移动的目标文件。');
      return false;
    }
    const to = st.move.to.trim();
    if (!to) {
      setMoveError('请输入目标路径。');
      return false;
    }
    if (to === st.move.path) {
      setMoveError('目标路径与当前路径相同。');
      return false;
    }
    const from = st.move.path;
    store.setState((prev) => ({ ...prev, move: { ...prev.move, busy: true, error: '' } }));
    try {
      const res = await client.call('move_file', { path: from, to });
      const movedTo =
        res && typeof res.to === 'string' && res.to
          ? res.to
          : res && typeof res.path === 'string' && res.path
            ? res.path
            : to;
      store.setState((prev) => ({
        ...prev,
        mode: 'preview',
        move: emptyMove(),
        status: { text: `已移动到 ${movedTo}`, tone: 'ok' },
      }));
      await list(store.getState().path);
      await openFile(movedTo, { preserveStatus: true });
      return true;
    } catch (err) {
      store.setState((prev) => ({
        ...prev,
        move: {
          ...prev.move,
          busy: false,
          error: safeErrorMessage(err, '移动失败，目标路径可能已存在。'),
        },
      }));
      return false;
    }
  }

  function cancelMove() {
    store.setState((prev) => ({
      ...prev,
      mode: prev.preview.path ? 'preview' : 'browse',
      move: emptyMove(),
    }));
  }

  async function submitDelete(path) {
    const st = store.getState();
    if (st.deleting) return false;
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      setStatus(avail.reason || '工作区当前不可用。', 'error');
      return false;
    }
    const target =
      typeof path === 'string' && path ? path : st.preview.path;
    if (!target) return false;
    store.setState((prev) => ({ ...prev, deleting: true }));
    setStatus(`正在删除 ${target}…`);
    try {
      const res = await client.call('delete_file', { path: target });
      const deleted = res && typeof res.path === 'string' && res.path ? res.path : target;
      store.setState((prev) => ({
        ...prev,
        deleting: false,
        mode: prev.preview.path === target ? 'browse' : prev.mode,
        preview: prev.preview.path === target ? emptyPreview() : prev.preview,
        edit: prev.preview.path === target ? emptyEdit() : prev.edit,
        move: prev.preview.path === target ? emptyMove() : prev.move,
        status: { text: `已删除 ${deleted}`, tone: 'ok' },
      }));
      await list(store.getState().path);
      return true;
    } catch (err) {
      store.setState((prev) => ({ ...prev, deleting: false }));
      setStatus(safeErrorMessage(err, '删除文件失败。'), 'error');
      return false;
    }
  }

  async function importFile() {
    const st = store.getState();
    if (st.importing) return null;
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      setStatus(avail.reason || '工作区当前不可用。', 'error');
      return null;
    }
    store.setState((prev) => ({ ...prev, importing: true }));
    setStatus('正在选择要导入的文件…');
    try {
      const res = await client.call('import_file', {});
      const path = res && typeof res.path === 'string' ? res.path : '';
      const size =
        res && typeof res.size === 'number' && Number.isFinite(res.size) ? res.size : null;
      store.setState((prev) => ({ ...prev, importing: false }));
      setStatus(
        path
          ? `已导入 ${path}${size != null ? `（${formatBytes(size)}）` : ''}`
          : '已导入文件。',
        'ok'
      );
      if (store.getState().listLoaded) {
        await list(store.getState().path);
      }
      return res;
    } catch (err) {
      store.setState((prev) => ({ ...prev, importing: false }));
      setStatus(safeErrorMessage(err, '导入文件失败。'), 'error');
      return null;
    }
  }

  async function exportFile(path) {
    const st = store.getState();
    if (st.exporting) return { ok: false, error: '正在导出文件。' };
    const avail = refreshAvailabilityState();
    if (!avail.available) {
      const reason = avail.reason || '工作区当前不可用。';
      setStatus(reason, 'error');
      return { ok: false, error: reason };
    }
    const target =
      typeof path === 'string' && path ? path : st.preview.path;
    if (!target) return { ok: false, error: '没有可导出的文件。' };
    store.setState((prev) => ({ ...prev, exporting: true }));
    setStatus(`正在导出 ${target}…`);
    try {
      const res = await client.call('export_file', { path: target });
      const dest = res && typeof res.path === 'string' && res.path ? res.path : '';
      store.setState((prev) => ({ ...prev, exporting: false }));
      setStatus(dest ? `已导出到 ${dest}` : `已导出 ${target}`, 'ok');
      return { ok: true, path: dest };
    } catch (err) {
      store.setState((prev) => ({ ...prev, exporting: false }));
      const message = safeErrorMessage(err, '导出文件失败。');
      setStatus(message, 'error');
      return { ok: false, error: message };
    }
  }

  function closeForms() {
    store.setState((prev) => ({
      ...prev,
      mode: 'browse',
      create: emptyCreate(),
      edit: emptyEdit(),
      move: emptyMove(),
    }));
  }

  // Keep 'list' referenced for callers before definition (function declarations hoist).
  const controller = {
    store,
    subscribe: store.subscribe,
    getState: store.getState,
    refreshAvailability: refreshAvailabilityState,
    syncAvailability,
    list,
    enter,
    goUp,
    refresh,
    loadMore,
    openFile,
    currentPreviewPage,
    previewNext,
    previewPrev,
    closePreview,
    startCreate,
    updateCreate,
    submitCreate,
    cancelCreate,
    startEdit,
    updateEdit,
    fillOldFromPreview,
    previewEdit,
    submitEdit,
    cancelEdit,
    startMove,
    updateMoveTo,
    submitMove,
    cancelMove,
    submitDelete,
    importFile,
    exportFile,
    clearStatus,
    closeForms,
  };

  return controller;
}
