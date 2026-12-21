// Miuin preview05 — DOM-free line diff helper for edit previews (ESM)
// Pure formatting helper: it never decides whether an edit is allowed; the native/runtime
// layer still validates uniqueness and rejects invalid edits.

/**
 * Build a deterministic, bounded line-level diff preview for replacing `oldText` with `newText`.
 * Uses common prefix/suffix trimming so even large files stay O(n) and mobile-friendly.
 *
 * @param {string} oldText
 * @param {string} newText
 * @param {{ maxLines?: number, context?: number }} [options]
 * @returns {{
 *   rows: Array<{ type: 'same'|'removed'|'added', text: string }>,
 *   truncated: boolean,
 *   changed: boolean,
 *   removedLines: number,
 *   addedLines: number,
 *   oldLineCount: number,
 *   newLineCount: number,
 * }}
 */
export function buildLineDiff(oldText, newText, options = {}) {
  const maxLines =
    Number.isFinite(options.maxLines) && options.maxLines > 0 ? Math.floor(options.maxLines) : 200;
  const context =
    Number.isFinite(options.context) && options.context >= 0 ? Math.floor(options.context) : 2;

  const oldStr = String(oldText ?? '');
  const newStr = String(newText ?? '');
  const oldLines = oldStr === '' ? [] : oldStr.split(/\r?\n/);
  const newLines = newStr === '' ? [] : newStr.split(/\r?\n/);

  let prefix = 0;
  while (
    prefix < oldLines.length &&
    prefix < newLines.length &&
    oldLines[prefix] === newLines[prefix]
  ) {
    prefix += 1;
  }

  let suffix = 0;
  while (
    suffix < oldLines.length - prefix &&
    suffix < newLines.length - prefix &&
    oldLines[oldLines.length - 1 - suffix] === newLines[newLines.length - 1 - suffix]
  ) {
    suffix += 1;
  }

  let removed = oldLines.slice(prefix, oldLines.length - suffix);
  let added = newLines.slice(prefix, newLines.length - suffix);

  // Only line-ending / invisible differences remain: show whole fragments instead of "no change".
  if (oldStr !== newStr && removed.length === 0 && added.length === 0) {
    removed = oldLines.slice();
    added = newLines.slice();
    prefix = 0;
    suffix = 0;
  }

  const rows = [];
  const beforeStart = Math.max(0, prefix - context);
  for (let i = beforeStart; i < prefix; i += 1) {
    rows.push({ type: 'same', text: oldLines[i] });
  }
  for (let i = 0; i < removed.length; i += 1) {
    rows.push({ type: 'removed', text: removed[i] });
  }
  for (let i = 0; i < added.length; i += 1) {
    rows.push({ type: 'added', text: added[i] });
  }
  const afterStart = oldLines.length - suffix;
  const afterEnd = Math.min(oldLines.length, afterStart + context);
  for (let i = afterStart; i < afterEnd; i += 1) {
    rows.push({ type: 'same', text: oldLines[i] });
  }

  const truncated = rows.length > maxLines;
  return {
    rows: truncated ? rows.slice(0, maxLines) : rows,
    truncated,
    changed: oldStr !== newStr,
    removedLines: removed.length,
    addedLines: added.length,
    oldLineCount: oldLines.length,
    newLineCount: newLines.length,
  };
}

export function diffSummaryText(diff) {
  if (!diff || typeof diff !== 'object') return '';
  if (!diff.changed) return '没有改动';
  const parts = [`删除 ${diff.removedLines} 行`, `新增 ${diff.addedLines} 行`];
  if (diff.truncated) parts.push('仅显示前 200 行');
  return parts.join(' · ');
}
