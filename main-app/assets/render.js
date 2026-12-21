// Miuin Android 0.9.0-preview04 — Safe Markdown Renderer (ESM)
//
// Contract:
//   renderMarkdown(element, text) — synchronously replaces element's children with
//   nodes built exclusively with document.createElement / createTextNode /
//   createDocumentFragment and textContent. Raw HTML is never interpreted, and no
//   script-evaluation or raw-HTML string sink is used anywhere in this module.
//
// Features:
//   - Headings (# .. ######), paragraphs with <br> line breaks, horizontal rules
//   - Blockquotes (nested), unordered/ordered lists (nested + continuations)
//   - Fenced code blocks (``` / ~~~, closed or streaming-unclosed) with language
//     label and copy button; inline code spans (single or multi backticks)
//   - Emphasis: *em*, _em_, **strong**, __strong__, ***both***, ~~strike~~
//   - Simple GFM pipe tables (header + separator + rows) in a horizontally
//     scrollable wrapper; alignment via internal classes
//   - Streaming partials: incomplete fences, emphasis, tables, lists and
//     blockquotes render without throwing or losing text
//   - No external loads: never creates image/frame/script/link/object/media/
//     anchor elements, never performs network requests, never navigates
//   - Copy uses navigator.clipboard.writeText with a local textarea +
//     document.execCommand('copy') fallback and human-readable Chinese feedback

export function renderMarkdown(element, text) {
  if (!element || typeof element !== 'object') {
    throw new TypeError('renderMarkdown requires a DOM element');
  }
  const doc =
    element.ownerDocument ||
    (typeof document !== 'undefined' && document ? document : null);
  if (!doc || typeof doc.createElement !== 'function') {
    throw new TypeError('renderMarkdown requires a DOM document');
  }
  const source =
    typeof text === 'string' ? text : text === null || text === undefined ? '' : String(text);
  const fragment = doc.createDocumentFragment();
  const normalized = source.replace(/\r\n?/g, '\n');
  const lines = normalized.split('\n');
  parseBlocks(lines, fragment, doc);
  ensureRootClass(element);
  replaceContent(element, fragment);
}

function ensureRootClass(element) {
  if (element.classList && typeof element.classList.add === 'function') {
    element.classList.add('md-content');
    return;
  }
  if (typeof element.className === 'string') {
    const parts = element.className.split(/\s+/).filter(Boolean);
    if (parts.indexOf('md-content') === -1) {
      parts.push('md-content');
      element.className = parts.join(' ');
    }
  }
}

function replaceContent(element, fragment) {
  if (typeof element.replaceChildren === 'function') {
    element.replaceChildren(fragment);
    return;
  }
  if (typeof element.removeChild === 'function') {
    while (element.firstChild) {
      element.removeChild(element.firstChild);
    }
  }
  element.appendChild(fragment);
}

function makeEl(doc, tag, className) {
  const el = doc.createElement(tag);
  if (className) {
    el.className = className;
  }
  return el;
}

function appendText(doc, parent, text) {
  if (text) {
    parent.appendChild(doc.createTextNode(text));
  }
}

function isBlankLine(line) {
  return line.trim().length === 0;
}

function matchFenceOpen(line) {
  const match = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(line);
  if (!match) {
    return null;
  }
  const fence = match[1];
  const char = fence[0];
  const info = match[2] || '';
  if (char === '`' && info.indexOf('`') !== -1) {
    return null;
  }
  let lang = info.trim().split(/\s+/)[0] || '';
  lang = lang.replace(/[\u0000-\u001F\u007F-\u009F]/g, '').slice(0, 24);
  return { char, length: fence.length, lang };
}

function matchFenceClose(line, char, minLength) {
  const match = /^ {0,3}(`{3,}|~{3,})[ \t]*$/.exec(line);
  if (!match) {
    return false;
  }
  return match[1][0] === char && match[1].length >= minLength;
}

function matchHeading(line) {
  const match = /^ {0,3}(#{1,6})(?:[ \t]+(.*))?$/.exec(line);
  if (!match) {
    return null;
  }
  const level = match[1].length;
  let content = match[2] === undefined ? '' : match[2];
  content = content.replace(/[ \t]+#+[ \t]*$/, '').trim();
  return { level, content };
}

function isHrLine(line) {
  return /^ {0,3}(?:(?:\*[ \t]*){3,}|(?:-[ \t]*){3,}|(?:_[ \t]*){3,})$/.test(line);
}

function isQuoteLine(line) {
  return /^ {0,3}>/.test(line);
}

function measureIndent(line) {
  let col = 0;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (ch === ' ') {
      col += 1;
    } else if (ch === '\t') {
      col += 4 - (col % 4);
    } else {
      break;
    }
  }
  return col;
}

function stripIndent(line, columns) {
  let col = 0;
  let i = 0;
  while (i < line.length && col < columns) {
    const ch = line[i];
    if (ch === ' ') {
      col += 1;
      i += 1;
    } else if (ch === '\t') {
      col += 4 - (col % 4);
      i += 1;
    } else {
      break;
    }
  }
  return line.slice(i);
}

function parseListMarker(line) {
  const match = /^([ \t]*)([-+*]|\d{1,9}[.)])(?:([ \t]+)(.*)|[ \t]*)$/.exec(line);
  if (!match) {
    return null;
  }
  const marker = match[2];
  const ordered = /\d/.test(marker);
  return {
    indent: measureIndent(line),
    ordered,
    startNumber: ordered ? parseInt(marker, 10) : 1,
    content: match[4] !== undefined ? match[4] : ''
  };
}

function splitTableRow(line) {
  let text = line.trim();
  if (text.startsWith('|')) {
    text = text.slice(1);
  }
  if (text.endsWith('|') && !text.endsWith('\\|')) {
    text = text.slice(0, -1);
  }
  const cells = [];
  let current = '';
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '\\' && i + 1 < text.length && text[i + 1] === '|') {
      current += '|';
      i += 1;
      continue;
    }
    if (ch === '|') {
      cells.push(current.trim());
      current = '';
      continue;
    }
    current += ch;
  }
  cells.push(current.trim());
  return cells;
}

function isTableSeparator(line) {
  if (!line || line.indexOf('|') === -1) {
    return null;
  }
  const cells = splitTableRow(line);
  if (cells.length === 0) {
    return null;
  }
  for (const cell of cells) {
    if (!/^:?-{1,}:?$/.test(cell)) {
      return null;
    }
  }
  return cells;
}

function isTableStart(lines, index) {
  if (index + 1 >= lines.length) {
    return false;
  }
  const headerLine = lines[index];
  if (!headerLine || headerLine.indexOf('|') === -1) {
    return false;
  }
  const separator = isTableSeparator(lines[index + 1]);
  if (!separator) {
    return false;
  }
  const headerCells = splitTableRow(headerLine);
  return headerCells.length === separator.length;
}

function startsBlock(lines, index) {
  const line = lines[index];
  if (matchFenceOpen(line) || matchHeading(line) || isHrLine(line) || isQuoteLine(line)) {
    return true;
  }
  if (parseListMarker(line)) {
    return true;
  }
  return isTableStart(lines, index);
}

function parseBlocks(lines, parent, doc) {
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (isBlankLine(line)) {
      i += 1;
      continue;
    }
    const fence = matchFenceOpen(line);
    if (fence) {
      i = parseFence(lines, i, fence, parent, doc);
      continue;
    }
    const heading = matchHeading(line);
    if (heading) {
      const el = makeEl(doc, `h${heading.level}`, `md-heading md-h${heading.level}`);
      appendInline(doc, el, heading.content);
      parent.appendChild(el);
      i += 1;
      continue;
    }
    if (isHrLine(line)) {
      parent.appendChild(makeEl(doc, 'hr', 'md-hr'));
      i += 1;
      continue;
    }
    if (isQuoteLine(line)) {
      i = parseQuote(lines, i, parent, doc);
      continue;
    }
    if (parseListMarker(line)) {
      i = parseList(lines, i, parent, doc);
      continue;
    }
    if (isTableStart(lines, i)) {
      i = parseTable(lines, i, parent, doc);
      continue;
    }
    i = parseParagraph(lines, i, parent, doc);
  }
}

function parseFence(lines, start, fence, parent, doc) {
  const codeLines = [];
  let i = start + 1;
  while (i < lines.length) {
    if (matchFenceClose(lines[i], fence.char, fence.length)) {
      i += 1;
      break;
    }
    codeLines.push(lines[i]);
    i += 1;
  }
  const codeText = codeLines.join('\n');
  const block = makeEl(doc, 'div', 'md-code-block');
  const head = makeEl(doc, 'div', 'md-code-head');
  const langEl = makeEl(doc, 'span', 'md-code-lang');
  langEl.textContent = fence.lang || '代码';
  head.appendChild(langEl);
  head.appendChild(createCopyButton(doc, codeText));
  block.appendChild(head);
  const pre = makeEl(doc, 'pre', 'md-pre');
  const code = makeEl(doc, 'code', 'md-code');
  code.textContent = codeText;
  pre.appendChild(code);
  block.appendChild(pre);
  parent.appendChild(block);
  return i;
}

function parseQuote(lines, start, parent, doc) {
  const inner = [];
  let i = start;
  while (i < lines.length) {
    const line = lines[i];
    if (!isQuoteLine(line)) {
      break;
    }
    const match = /^ {0,3}> ?(.*)$/.exec(line);
    inner.push(match ? match[1] : '');
    i += 1;
  }
  const quote = makeEl(doc, 'blockquote', 'md-blockquote');
  parseBlocks(inner, quote, doc);
  parent.appendChild(quote);
  return i;
}

function parseList(lines, start, parent, doc) {
  const first = parseListMarker(lines[start]);
  if (!first) {
    return start + 1;
  }
  const baseIndent = first.indent;
  const ordered = first.ordered;
  const listEl = doc.createElement(ordered ? 'ol' : 'ul');
  listEl.className = ordered ? 'md-list md-ol' : 'md-list md-ul';
  let lastItem = null;
  let i = start;
  while (i < lines.length) {
    const line = lines[i];
    if (isBlankLine(line)) {
      let j = i + 1;
      while (j < lines.length && isBlankLine(lines[j])) {
        j += 1;
      }
      if (j >= lines.length) {
        break;
      }
      const nextMarker = parseListMarker(lines[j]);
      if (
        nextMarker &&
        nextMarker.indent === baseIndent &&
        nextMarker.ordered === ordered
      ) {
        i = j;
        continue;
      }
      break;
    }
    const marker = parseListMarker(line);
    if (marker) {
      const indent = marker.indent;
      if (indent < baseIndent) {
        break;
      }
      if (indent === baseIndent) {
        if (marker.ordered !== ordered) {
          break;
        }
        if (
          listEl.childNodes.length === 0 &&
          ordered &&
          marker.startNumber !== 1
        ) {
          listEl.setAttribute('start', String(marker.startNumber));
        }
        const item = makeEl(doc, 'li', 'md-li');
        appendInline(doc, item, marker.content);
        listEl.appendChild(item);
        lastItem = item;
        i += 1;
        continue;
      }
      if (!lastItem) {
        break;
      }
      i = parseList(lines, i, lastItem, doc);
      continue;
    }
    const indent = measureIndent(line);
    if (lastItem && indent > baseIndent) {
      const trimmed = line.trim();
      if (trimmed.length > 0) {
        lastItem.appendChild(doc.createElement('br'));
        appendInline(doc, lastItem, trimmed);
      }
      i += 1;
      continue;
    }
    break;
  }
  parent.appendChild(listEl);
  return i;
}

function parseTable(lines, start, parent, doc) {
  const headerCells = splitTableRow(lines[start]);
  const separatorLine = lines[start + 1];
  const separatorCells = isTableSeparator(separatorLine) || [];
  const columnCount = headerCells.length;
  const alignments = [];
  for (let c = 0; c < columnCount; c += 1) {
    const cell = separatorCells[c] || '---';
    const left = cell.startsWith(':');
    const right = cell.endsWith(':');
    alignments.push(
      left && right ? 'center' : right ? 'right' : left ? 'left' : 'left'
    );
  }

  const wrapper = makeEl(doc, 'div', 'md-table-wrap');
  wrapper.setAttribute('tabindex', '0');
  wrapper.setAttribute('role', 'region');
  wrapper.setAttribute('aria-label', '表格（可左右滑动查看）');
  const table = makeEl(doc, 'table', 'md-table');
  const thead = doc.createElement('thead');
  const headRow = doc.createElement('tr');
  for (let c = 0; c < columnCount; c += 1) {
    const th = makeEl(doc, 'th', `md-th md-align-${alignments[c]}`);
    th.setAttribute('scope', 'col');
    appendInline(doc, th, headerCells[c] || '');
    headRow.appendChild(th);
  }
  thead.appendChild(headRow);
  table.appendChild(thead);

  const tbody = doc.createElement('tbody');
  let i = start + 2;
  while (i < lines.length) {
    const line = lines[i];
    if (isBlankLine(line) || line.indexOf('|') === -1) {
      break;
    }
    if (matchFenceOpen(line) || matchHeading(line)) {
      break;
    }
    const cells = splitTableRow(line);
    const row = doc.createElement('tr');
    for (let c = 0; c < columnCount; c += 1) {
      const td = makeEl(doc, 'td', `md-td md-align-${alignments[c]}`);
      appendInline(doc, td, cells[c] !== undefined ? cells[c] : '');
      row.appendChild(td);
    }
    tbody.appendChild(row);
    i += 1;
  }
  table.appendChild(tbody);
  wrapper.appendChild(table);
  parent.appendChild(wrapper);
  return i;
}

function parseParagraph(lines, start, parent, doc) {
  const parts = [];
  let i = start;
  while (i < lines.length) {
    const line = lines[i];
    if (isBlankLine(line)) {
      break;
    }
    if (i > start && startsBlock(lines, i)) {
      break;
    }
    parts.push(line.trim());
    i += 1;
  }
  const p = makeEl(doc, 'p', 'md-p');
  for (let k = 0; k < parts.length; k += 1) {
    if (k > 0) {
      p.appendChild(doc.createElement('br'));
    }
    appendInline(doc, p, parts[k]);
  }
  parent.appendChild(p);
  return i;
}

const ESCAPABLE = new Set([
  '\\', '`', '*', '_', '~', '[', ']', '(', ')', '#', '+', '-', '.', '!', '|', '>'
]);

function normalizeCodeSpan(raw) {
  let text = raw.replace(/\n/g, ' ');
  if (
    text.length >= 2 &&
    text.startsWith(' ') &&
    text.endsWith(' ') &&
    /[^ ]/.test(text)
  ) {
    text = text.slice(1, -1);
  }
  return text;
}

function findBacktickClose(text, from, length) {
  let j = from;
  while (j < text.length) {
    if (text[j] === '`') {
      let k = j;
      while (k < text.length && text[k] === '`') {
        k += 1;
      }
      if (k - j === length) {
        return j;
      }
      j = k;
      continue;
    }
    j += 1;
  }
  return -1;
}

function isWordChar(ch) {
  return Boolean(ch) && /[\p{L}\p{N}]/u.test(ch);
}

function findEmphasisClose(text, from, ch, length) {
  let j = from;
  while (j < text.length) {
    const current = text[j];
    if (current === '\\') {
      j += 2;
      continue;
    }
    if (current === '`') {
      let k = j;
      while (k < text.length && text[k] === '`') {
        k += 1;
      }
      const close = findBacktickClose(text, k, k - j);
      if (close !== -1) {
        j = close + (k - j);
        continue;
      }
      j = k;
      continue;
    }
    if (current === ch) {
      let run = 1;
      while (j + run < text.length && text[j + run] === ch) {
        run += 1;
      }
      // A single delimiter closes only against a single delimiter run so that
      // nested strong runs like "*a **b** c*" are not split prematurely.
      const runMatches = length === 1 ? run === 1 : run >= length;
      if (runMatches && j > from && !/\s/.test(text[j - 1])) {
        if (ch === '_') {
          const after = text[j + run] || '';
          if (isWordChar(after)) {
            j += run;
            continue;
          }
        }
        return j;
      }
      j += run;
      continue;
    }
    j += 1;
  }
  return -1;
}

function tryParseEmphasis(doc, text, start) {
  const ch = text[start];
  let run = 1;
  while (start + run < text.length && text[start + run] === ch) {
    run += 1;
  }
  if (ch === '~') {
    if (run !== 2) {
      return null;
    }
    const close = text.indexOf('~~', start + 2);
    if (close === -1) {
      return null;
    }
    const inner = text.slice(start + 2, close);
    if (inner.length === 0 || /\s/.test(inner[0]) || /\s/.test(inner[inner.length - 1])) {
      return null;
    }
    const node = makeEl(doc, 'del', 'md-del');
    appendInline(doc, node, inner);
    return { node, next: close + 2 };
  }
  if (run > 3) {
    return null;
  }
  const nextChar = text[start + run] || '';
  if (!nextChar || /\s/.test(nextChar)) {
    return null;
  }
  if (ch === '_' && start > 0 && isWordChar(text[start - 1])) {
    return null;
  }
  const close = findEmphasisClose(text, start + run, ch, run);
  if (close === -1) {
    return null;
  }
  const inner = text.slice(start + run, close);
  if (inner.length === 0 || /\s/.test(inner[inner.length - 1])) {
    return null;
  }
  let node;
  if (run === 3) {
    const strong = makeEl(doc, 'strong', 'md-strong');
    const em = makeEl(doc, 'em', 'md-em');
    appendInline(doc, em, inner);
    strong.appendChild(em);
    node = strong;
  } else if (run === 2) {
    node = makeEl(doc, 'strong', 'md-strong');
    appendInline(doc, node, inner);
  } else {
    node = makeEl(doc, 'em', 'md-em');
    appendInline(doc, node, inner);
  }
  return { node, next: close + run };
}

function appendInline(doc, parent, text) {
  let buffer = '';
  const flush = () => {
    if (buffer) {
      parent.appendChild(doc.createTextNode(buffer));
      buffer = '';
    }
  };
  let i = 0;
  while (i < text.length) {
    const ch = text[i];
    if (ch === '\\' && i + 1 < text.length && ESCAPABLE.has(text[i + 1])) {
      buffer += text[i + 1];
      i += 2;
      continue;
    }
    if (ch === '`') {
      let run = 1;
      while (i + run < text.length && text[i + run] === '`') {
        run += 1;
      }
      const close = findBacktickClose(text, i + run, run);
      if (close !== -1) {
        flush();
        const code = makeEl(doc, 'code', 'md-inline-code');
        code.textContent = normalizeCodeSpan(text.slice(i + run, close));
        parent.appendChild(code);
        i = close + run;
        continue;
      }
      buffer += '`'.repeat(run);
      i += run;
      continue;
    }
    if (ch === '*' || ch === '_' || ch === '~') {
      const parsed = tryParseEmphasis(doc, text, i);
      if (parsed) {
        flush();
        parent.appendChild(parsed.node);
        i = parsed.next;
        continue;
      }
      buffer += ch;
      i += 1;
      continue;
    }
    buffer += ch;
    i += 1;
  }
  flush();
}

function createCopyButton(doc, codeText) {
  const btn = doc.createElement('button');
  btn.setAttribute('type', 'button');
  btn.className = 'md-copy-btn';
  btn.textContent = '复制';
  btn.setAttribute('aria-label', '复制代码');
  btn.setAttribute('title', '复制代码');
  let resetTimer = null;

  function setFeedback(ok) {
    try {
      btn.textContent = ok ? '已复制' : '复制失败';
      btn.setAttribute(
        'aria-label',
        ok ? '已复制代码' : '复制失败，请长按代码手动复制'
      );
      btn.setAttribute('title', ok ? '已复制代码' : '复制失败，请长按代码手动复制');
      if (btn.classList && typeof btn.classList.toggle === 'function') {
        btn.classList.toggle('md-copied', ok);
        btn.classList.toggle('md-copy-failed', !ok);
      }
    } catch (_) {
      // Feedback UI errors must never break copying.
    }
    if (resetTimer !== null) {
      try {
        clearTimeout(resetTimer);
      } catch (_) {
        // Ignore timer cleanup failure.
      }
    }
    try {
      resetTimer = setTimeout(() => {
        resetTimer = null;
        try {
          btn.textContent = '复制';
          btn.setAttribute('aria-label', '复制代码');
          btn.setAttribute('title', '复制代码');
          if (btn.classList && typeof btn.classList.remove === 'function') {
            btn.classList.remove('md-copied');
            btn.classList.remove('md-copy-failed');
          }
        } catch (_) {
          // Ignore feedback reset failures.
        }
      }, 1800);
      if (resetTimer && typeof resetTimer.unref === 'function') {
        resetTimer.unref();
      }
    } catch (_) {
      resetTimer = null;
    }
  }

  btn.addEventListener('click', (event) => {
    if (event && typeof event.preventDefault === 'function') {
      event.preventDefault();
    }
    copyCodeText(doc, codeText, setFeedback);
  });
  return btn;
}

function legacyCopy(doc, text) {
  try {
    if (!doc || typeof doc.execCommand !== 'function') {
      return false;
    }
    const host = doc.body || doc.documentElement || null;
    if (!host || typeof host.appendChild !== 'function') {
      return false;
    }
    const area = doc.createElement('textarea');
    area.setAttribute('readonly', '');
    area.className = 'md-copy-proxy';
    area.value = text;
    if (area.style) {
      area.style.position = 'fixed';
      area.style.top = '-1000px';
      area.style.left = '-1000px';
      area.style.opacity = '0';
    }
    host.appendChild(area);
    try {
      if (typeof area.focus === 'function') {
        area.focus();
      }
      if (typeof area.select === 'function') {
        area.select();
      }
      if (typeof area.setSelectionRange === 'function') {
        try {
          area.setSelectionRange(0, text.length);
        } catch (_) {
          // Some WebViews reject selection ranges on offscreen textareas.
        }
      }
    } catch (_) {
      // Ignore focus/selection issues; execCommand may still succeed.
    }
    let ok = false;
    try {
      ok = Boolean(doc.execCommand('copy'));
    } catch (_) {
      ok = false;
    }
    try {
      if (area.parentNode && typeof area.parentNode.removeChild === 'function') {
        area.parentNode.removeChild(area);
      } else if (typeof area.remove === 'function') {
        area.remove();
      }
    } catch (_) {
      // Cleanup failure must not affect copy result.
    }
    return ok;
  } catch (_) {
    return false;
  }
}

function copyCodeText(doc, text, done) {
  let clipboardResult = null;
  try {
    if (
      typeof navigator !== 'undefined' &&
      navigator &&
      navigator.clipboard &&
      typeof navigator.clipboard.writeText === 'function'
    ) {
      clipboardResult = navigator.clipboard.writeText(text);
    }
  } catch (_) {
    clipboardResult = null;
  }
  if (clipboardResult && typeof clipboardResult.then === 'function') {
    let settled = false;
    clipboardResult.then(
      () => {
        if (!settled) {
          settled = true;
          done(true);
        }
      },
      () => {
        if (!settled) {
          settled = true;
          done(legacyCopy(doc, text));
        }
      }
    );
    return;
  }
  done(legacyCopy(doc, text));
}
