// Miuin preview05 — DOM-free tool policy presentation helpers (ESM)
// Native owns all policy enforcement, grants and budgets. These helpers only normalize the
// reported policy object for display and describe availability; they never elevate privileges.

export const TOOL_MODES = Object.freeze(['strict', 'standard', 'readonly', 'disabled', 'auto']);

export const TOOL_MODE_LABELS = Object.freeze({
  strict: '严格',
  standard: '标准',
  readonly: '只读',
  disabled: '禁用',
  auto: '自动',
});

export const TOOL_MODE_TONES = Object.freeze({
  strict: 'ok',
  standard: 'ok',
  readonly: 'warn',
  disabled: 'warn',
  auto: 'danger',
});

export const TOOL_MODE_DESCRIPTIONS = Object.freeze({
  strict: '严格：未授权的工作区操作需确认，可按会话授权。删除、导入和导出工具始终询问。',
  standard: '标准：只读以及新建/唯一替换自动执行；未授权的移动、Shell 与 Python 需确认。',
  readonly: '只读：仅允许读取与查看工作区，不能创建、修改、移动或删除文件。',
  disabled: '禁用：所有工具调用均已关闭，模型只能进行纯文本对话。',
  auto: '自动：工具可在无逐次确认的情况下执行，Shell 与 Python 拥有 Runtime 任意访问能力，请谨慎使用。',
});

function boundedInt(value, fallback) {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0
    ? Math.floor(value)
    : fallback;
}

/**
 * Normalize the policy object returned by native `tool_policy` / `manage_policy`.
 * Returns null when the payload is not a recognizable policy object.
 * @param {unknown} raw
 */
export function normalizePolicy(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const mode = typeof raw.mode === 'string' ? raw.mode.trim().toLowerCase() : '';
  if (!TOOL_MODES.includes(mode)) return null;

  const grants = {};
  if (raw.grants && typeof raw.grants === 'object' && !Array.isArray(raw.grants)) {
    for (const key of Object.keys(raw.grants)) {
      const cleanKey = String(key).slice(0, 64);
      if (!cleanKey) continue;
      const value = raw.grants[key];
      grants[cleanKey] =
        typeof value === 'string' ? value.slice(0, 64) : value === true ? true : false;
    }
  }

  return {
    mode,
    timeoutSeconds: boundedInt(raw.timeoutSeconds, 60),
    maxModelCalls: boundedInt(raw.maxModelCalls, 24),
    maxToolCalls: boundedInt(raw.maxToolCalls, 16),
    grants,
    runtimeReady: raw.runtimeReady === true,
  };
}

export function modeLabel(mode) {
  return TOOL_MODE_LABELS[mode] || '';
}

export function modeTone(mode) {
  return TOOL_MODE_TONES[mode] || 'unknown';
}

export function describeMode(mode) {
  return TOOL_MODE_DESCRIPTIONS[mode] || '正在读取工具权限设置…';
}

export function countGrants(policy) {
  if (!policy || !policy.grants || typeof policy.grants !== 'object') return 0;
  return Object.keys(policy.grants).length;
}

export function policyBudgetsText(policy) {
  if (!policy) return '';
  const grants = countGrants(policy);
  return [
    `超时 ${policy.timeoutSeconds} 秒`,
    `每回合模型 ${policy.maxModelCalls} 次`,
    `工具调用 ${policy.maxToolCalls} 次`,
    grants > 0 ? `会话授权 ${grants} 项` : '暂无会话授权',
    policy.runtimeReady ? 'Runtime 就绪' : 'Runtime 未就绪',
  ].join(' · ');
}

/**
 * Derive workspace browser availability from tools controller state.
 * UI only; native still enforces every call.
 * @param {{ policy?: object|null, policyError?: string, policyLoading?: boolean }} toolsState
 */
export function workspaceAvailability(toolsState) {
  const state = toolsState && typeof toolsState === 'object' ? toolsState : {};
  const policy = state.policy || null;
  const error = typeof state.policyError === 'string' ? state.policyError.trim() : '';

  if (!policy) {
    if (error) {
      return {
        available: false,
        pending: false,
        needsRuntime: true,
        needsPolicy: true,
        reason: `${error} 请确认宿主支持工具接口，并检测或升级可选的 Miuin Runtime。`,
      };
    }
    return {
      available: false,
      pending: true,
      needsRuntime: false,
      needsPolicy: true,
      reason: '正在读取工具权限与 Runtime 状态…',
    };
  }
  if (policy.mode === 'disabled') {
    return {
      available: false,
      pending: false,
      needsRuntime: false,
      needsPolicy: true,
      reason: '工具权限当前为「禁用」，请在「管理工具权限」中调整。',
    };
  }
  if (!policy.runtimeReady) {
    return {
      available: false,
      pending: false,
      needsRuntime: true,
      needsPolicy: false,
      reason: '未检测到支持工作区工具的 Miuin Runtime，请安装或升级 Runtime 后重新检测。',
    };
  }
  return { available: true, pending: false, needsRuntime: false, needsPolicy: false, reason: '' };
}
