// Miuin Android 0.9.0-preview06 — Assistant Settings, Context & Web Indicator View (ESM)
// Pure DOM rendering of ui-preferences-controller.js state. Strictly text nodes only;
// never interprets raw HTML, never persists directly, saves only on explicit user action.

import { clampText } from './ui-format.js';
import { describeWebState, webRouteFlags } from './ui-preview06-adapters.js';

function formatTokenShort(n) {
  const num = typeof n === 'number' && Number.isFinite(n) && n >= 0 ? Math.round(n) : 0;
  if (num >= 10000) return `${(num / 1000).toFixed(0)}k`;
  if (num >= 1000) return `${(num / 1000).toFixed(1)}k`;
  return String(num);
}

function setValueIfDifferent(el, value) {
  if (!el) return;
  const str = String(value ?? '');
  if (el.value !== str) {
    el.value = str;
  }
}

function formatRoleLabel(msg) {
  if (!msg || typeof msg !== 'object') return '消息';
  if (msg.kind === 'summary') return '历史摘要';
  if (msg.role === 'system') return '系统提示词';
  if (msg.role === 'assistant') return '助手';
  if (msg.role === 'tool') return '工具';
  return '用户';
}

/**
 * @param {{
 *   controller: object,
 *   elements: Record<string, HTMLElement|null>,
 *   getActiveSession: () => object|null,
 *   getRuntimeReady: () => boolean,
 *   isModelOnline: () => boolean,
 *   onOpenSheet: (tab: 'settings'|'context') => void,
 *   onCloseSheet: () => void,
 *   onCopyText: (text: string, btn: HTMLElement|null) => void,
 *   onPreviewText: (title: string, text: string) => void,
 *   onRequestDeletePreset: (preset: {id:string,name:string}) => void,
 *   onRequestModelSummary: (sessionId: string, messages: Array<object>) => void,
 *   onOpenWebSettings: () => void,
 *   onNotice: (text: string, tone?: string) => void,
 * }} options
 */
export function createAssistantView(options) {
  const controller = options.controller;
  const els = options.elements || {};
  const getActiveSession =
    typeof options.getActiveSession === 'function' ? options.getActiveSession : () => null;
  const getRuntimeReady =
    typeof options.getRuntimeReady === 'function' ? options.getRuntimeReady : () => false;
  const isModelOnline =
    typeof options.isModelOnline === 'function' ? options.isModelOnline : () => false;
  const isChatBusy =
    typeof options.isChatBusy === 'function' ? options.isChatBusy : () => false;
  const onOpenSheet = typeof options.onOpenSheet === 'function' ? options.onOpenSheet : () => {};
  const onCloseSheet = typeof options.onCloseSheet === 'function' ? options.onCloseSheet : () => {};
  const onCopyText = typeof options.onCopyText === 'function' ? options.onCopyText : () => {};
  const onPreviewText =
    typeof options.onPreviewText === 'function' ? options.onPreviewText : () => {};
  const onRequestDeletePreset =
    typeof options.onRequestDeletePreset === 'function' ? options.onRequestDeletePreset : () => {};
  const onRequestModelSummary =
    typeof options.onRequestModelSummary === 'function' ? options.onRequestModelSummary : () => {};
  const onToggleWeb =
    typeof options.onToggleWeb === 'function' ? options.onToggleWeb : () => {};
  const onOpenWebSettings =
    typeof options.onOpenWebSettings === 'function' ? options.onOpenWebSettings : () => {};
  const onNotice = typeof options.onNotice === 'function' ? options.onNotice : () => {};

  let activeTab = 'settings';
  let lastPromptText = '';
  let lastContextText = '';

  function switchTab(tab) {
    activeTab = tab === 'context' ? 'context' : 'settings';
    if (els.tabSettings) {
      const isSet = activeTab === 'settings';
      els.tabSettings.classList.toggle('active', isSet);
      els.tabSettings.setAttribute('aria-selected', String(isSet));
    }
    if (els.tabContext) {
      const isCtx = activeTab === 'context';
      els.tabContext.classList.toggle('active', isCtx);
      els.tabContext.setAttribute('aria-selected', String(isCtx));
    }
    if (els.paneSettings) els.paneSettings.hidden = activeTab !== 'settings';
    if (els.paneContext) els.paneContext.hidden = activeTab !== 'context';
  }

  function renderWebStatus(webState, busy) {
    const info = describeWebState(webState);
    const toggleDisabled = Boolean(busy);

    if (els.webIndicatorBtn) {
      els.webIndicatorBtn.dataset.web = info.dataWeb;
      els.webIndicatorBtn.dataset.webStatus = info.status;
      els.webIndicatorBtn.disabled = toggleDisabled;
      els.webIndicatorBtn.setAttribute('aria-pressed', String(info.active));
      els.webIndicatorBtn.setAttribute('aria-disabled', String(toggleDisabled));
      els.webIndicatorBtn.setAttribute(
        'aria-label',
        toggleDisabled ? `${info.chipLabel}，回复进行中暂不可切换` : info.ariaLabel
      );
      els.webIndicatorBtn.title = toggleDisabled
        ? `${info.chipLabel} · 回复进行中暂不可切换联网`
        : info.title;
    }
    if (els.webIndicatorLabel) {
      els.webIndicatorLabel.textContent = info.chipLabel;
    }
    if (els.policyWebSummary) {
      els.policyWebSummary.textContent = info.policySummary;
      const toneClass =
        info.status === 'blocked'
          ? 'blocked'
          : info.status === 'deepseek'
            ? 'deepseek'
            : info.active
              ? 'active'
              : '';
      els.policyWebSummary.className = toneClass
        ? `tool-card-footnote policy-web-summary ${toneClass}`
        : 'tool-card-footnote policy-web-summary';
    }
    if (els.toolsWebStatePill) {
      els.toolsWebStatePill.textContent = info.pillLabel;
      els.toolsWebStatePill.className = info.pillTone
        ? `status-pill ${info.pillTone}`
        : 'status-pill';
    }
    if (els.toolsWebDesc) {
      els.toolsWebDesc.textContent = info.desc;
    }
    if (els.toolsWebToggleBtn) {
      els.toolsWebToggleBtn.textContent = info.toggleLabel;
      els.toolsWebToggleBtn.disabled = toggleDisabled;
      els.toolsWebToggleBtn.title = toggleDisabled ? '回复进行中暂不可切换联网' : info.title;
    }
    return info;
  }

  function renderCompactStrip(state, session, savedCtxPreview) {
    const saved = state.saved;
    const activePreset = saved.presets.find((p) => p.id === saved.activePresetId) || null;
    const savedEff = savedCtxPreview.effective;

    if (els.assistantBtnLabel) {
      els.assistantBtnLabel.textContent = activePreset ? activePreset.name : '助手设定';
    }
    if (els.assistantBtn) {
      const extras = [];
      if (activePreset) extras.push(`预设：${activePreset.name}`);
      if (savedEff.instruction) extras.push('含会话指令');
      if (state.dirty) extras.push('有未保存更改');
      els.assistantBtn.title = extras.length > 0 ? extras.join(' · ') : '打开助手设定与系统提示词';
      els.assistantBtn.classList.toggle('has-preset', Boolean(activePreset || savedEff.instruction));
    }
    if (els.assistantDirtyDot) {
      els.assistantDirtyDot.hidden = !state.dirty;
    }

    const ratio = savedCtxPreview.ratio;
    const pct = Math.min(100, Math.round(ratio * 100));
    const tone = savedCtxPreview.overBudget || ratio >= 0.92 ? 'danger' : ratio >= 0.75 ? 'warn' : 'ok';

    if (els.contextMeterBtn) {
      els.contextMeterBtn.dataset.tone = tone;
      const pinCount = savedEff.pinned.length;
      const exCount = savedEff.excluded.length;
      const marks = [];
      if (pinCount > 0) marks.push(`固定 ${pinCount}`);
      if (exCount > 0) marks.push(`排除 ${exCount}`);
      if (savedEff.summary) marks.push('含摘要');
      const markSuffix = marks.length > 0 ? `（${marks.join('，')}）` : '';
      els.contextMeterBtn.title = `上下文估算：${savedCtxPreview.estimatedTokens} / ${savedCtxPreview.contextWindow} tokens${markSuffix} · 点击管理上下文`;
      els.contextMeterBtn.setAttribute(
        'aria-label',
        `上下文用量 ${savedCtxPreview.estimatedTokens} / ${savedCtxPreview.contextWindow} tokens，点击管理`
      );
    }
    if (els.contextMeterFill) {
      els.contextMeterFill.style.width = `${pct}%`;
    }
    if (els.contextMeterLabel) {
      els.contextMeterLabel.textContent = `${formatTokenShort(savedCtxPreview.estimatedTokens)}/${formatTokenShort(savedCtxPreview.contextWindow)}`;
    }
  }

  function renderPresetsSection(draft) {
    const presets = Array.isArray(draft.presets) ? draft.presets : [];
    const activeId = draft.activePresetId || '';
    const selected = presets.find((p) => p.id === activeId) || null;

    if (els.presetCountHint) {
      els.presetCountHint.textContent =
        presets.length > 0 ? `共 ${presets.length} 个预设` : '暂无自定义预设';
    }

    if (els.presetList) {
      els.presetList.replaceChildren();

      const noneBtn = document.createElement('button');
      noneBtn.type = 'button';
      noneBtn.className = activeId === '' ? 'preset-chip active' : 'preset-chip';
      noneBtn.dataset.presetId = '';
      noneBtn.setAttribute('aria-pressed', String(activeId === ''));
      noneBtn.textContent = '不使用预设';
      noneBtn.addEventListener('click', () => controller.selectPreset(''));
      els.presetList.append(noneBtn);

      for (let i = 0; i < presets.length; i += 1) {
        const p = presets[i];
        const isActive = p.id === activeId;
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = isActive ? 'preset-chip active' : 'preset-chip';
        btn.dataset.presetId = p.id;
        btn.setAttribute('aria-pressed', String(isActive));
        btn.textContent = p.name;
        btn.title = p.name;
        btn.addEventListener('click', () => controller.selectPreset(p.id));
        els.presetList.append(btn);
      }
    }

    if (els.presetEditorCard) {
      els.presetEditorCard.hidden = !selected;
    }
    if (selected) {
      setValueIfDifferent(els.presetNameInput, selected.name);
      setValueIfDifferent(els.presetPromptInput, selected.prompt);
      if (els.presetDeleteBtn) {
        els.presetDeleteBtn.disabled = false;
      }
    }
  }

  function renderContextMarksList(session, eff) {
    const messages = session && Array.isArray(session.messages) ? session.messages : [];
    const pinnedSet = new Set(eff.pinned);
    const excludedSet = new Set(eff.excluded);

    if (els.ctxMarksCount) {
      els.ctxMarksCount.textContent = `已固定 ${eff.pinned.length} 条 · 已排除 ${eff.excluded.length} 条`;
    }
    if (els.ctxClearMarksBtn) {
      els.ctxClearMarksBtn.disabled = eff.pinned.length === 0 && eff.excluded.length === 0;
    }

    if (!els.ctxMsgList) return;
    els.ctxMsgList.replaceChildren();

    if (messages.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'ctx-empty';
      empty.textContent = '当前对话暂无消息。发送对话后可按索引固定关键消息或排除无关消息。';
      els.ctxMsgList.append(empty);
      return;
    }

    for (let i = 0; i < messages.length; i += 1) {
      const msg = messages[i];
      const isPinned = pinnedSet.has(i);
      const isExcluded = excludedSet.has(i);

      const row = document.createElement('div');
      row.className = 'ctx-msg-row';
      if (isPinned) row.classList.add('pinned');
      if (isExcluded) row.classList.add('excluded');
      row.setAttribute('role', 'listitem');
      row.dataset.ctxIndex = String(i);

      const info = document.createElement('div');
      info.className = 'ctx-msg-info';

      const idxTag = document.createElement('span');
      idxTag.className = 'ctx-msg-idx';
      idxTag.textContent = `#${i} · ${msg.role === 'assistant' ? '助手' : '用户'}`;

      const snippet = document.createElement('span');
      snippet.className = 'ctx-msg-snippet';
      snippet.textContent = clampText(String(msg.text || '').replace(/\s+/g, ' ').trim(), 48);

      info.append(idxTag, snippet);

      const actions = document.createElement('div');
      actions.className = 'ctx-msg-actions';

      const pinBtn = document.createElement('button');
      pinBtn.type = 'button';
      pinBtn.className = isPinned ? 'mini-pill-btn mint' : 'mini-pill-btn';
      pinBtn.dataset.ctxAction = 'pin';
      pinBtn.setAttribute('aria-pressed', String(isPinned));
      pinBtn.textContent = isPinned ? '已固定' : '固定';
      pinBtn.addEventListener('click', () => {
        controller.togglePin(session.id, i);
      });

      const exBtn = document.createElement('button');
      exBtn.type = 'button';
      exBtn.className = isExcluded ? 'mini-pill-btn danger' : 'mini-pill-btn';
      exBtn.dataset.ctxAction = 'exclude';
      exBtn.setAttribute('aria-pressed', String(isExcluded));
      exBtn.textContent = isExcluded ? '已排除' : '排除';
      exBtn.addEventListener('click', () => {
        controller.toggleExclude(session.id, i);
      });

      actions.append(pinBtn, exBtn);
      row.append(info, actions);
      els.ctxMsgList.append(row);
    }
  }

  function renderContextPreview(ctxPreview) {
    const msgs = Array.isArray(ctxPreview.messages) ? ctxPreview.messages : [];
    if (els.ctxPreviewMeta) {
      els.ctxPreviewMeta.textContent = ctxPreview.includesSystemMessage
        ? `发送 ${msgs.length} 条消息（含系统提示词）· 合计约 ${ctxPreview.estimatedTokens} tokens`
        : `发送 ${msgs.length} 条历史/摘要 · 合计约 ${ctxPreview.estimatedTokens} tokens（含系统提示词 ${ctxPreview.systemTokens}）`;
    }

    const fullLines = msgs.map((m, idx) => {
      const role = formatRoleLabel(m);
      const pinTag = m && m.pinned ? ' [固定]' : '';
      const content = m && typeof m.content === 'string' ? m.content : m && typeof m.text === 'string' ? m.text : '';
      return `${idx + 1}. [${role}${pinTag}]\n${content}`;
    });
    lastContextText = fullLines.length > 0 ? fullLines.join('\n\n') : '当前暂无将随请求发送的历史消息。';

    if (!els.ctxPreviewList) return;
    els.ctxPreviewList.replaceChildren();

    if (msgs.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'ctx-empty';
      empty.textContent = '当前没有可发送的历史消息（仅发送系统提示词与下次用户输入）。';
      els.ctxPreviewList.append(empty);
      return;
    }

    for (let i = 0; i < msgs.length; i += 1) {
      const m = msgs[i];
      const item = document.createElement('div');
      item.className = 'ctx-preview-item';
      if (m && (m.kind === 'summary' || m.role === 'system')) item.classList.add('summary');
      if (m && m.pinned) item.classList.add('pinned');
      item.setAttribute('role', 'listitem');

      const head = document.createElement('div');
      head.className = 'ctx-preview-head';

      const roleEl = document.createElement('span');
      roleEl.className = 'ctx-preview-role';
      roleEl.textContent = `${formatRoleLabel(m)}${typeof m.index === 'number' ? ` #${m.index}` : ''}`;

      head.append(roleEl);
      if (m && m.pinned) {
        const pinEl = document.createElement('span');
        pinEl.className = 'ctx-preview-tag';
        pinEl.textContent = '已固定';
        head.append(pinEl);
      }

      const body = document.createElement('p');
      body.className = 'ctx-preview-body';
      const content = m && typeof m.content === 'string' ? m.content : m && typeof m.text === 'string' ? m.text : '';
      body.textContent = clampText(content, 180);

      item.append(head, body);
      els.ctxPreviewList.append(item);
    }
  }

  function render() {
    const state = controller.getState();
    const session = getActiveSession();
    const sessionId = session ? session.id : '';
    const history = session && Array.isArray(session.messages) ? session.messages : [];
    const runtimeReady = Boolean(getRuntimeReady());
    const busy = Boolean(isChatBusy());
    const webState = state.webState || { enabled: Boolean(state.webEnabled) };
    const route = webRouteFlags(webState);

    const webInfo = renderWebStatus(webState, busy);

    // Compact strip always reflects SAVED effective settings (what agent actually uses)
    const savedCtxPreview = controller.getContextPreview(sessionId, history, {
      runtimeReady,
      webEnabled: route.webEnabled,
      nativeWeb: route.nativeWeb,
      useDraft: false,
    });
    renderCompactStrip(state, session, savedCtxPreview);

    // Editor & live previews inside the sheet reflect DRAFT state
    const draft = state.draft;
    const draftEff = controller.getEffective(sessionId, { useDraft: true });
    const promptPreview = controller.getPromptPreview(sessionId, {
      runtimeReady,
      webEnabled: route.webEnabled,
      nativeWeb: route.nativeWeb,
      useDraft: true,
    });
    const draftCtxPreview = controller.getContextPreview(sessionId, history, {
      runtimeReady,
      webEnabled: route.webEnabled,
      nativeWeb: route.nativeWeb,
      useDraft: true,
    });

    if (els.prefDirtyPill) {
      els.prefDirtyPill.textContent = state.saving
        ? '正在保存…'
        : state.dirty
          ? '有未保存更改'
          : '已保存';
      els.prefDirtyPill.className = state.dirty ? 'status-pill warn' : 'status-pill ready';
    }
    if (els.prefSaveBtn) {
      els.prefSaveBtn.disabled = Boolean(state.saving) || !state.dirty;
      els.prefSaveBtn.textContent = state.saving ? '正在保存…' : '保存设置';
    }
    if (els.prefDiscardBtn) {
      els.prefDiscardBtn.disabled = Boolean(state.saving) || !state.dirty;
    }
    if (els.prefSaveStatus) {
      els.prefSaveStatus.textContent = state.statusText || '';
      els.prefSaveStatus.hidden = !state.statusText;
      els.prefSaveStatus.className = state.statusTone
        ? `pref-status ${state.statusTone}`
        : 'pref-status';
    }

    // Settings tab fields
    setValueIfDifferent(els.prefGlobalPrompt, draft.globalPrompt);
    if (els.prefGlobalTokens) {
      els.prefGlobalTokens.textContent = `${draft.globalPrompt.length} 字`;
    }

    renderPresetsSection(draft);

    if (els.presetJsonStatus) {
      els.presetJsonStatus.textContent = state.jsonStatusText || '';
      els.presetJsonStatus.hidden = !state.jsonStatusText;
      els.presetJsonStatus.className = state.jsonStatusTone
        ? `pref-status ${state.jsonStatusTone}`
        : 'pref-status';
    }

    if (els.prefSessionTitleHint) {
      els.prefSessionTitleHint.textContent = session
        ? `仅作用于「${clampText(session.title || '新对话', 16)}」`
        : '仅作用于当前会话';
    }
    setValueIfDifferent(els.prefSessionInstruction, draftEff.instruction);

    lastPromptText = promptPreview.prompt;
    if (els.promptPreviewTokens) {
      els.promptPreviewTokens.textContent = `约 ${promptPreview.tokens} tokens`;
    }
    if (els.promptPreviewCaps) {
      els.promptPreviewCaps.textContent = `Runtime：${runtimeReady ? '就绪' : '未就绪'} · 联网：${webInfo.shortLabel}`;
    }
    if (els.promptPreviewText) {
      els.promptPreviewText.textContent = promptPreview.prompt;
    }

    // Context tab fields
    const pct = Math.min(100, Math.round(draftCtxPreview.ratio * 100));
    const tone = draftCtxPreview.overBudget || draftCtxPreview.ratio >= 0.92 ? 'danger' : draftCtxPreview.ratio >= 0.75 ? 'warn' : 'ok';
    if (els.ctxMeterBarFill) {
      els.ctxMeterBarFill.style.width = `${pct}%`;
      els.ctxMeterBarFill.dataset.tone = tone;
    }
    if (els.ctxMeterDetail) {
      const warnSuffix = draftCtxPreview.overBudget ? ' · 已超出窗口预算' : '';
      els.ctxMeterDetail.textContent = `估算 ${draftCtxPreview.estimatedTokens} / ${draftCtxPreview.contextWindow} tokens（${pct}%）${warnSuffix}`;
    }
    setValueIfDifferent(els.prefContextWindow, String(draft.contextWindow));
    if (Array.isArray(els.ctxWindowPresetBtns)) {
      for (const btn of els.ctxWindowPresetBtns) {
        const val = Number(btn.dataset.ctxWindow);
        btn.classList.toggle('active', val === draft.contextWindow);
      }
    }
    if (els.prefAutoCompact) {
      els.prefAutoCompact.checked = draft.autoCompact === true;
    }

    // Manual summary & compaction
    if (els.ctxCompactedBadge) {
      els.ctxCompactedBadge.textContent =
        draftEff.summary && draftEff.compactedCount > 0
          ? `摘要覆盖前 ${draftEff.compactedCount} 条`
          : draftEff.summary
            ? '手动补充摘要'
            : '未启用摘要';
      els.ctxCompactedBadge.className = draftEff.summary ? 'status-pill ready' : 'status-pill';
    }
    setValueIfDifferent(els.prefSessionSummary, draftEff.summary);
    if (els.prefCompactedCount) {
      els.prefCompactedCount.max = String(history.length);
      setValueIfDifferent(els.prefCompactedCount, String(draftEff.compactedCount));
    }
    if (els.ctxLocalSummaryBtn) {
      els.ctxLocalSummaryBtn.disabled = history.length === 0 || Boolean(state.summarizing);
    }
    if (els.ctxModelSummaryBtn) {
      const online = Boolean(isModelOnline());
      els.ctxModelSummaryBtn.disabled = !online || history.length === 0 || Boolean(state.summarizing);
      els.ctxModelSummaryBtn.textContent = state.summarizing ? '正在生成…' : '模型生成摘要';
      els.ctxModelSummaryBtn.title = online
        ? '需手动确认后将历史发给已启用模型生成摘要'
        : '仅在启用在线模型时可用';
    }
    if (els.ctxClearSummaryBtn) {
      els.ctxClearSummaryBtn.disabled = !draftEff.summary && draftEff.compactedCount === 0;
    }
    if (els.ctxSummaryStatus) {
      els.ctxSummaryStatus.textContent = state.summaryStatusText || '';
      els.ctxSummaryStatus.hidden = !state.summaryStatusText;
      els.ctxSummaryStatus.className = state.summaryStatusTone
        ? `pref-status ${state.summaryStatusTone}`
        : 'pref-status';
    }

    renderContextMarksList(session, draftEff);
    renderContextPreview(draftCtxPreview);
  }

  // ==================== Event Wiring ====================
  if (els.assistantBtn) {
    els.assistantBtn.addEventListener('click', () => {
      switchTab('settings');
      onOpenSheet('settings');
    });
  }
  if (els.contextMeterBtn) {
    els.contextMeterBtn.addEventListener('click', () => {
      switchTab('context');
      onOpenSheet('context');
    });
  }
  if (els.webIndicatorBtn) {
    els.webIndicatorBtn.addEventListener('click', () => onToggleWeb());
  }
  if (els.toolsWebToggleBtn) {
    els.toolsWebToggleBtn.addEventListener('click', () => onToggleWeb());
  }
  if (els.policyWebSettingsBtn) {
    els.policyWebSettingsBtn.addEventListener('click', () => onOpenWebSettings());
  }
  if (els.toolsWebSettingsBtn) {
    els.toolsWebSettingsBtn.addEventListener('click', () => onOpenWebSettings());
  }
  if (els.closeSheetBtn) {
    els.closeSheetBtn.addEventListener('click', () => onCloseSheet());
  }
  if (els.sheetBackdrop) {
    els.sheetBackdrop.addEventListener('click', (e) => {
      if (e.target === els.sheetBackdrop) onCloseSheet();
    });
  }
  if (els.tabSettings) {
    els.tabSettings.addEventListener('click', () => switchTab('settings'));
  }
  if (els.tabContext) {
    els.tabContext.addEventListener('click', () => switchTab('context'));
  }

  if (els.prefGlobalPrompt) {
    els.prefGlobalPrompt.addEventListener('input', () => {
      controller.setGlobalPrompt(els.prefGlobalPrompt.value);
    });
  }

  if (els.presetNewBtn) {
    els.presetNewBtn.addEventListener('click', () => {
      controller.createPreset();
      if (els.presetNameInput) els.presetNameInput.focus();
    });
  }
  if (els.presetNameInput) {
    els.presetNameInput.addEventListener('input', () => {
      const id = controller.getState().draft.activePresetId;
      if (id) controller.updatePreset(id, { name: els.presetNameInput.value });
    });
  }
  if (els.presetPromptInput) {
    els.presetPromptInput.addEventListener('input', () => {
      const id = controller.getState().draft.activePresetId;
      if (id) controller.updatePreset(id, { prompt: els.presetPromptInput.value });
    });
  }
  if (els.presetDeleteBtn) {
    els.presetDeleteBtn.addEventListener('click', () => {
      const draft = controller.getState().draft;
      const selected = draft.presets.find((p) => p.id === draft.activePresetId);
      if (selected) onRequestDeletePreset(selected);
    });
  }

  if (els.presetExportBtn) {
    els.presetExportBtn.addEventListener('click', () => {
      const text = controller.exportPresetsJson();
      if (els.presetJsonArea) {
        els.presetJsonArea.value = text;
        els.presetJsonArea.focus();
        els.presetJsonArea.select();
      }
    });
  }
  if (els.presetCopyJsonBtn) {
    els.presetCopyJsonBtn.addEventListener('click', () => {
      const text =
        els.presetJsonArea && els.presetJsonArea.value.trim()
          ? els.presetJsonArea.value
          : controller.exportPresetsJson();
      if (els.presetJsonArea && !els.presetJsonArea.value.trim()) {
        els.presetJsonArea.value = text;
      }
      onCopyText(text, els.presetCopyJsonBtn);
    });
  }
  if (els.presetImportBtn) {
    els.presetImportBtn.addEventListener('click', () => {
      const raw = els.presetJsonArea ? els.presetJsonArea.value : '';
      controller.importPresetsJson(raw);
    });
  }

  if (els.prefSessionInstruction) {
    els.prefSessionInstruction.addEventListener('input', () => {
      const sess = getActiveSession();
      if (sess) controller.setSessionInstruction(sess.id, els.prefSessionInstruction.value);
    });
  }
  if (els.promptPreviewExpandBtn) {
    els.promptPreviewExpandBtn.addEventListener('click', () => {
      onPreviewText('最终 System Prompt 预览', lastPromptText);
    });
  }

  if (Array.isArray(els.ctxWindowPresetBtns)) {
    for (const btn of els.ctxWindowPresetBtns) {
      btn.addEventListener('click', () => {
        const val = Number(btn.dataset.ctxWindow);
        if (Number.isFinite(val)) controller.setContextWindow(val);
      });
    }
  }
  if (els.prefContextWindow) {
    els.prefContextWindow.addEventListener('change', () => {
      controller.setContextWindow(els.prefContextWindow.value);
    });
  }
  if (els.prefAutoCompact) {
    els.prefAutoCompact.addEventListener('change', () => {
      controller.setAutoCompact(els.prefAutoCompact.checked);
    });
  }

  if (els.prefSessionSummary) {
    els.prefSessionSummary.addEventListener('input', () => {
      const sess = getActiveSession();
      if (sess) controller.setSessionSummary(sess.id, els.prefSessionSummary.value);
    });
  }
  if (els.prefCompactedCount) {
    els.prefCompactedCount.addEventListener('change', () => {
      const sess = getActiveSession();
      if (sess) controller.setCompactedCount(sess.id, els.prefCompactedCount.value);
    });
  }
  if (els.ctxLocalSummaryBtn) {
    els.ctxLocalSummaryBtn.addEventListener('click', () => {
      const sess = getActiveSession();
      if (sess) controller.generateLocalSummary(sess.id, sess.messages);
    });
  }
  if (els.ctxModelSummaryBtn) {
    els.ctxModelSummaryBtn.addEventListener('click', () => {
      const sess = getActiveSession();
      if (sess) onRequestModelSummary(sess.id, sess.messages);
    });
  }
  if (els.ctxClearSummaryBtn) {
    els.ctxClearSummaryBtn.addEventListener('click', () => {
      const sess = getActiveSession();
      if (sess) controller.clearSessionSummary(sess.id);
    });
  }
  if (els.ctxClearMarksBtn) {
    els.ctxClearMarksBtn.addEventListener('click', () => {
      const sess = getActiveSession();
      if (sess) controller.clearSessionMarks(sess.id);
    });
  }
  if (els.ctxPreviewExpandBtn) {
    els.ctxPreviewExpandBtn.addEventListener('click', () => {
      onPreviewText('实际发送上下文预览', lastContextText);
    });
  }

  if (els.prefSaveBtn) {
    els.prefSaveBtn.addEventListener('click', async () => {
      const res = await controller.save();
      if (res && res.ok) {
        onNotice('助手与上下文设置已保存并应用。', 'ok');
      } else if (res && res.error) {
        onNotice(res.error, 'error');
      }
    });
  }
  if (els.prefDiscardBtn) {
    els.prefDiscardBtn.addEventListener('click', () => {
      controller.discardDraft();
    });
  }

  const unsubscribe = controller.subscribe(() => render());
  switchTab('settings');
  render();

  return {
    render,
    switchTab,
    dispose: unsubscribe,
  };
}
