// Miuin preview05 — Workspace browser view (ESM)
// Binds DOM events to the DOM-free workspace controller and renders its state using text nodes only.
// No policy/validation decisions live here; delete confirmation is requested from the host UI.

import { formatBytes, utf8ByteLength } from './ui-format.js';
import { diffSummaryText } from './ui-diff.js';

/**
 * @param {{
 *   controller: object,
 *   elements: Record<string, HTMLElement|null>,
 *   onRequestDelete: (path: string) => void,
 *   onOpenRuntime: () => void,
 *   onManagePolicy: () => void,
 *   onRetryRuntime: () => void,
 * }} options
 */
export function createWorkspaceView(options) {
  const controller = options.controller;
  const els = options.elements || {};
  const onRequestDelete =
    typeof options.onRequestDelete === 'function' ? options.onRequestDelete : () => {};
  const onOpenRuntime = typeof options.onOpenRuntime === 'function' ? options.onOpenRuntime : () => {};
  const onManagePolicy =
    typeof options.onManagePolicy === 'function' ? options.onManagePolicy : () => {};
  const onRetryRuntime =
    typeof options.onRetryRuntime === 'function' ? options.onRetryRuntime : () => {};

  let renderedDiff = null;
  let renderedEntries = null;

  function setText(el, text) {
    if (el) el.textContent = text;
  }

  function setValue(el, value) {
    if (!el) return;
    if (el.value !== value) el.value = value;
  }

  function setError(el, message) {
    if (!el) return;
    const text = typeof message === 'string' ? message : '';
    el.textContent = text;
    el.hidden = !text;
  }

  function renderAvailability(state) {
    const avail = state.availability || { available: false, pending: true, reason: '' };
    const available = avail.available === true;
    if (els.unavailableCard) els.unavailableCard.hidden = available;
    if (els.browser) els.browser.hidden = !available;
    if (available) return;

    if (els.unavailablePill) {
      els.unavailablePill.textContent = avail.pending
        ? '检测中'
        : avail.needsRuntime
          ? 'Runtime 未就绪'
          : avail.needsPolicy
            ? '权限受限'
            : '不可用';
      els.unavailablePill.className = 'status-pill warn';
    }
    setText(els.unavailableDesc, avail.reason || '工作区当前不可用。');
    if (els.openRuntimeBtn) els.openRuntimeBtn.hidden = !avail.needsRuntime;
    if (els.managePolicyBtn) els.managePolicyBtn.hidden = Boolean(avail.pending);
    if (els.retryBtn) els.retryBtn.hidden = Boolean(avail.pending);
  }

  function renderStatus(state) {
    const status = state.status || { text: '', tone: '' };
    if (!els.status) return;
    els.status.textContent = status.text || '';
    els.status.hidden = !status.text;
    els.status.className = status.tone ? `ws-status ${status.tone}` : 'ws-status';
  }

  function renderList(state) {
    const listEl = els.list;
    if (!listEl) return;
    const entries = Array.isArray(state.entries) ? state.entries : [];
    const entriesKey = entries.map((e) => `${e.type}|${e.path}|${e.size}`).join('\n');
    const changed = renderedEntries !== entriesKey;
    renderedEntries = entriesKey;

    if (els.listHint) {
      if (state.listLoading && entries.length === 0) {
        els.listHint.textContent = '读取中…';
      } else if (entries.length === 0 && state.listLoaded && !state.listError) {
        els.listHint.textContent = '空目录';
      } else {
        els.listHint.textContent = `${entries.length} 项${state.nextOffset != null ? ' · 还有更多' : ''}`;
      }
    }

    if (changed) {
      listEl.replaceChildren();
      if (entries.length === 0 && state.listLoaded && !state.listError) {
        const empty = document.createElement('div');
        empty.className = 'ws-empty';
        empty.textContent = '当前目录为空。可点击「新建文件」或「导入文件」。';
        listEl.append(empty);
      }
      for (let i = 0; i < entries.length; i += 1) {
        const entry = entries[i];
        const row = document.createElement('div');
        row.className = 'ws-entry';
        row.setAttribute('role', 'listitem');

        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = `ws-entry-main ${entry.type}`;
        btn.dataset.wsPath = entry.path;
        btn.dataset.wsType = entry.type;

        const badge = document.createElement('span');
        badge.className = 'ws-entry-badge';
        badge.textContent = entry.type === 'dir' ? '目录' : '文件';

        const name = document.createElement('span');
        name.className = 'ws-entry-name';
        name.textContent = entry.name;
        name.title = entry.path;

        const meta = document.createElement('span');
        meta.className = 'ws-entry-meta';
        meta.textContent = entry.type === 'dir' ? '打开目录' : formatBytes(entry.size);

        btn.append(badge, name, meta);
        btn.addEventListener('click', () => {
          if (entry.type === 'dir') {
            controller.enter(entry.path);
          } else {
            controller.openFile(entry.path);
          }
        });
        row.append(btn);
        listEl.append(row);
      }
    }

    setError(els.listError, state.listError || '');
    if (els.moreBtn) {
      els.moreBtn.hidden = state.nextOffset == null;
      els.moreBtn.disabled = Boolean(state.listLoading);
      els.moreBtn.textContent = state.listLoading ? '正在加载…' : '加载更多';
    }
  }

  function renderPreview(state) {
    const mode = state.mode || 'browse';
    if (els.previewCard) els.previewCard.hidden = mode !== 'preview';
    if (els.createCard) els.createCard.hidden = mode !== 'create';
    if (els.editCard) els.editCard.hidden = mode !== 'edit';
    if (els.moveCard) els.moveCard.hidden = mode !== 'move';
    if (mode !== 'preview') return;

    const preview = state.preview || { path: '', size: 0, pages: [], pageIndex: 0, loading: false, error: '' };
    const pages = Array.isArray(preview.pages) ? preview.pages : [];
    const pageIndex = Math.min(Math.max(0, preview.pageIndex || 0), Math.max(0, pages.length - 1));
    const page = pages.length > 0 ? pages[pageIndex] : null;

    setText(els.previewTitle, preview.path || '文件预览');
    if (els.previewTitle) els.previewTitle.title = preview.path || '';

    let metaText = '';
    if (preview.loading && !page) {
      metaText = '正在读取…';
    } else if (page) {
      const size = preview.size || page.size || 0;
      const more = page.nextOffset != null ? ' · 还有更多内容' : ' · 已到文件末尾';
      metaText = `${formatBytes(size)} · 第 ${pageIndex + 1} 页${more}`;
    }
    setText(els.previewMeta, metaText);

    setText(
      els.pageInfo,
      page
        ? `第 ${pageIndex + 1} 页 · 起始字节 ${page.offset}`
        : preview.loading
          ? '读取中…'
          : '无内容'
    );

    if (els.prevPageBtn) els.prevPageBtn.disabled = Boolean(preview.loading) || pageIndex <= 0;
    if (els.nextPageBtn) {
      const canNext =
        Boolean(page) && (pageIndex + 1 < pages.length || page.nextOffset != null);
      els.nextPageBtn.disabled = Boolean(preview.loading) || !canNext;
    }
    if (els.exportBtn) {
      els.exportBtn.disabled = Boolean(state.exporting) || Boolean(preview.loading) || !preview.path;
    }
    if (els.editBtn) {
      els.editBtn.disabled = Boolean(state.deleting) || Boolean(preview.loading) || !preview.path;
    }
    if (els.moveBtn) {
      els.moveBtn.disabled = Boolean(state.deleting) || Boolean(preview.loading) || !preview.path;
    }
    if (els.deleteBtn) {
      els.deleteBtn.disabled = Boolean(state.deleting) || !preview.path;
      els.deleteBtn.textContent = state.deleting ? '正在删除…' : '删除';
    }

    setError(els.previewError, preview.error || '');
    if (els.previewText) {
      if (page) {
        els.previewText.textContent = page.text;
      } else if (preview.loading) {
        els.previewText.textContent = '正在读取文件内容…';
      } else {
        els.previewText.textContent = '';
      }
    }
  }

  function renderCreate(state) {
    if (state.mode !== 'create') return;
    const create = state.create || { path: '', text: '', busy: false, error: '' };
    setValue(els.createPath, create.path || '');
    setValue(els.createText, create.text || '');
    setText(els.createCount, `已输入 ${utf8ByteLength(create.text || '')} 字节 UTF-8 文本`);
    if (els.createSubmitBtn) {
      els.createSubmitBtn.disabled = Boolean(create.busy);
      els.createSubmitBtn.textContent = create.busy ? '正在创建…' : '创建文件';
    }
    setError(els.createError, create.error || '');
  }

  function renderEdit(state) {
    if (state.mode !== 'edit') return;
    const edit = state.edit || { path: '', oldText: '', newText: '', previewed: false, diff: null, busy: false, error: '' };
    setText(els.editPathLabel, edit.path || '');
    if (els.editPathLabel) els.editPathLabel.title = edit.path || '';
    setValue(els.editOld, edit.oldText || '');
    setValue(els.editNew, edit.newText || '');
    if (els.editPreviewBtn) els.editPreviewBtn.disabled = Boolean(edit.busy);
    if (els.editConfirmBtn) els.editConfirmBtn.disabled = Boolean(edit.busy) || !edit.previewed;
    if (els.editUsePreviewBtn) {
      const hasPages = Boolean(state.preview && state.preview.pages && state.preview.pages.length > 0);
      els.editUsePreviewBtn.disabled = !hasPages || Boolean(edit.busy);
    }
    setError(els.editError, edit.error || '');

    const diff = edit.diff || null;
    if (els.editDiff) els.editDiff.hidden = !diff;
    if (diff && renderedDiff !== diff) {
      renderedDiff = diff;
      setText(els.editDiffMeta, `${diffSummaryText(diff)} · 原文 ${diff.oldLineCount} 行 → 新文 ${diff.newLineCount} 行`);
      if (els.editDiffBody) {
        els.editDiffBody.replaceChildren();
        const rows = Array.isArray(diff.rows) ? diff.rows : [];
        for (let i = 0; i < rows.length; i += 1) {
          const row = rows[i];
          const rowEl = document.createElement('div');
          rowEl.className = `ws-diff-row ${row.type}`;
          rowEl.setAttribute('role', 'listitem');
          const mark = document.createElement('span');
          mark.className = 'ws-diff-mark';
          mark.textContent = row.type === 'removed' ? '-' : row.type === 'added' ? '+' : ' ';
          const textEl = document.createElement('span');
          textEl.className = 'ws-diff-text';
          textEl.textContent = row.text;
          rowEl.append(mark, textEl);
          els.editDiffBody.append(rowEl);
        }
        if (diff.truncated) {
          const note = document.createElement('div');
          note.className = 'ws-diff-note';
          note.textContent = '差异内容较长，仅显示前 200 行；确认前请核对预览。';
          els.editDiffBody.append(note);
        }
      }
    } else if (!diff) {
      renderedDiff = null;
    }
  }

  function renderMove(state) {
    if (state.mode !== 'move') return;
    const move = state.move || { path: '', to: '', busy: false, error: '' };
    setText(els.moveFromLabel, move.path || '');
    if (els.moveFromLabel) els.moveFromLabel.title = move.path || '';
    setValue(els.moveTo, move.to || '');
    if (els.moveSubmitBtn) {
      els.moveSubmitBtn.disabled = Boolean(move.busy);
      els.moveSubmitBtn.textContent = move.busy ? '正在移动…' : '确认移动';
    }
    setError(els.moveError, move.error || '');
  }

  function render(state) {
    if (!state) return;
    const available = Boolean(state.availability && state.availability.available);
    renderAvailability(state);
    if (!available) {
      // Keep preview/create/edit/move panels hidden while unavailable to avoid dead controls.
      if (els.previewCard) els.previewCard.hidden = true;
      if (els.createCard) els.createCard.hidden = true;
      if (els.editCard) els.editCard.hidden = true;
      if (els.moveCard) els.moveCard.hidden = true;
      return;
    }
    renderStatus(state);
    renderList(state);
    renderPreview(state);
    renderCreate(state);
    renderEdit(state);
    renderMove(state);

    if (els.upBtn) els.upBtn.disabled = Boolean(state.listLoading) || !state.path || state.mode !== 'browse';
    if (els.refreshBtn) els.refreshBtn.disabled = Boolean(state.listLoading);
    if (els.importBtn) {
      els.importBtn.disabled = Boolean(state.importing);
      els.importBtn.textContent = state.importing ? '正在导入…' : '导入文件';
    }
    if (els.createBtn) els.createBtn.disabled = state.mode === 'create';
    setText(els.pathLabel, state.path ? `/${state.path}` : '/');
    if (els.pathLabel) els.pathLabel.title = state.path ? `工作区：${state.path}` : '工作区根目录';
  }

  // ==================== Event Binding ====================
  function onClick(el, handler) {
    if (!el) return;
    el.addEventListener('click', (event) => {
      if (el.disabled) return;
      event.preventDefault();
      handler(event);
    });
  }

  onClick(els.upBtn, () => controller.goUp());
  onClick(els.refreshBtn, () => controller.refresh());
  onClick(els.importBtn, () => controller.importFile());
  onClick(els.createBtn, () => controller.startCreate());
  onClick(els.moreBtn, () => controller.loadMore());
  onClick(els.openRuntimeBtn, () => onOpenRuntime());
  onClick(els.managePolicyBtn, () => onManagePolicy());
  onClick(els.retryBtn, () => onRetryRuntime());

  onClick(els.previewCloseBtn, () => controller.closePreview());
  onClick(els.prevPageBtn, () => controller.previewPrev());
  onClick(els.nextPageBtn, () => controller.previewNext());
  onClick(els.exportBtn, () => controller.exportFile());
  onClick(els.editBtn, () => controller.startEdit());
  onClick(els.moveBtn, () => controller.startMove());
  onClick(els.deleteBtn, () => {
    const path = controller.getState().preview.path;
    if (path) onRequestDelete(path);
  });

  onClick(els.createCloseBtn, () => controller.cancelCreate());
  onClick(els.createCancelBtn, () => controller.cancelCreate());
  onClick(els.createSubmitBtn, () => controller.submitCreate());
  if (els.createPath) {
    els.createPath.addEventListener('input', () => controller.updateCreate('path', els.createPath.value));
  }
  if (els.createText) {
    els.createText.addEventListener('input', () => controller.updateCreate('text', els.createText.value));
  }

  onClick(els.editCloseBtn, () => controller.cancelEdit());
  onClick(els.editCancelBtn, () => controller.cancelEdit());
  onClick(els.editUsePreviewBtn, () => controller.fillOldFromPreview());
  onClick(els.editPreviewBtn, () => controller.previewEdit());
  onClick(els.editConfirmBtn, () => controller.submitEdit());
  if (els.editOld) {
    els.editOld.addEventListener('input', () => controller.updateEdit('oldText', els.editOld.value));
  }
  if (els.editNew) {
    els.editNew.addEventListener('input', () => controller.updateEdit('newText', els.editNew.value));
  }

  onClick(els.moveCloseBtn, () => controller.cancelMove());
  onClick(els.moveCancelBtn, () => controller.cancelMove());
  onClick(els.moveSubmitBtn, () => controller.submitMove());
  if (els.moveTo) {
    els.moveTo.addEventListener('input', () => controller.updateMoveTo(els.moveTo.value));
  }

  const unsubscribe = controller.subscribe(render);
  render(controller.getState());

  return {
    render,
    refreshAvailability: () => controller.syncAvailability(),
    dispose: unsubscribe,
  };
}
