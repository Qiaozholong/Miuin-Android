// Miuin preview05 — Tool policy / mode indicator view (ESM)
// Renders tools controller state; never decides policy, never calls native except via bound handlers.

import {
  modeLabel,
  modeTone,
  describeMode,
  policyBudgetsText,
} from './ui-tool-policy.js';

const TONE_PILL_CLASS = Object.freeze({
  ok: 'ready',
  warn: 'warn',
  danger: 'danger',
  unknown: '',
});

/**
 * @param {{
 *   modeIndicatorBtn: HTMLElement|null,
 *   modeIndicatorLabel: HTMLElement|null,
 *   policyModePill: HTMLElement|null,
 *   policyDesc: HTMLElement|null,
 *   policyBudget: HTMLElement|null,
 *   policyStatus: HTMLElement|null,
 *   managePolicyBtn: HTMLButtonElement|null,
 *   refreshPolicyBtn: HTMLButtonElement|null,
 *   runtimePolicyHint: HTMLElement|null,
 * }} elements
 * @param {object} toolsState
 */
export function renderToolsPolicy(elements, toolsState) {
  if (!elements || !toolsState) return;
  const policy = toolsState.policy || null;
  const loading = Boolean(toolsState.policyLoading);
  const error = typeof toolsState.policyError === 'string' ? toolsState.policyError.trim() : '';
  const sessionError =
    typeof toolsState.sessionError === 'string' ? toolsState.sessionError.trim() : '';
  const manageBusy = Boolean(toolsState.policyManageBusy);

  const label = policy ? modeLabel(policy.mode) : '';
  const mode = policy ? policy.mode : error ? 'error' : loading ? 'pending' : 'unknown';

  if (elements.modeIndicatorBtn) {
    elements.modeIndicatorBtn.dataset.mode = mode;
    const indicatorText = label || (loading ? '工具…' : '工具');
    if (elements.modeIndicatorLabel) {
      elements.modeIndicatorLabel.textContent = indicatorText;
    }
    const accessibleTitle = policy
      ? `工具权限：${label}。${describeMode(policy.mode)}`
      : error
        ? `工具权限读取失败：${error}`
        : '正在读取工具权限…';
    elements.modeIndicatorBtn.title = accessibleTitle;
    elements.modeIndicatorBtn.setAttribute('aria-label', `工具权限：${indicatorText}，点击管理`);
  }

  if (elements.policyModePill) {
    const pillLabel = policy
      ? label
      : loading
        ? '读取中'
        : error
          ? '读取失败'
          : '未读取';
    elements.policyModePill.textContent = pillLabel;
    const tone = policy ? modeTone(policy.mode) : error ? 'danger' : 'unknown';
    const toneClass = TONE_PILL_CLASS[tone] || '';
    elements.policyModePill.className = toneClass ? `status-pill ${toneClass}` : 'status-pill';
  }

  if (elements.policyDesc) {
    if (policy) {
      elements.policyDesc.textContent = describeMode(policy.mode);
    } else if (error) {
      elements.policyDesc.textContent = '无法读取工具权限设置，请检查宿主连接或点击「重新读取」。';
    } else if (loading) {
      elements.policyDesc.textContent = '正在读取工具权限设置…';
    } else {
      elements.policyDesc.textContent = '尚未读取工具权限设置。';
    }
  }

  if (elements.policyBudget) {
    elements.policyBudget.textContent = policy ? policyBudgetsText(policy) : '';
  }

  if (elements.policyStatus) {
    let statusText = '';
    let statusTone = '';
    if (manageBusy) {
      statusText = '正在打开原生工具权限设置…';
    } else if (sessionError) {
      statusText = `会话同步失败：${sessionError}`;
      statusTone = 'warn';
    } else if (error) {
      statusText = `读取失败：${error}`;
      statusTone = 'error';
    } else if (loading) {
      statusText = '正在读取工具权限…';
    }
    elements.policyStatus.textContent = statusText;
    elements.policyStatus.className = statusTone
      ? `tool-card-footnote policy-status ${statusTone}`
      : 'tool-card-footnote policy-status';
  }

  if (elements.runtimePolicyHint) {
    let hint = '';
    let hintTone = '';
    if (policy && policy.mode === 'disabled') {
      hint = '工具已在设置中禁用；工作区、Shell 与 Python 工具当前均不可用。';
      hintTone = 'warn';
    } else if (policy && !policy.runtimeReady) {
      hint =
        '未检测到支持工作区工具的 Miuin Runtime（或版本过旧）。请安装/升级可选 Runtime，并打开一次完成初始化后点击「重新检测」。';
      hintTone = 'warn';
    } else if (!policy && error) {
      hint = '当前宿主可能较旧，无法读取工具权限。工作区与运行时工具不可用，请更新应用或 Runtime。';
      hintTone = 'warn';
    }
    elements.runtimePolicyHint.textContent = hint;
    elements.runtimePolicyHint.className = hintTone
      ? `tool-card-footnote runtime-policy-hint ${hintTone}`
      : 'tool-card-footnote runtime-policy-hint';
    elements.runtimePolicyHint.hidden = !hint;
  }

  if (elements.managePolicyBtn) {
    elements.managePolicyBtn.disabled = manageBusy;
    elements.managePolicyBtn.textContent = manageBusy ? '正在打开…' : '管理工具权限';
  }
  if (elements.refreshPolicyBtn) {
    elements.refreshPolicyBtn.disabled = loading || manageBusy;
  }
}
