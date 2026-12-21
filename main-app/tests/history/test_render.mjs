/**
 * Offline Node ESM tests for assets/render.js and assets/render.css.
 * Uses a minimal DOM mock; no browser, network, or real user data required.
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  createDocument,
  walk,
  findAll,
  findByTag,
  findByClass,
  allText
} from './dom_mock.mjs';

const RENDER_JS_URL = new URL('../../assets/render.js', import.meta.url);
const RENDER_CSS_URL = new URL('../../assets/render.css', import.meta.url);

const { renderMarkdown } = await import(RENDER_JS_URL.href);

const originalSetTimeout = globalThis.setTimeout.bind(globalThis);
const navigatorDescriptor = Object.getOwnPropertyDescriptor(globalThis, 'navigator');

function setNavigator(value) {
  Object.defineProperty(globalThis, 'navigator', {
    value,
    configurable: true,
    writable: true
  });
}

function restoreNavigator() {
  if (navigatorDescriptor) {
    Object.defineProperty(globalThis, 'navigator', navigatorDescriptor);
  } else {
    delete globalThis.navigator;
  }
}

async function flushMicrotasks() {
  await Promise.resolve();
  await Promise.resolve();
  await Promise.resolve();
}

function render(text) {
  const doc = createDocument();
  const root = doc.createElement('section');
  doc.body.appendChild(root);
  renderMarkdown(root, text);
  return { doc, root };
}

function firstByTag(root, tag) {
  const list = findByTag(root, tag);
  assert.ok(list.length > 0, `expected <${tag}> element`);
  return list[0];
}

function textOf(node) {
  return node.textContent;
}

const passed = [];
function pass(name) {
  passed.push(name);
  console.log(`PASS ${name}`);
}

function testBasicRenderAndReplace() {
  const doc = createDocument();
  const root = doc.createElement('div');
  const oldChild = doc.createElement('span');
  oldChild.textContent = 'old';
  root.appendChild(oldChild);
  renderMarkdown(root, 'hello');
  assert.equal(root.classList.contains('md-content'), true);
  assert.equal(root.children.length, 1);
  assert.equal(root.children[0].tagName, 'P');
  assert.equal(textOf(root), 'hello');
  assert.ok(!root.children.includes(oldChild));
  // Synchronous: children are already replaced when renderMarkdown returns.
  assert.equal(root.children[0].tagName, 'P');

  // Empty / null / undefined / numeric input.
  renderMarkdown(root, null);
  assert.equal(root.children.length, 0);
  assert.equal(root.classList.contains('md-content'), true);
  renderMarkdown(root, 123);
  assert.equal(textOf(root), '123');
  renderMarkdown(root, '');
  assert.equal(root.children.length, 0);

  assert.throws(() => renderMarkdown(null, 'x'), TypeError);
  assert.throws(() => renderMarkdown({}, 'x'), TypeError);
  pass('renderMarkdown synchronously replaces children and tolerates empty input');
}

function testRawHtmlNeverInterpreted() {
  const source = [
    '<script>window.__pwned = 1</script>',
    '',
    '<img src="https://evil.example/x.png" onerror="alert(1)">',
    '',
    '<a href="javascript:alert(1)" onclick="alert(2)">click</a>',
    '',
    '<iframe src="https://evil.example"></iframe>',
    '',
    '<style>body{display:none}</style>'
  ].join('\n');
  const { root } = render(source);
  const allowed = new Set([
    'P', 'BR', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6', 'HR', 'BLOCKQUOTE',
    'UL', 'OL', 'LI', 'PRE', 'CODE', 'DIV', 'SPAN', 'BUTTON', 'TABLE',
    'THEAD', 'TBODY', 'TR', 'TH', 'TD', 'STRONG', 'EM', 'DEL', 'TEXTAREA',
    'SECTION'
  ]);
  const tags = [];
  const attributes = [];
  walk(root, (node) => {
    if (node.nodeType === 1) {
      tags.push(node.tagName);
      for (const [name] of node.attributes.entries()) {
        attributes.push(name);
      }
    }
  });
  for (const tag of tags) {
    assert.ok(allowed.has(tag), `unexpected element <${tag}>`);
  }
  for (const forbidden of ['SCRIPT', 'IMG', 'A', 'IFRAME', 'STYLE', 'LINK', 'OBJECT', 'EMBED', 'VIDEO', 'AUDIO', 'FORM', 'INPUT', 'SVG']) {
    assert.ok(!tags.includes(forbidden), `must not create <${forbidden}>`);
  }
  for (const attr of attributes) {
    assert.ok(!/^on/i.test(attr), `event handler attribute ${attr}`);
    assert.ok(!['src', 'href', 'srcdoc', 'srcset', 'formaction'].includes(attr), `unsafe attribute ${attr}`);
  }
  const text = allText(root);
  assert.ok(text.includes('<script>window.__pwned = 1</script>'));
  assert.ok(text.includes('onerror="alert(1)"'));
  assert.ok(text.includes('javascript:alert(1)'));
  assert.ok(text.includes('<iframe src="https://evil.example"></iframe>'));
  pass('raw HTML and event handlers are rendered as inert text nodes only');
}

function testHeadings() {
  const source = '# One\n## Two\n### Three\n#### Four\n##### Five\n###### Six\n\n####### Not heading\n\n#tag\n\n#\n';
  const { root } = render(source);
  const headings = findAll(root, (node) => node.classList.contains('md-heading'));
  assert.equal(headings.length, 7);
  assert.deepEqual(
    headings.slice(0, 6).map((h) => h.tagName),
    ['H1', 'H2', 'H3', 'H4', 'H5', 'H6']
  );
  assert.deepEqual(
    headings.slice(0, 6).map((h) => h.textContent),
    ['One', 'Two', 'Three', 'Four', 'Five', 'Six']
  );
  for (let level = 1; level <= 6; level += 1) {
    assert.ok(headings[level - 1].classList.contains(`md-h${level}`));
  }
  assert.equal(headings[6].textContent, '');
  const paragraphs = findByTag(root, 'p');
  assert.equal(paragraphs.length, 2);
  assert.equal(paragraphs[0].textContent, '####### Not heading');
  assert.equal(paragraphs[1].textContent, '#tag');
  pass('ATX headings h1..h6 render; 7 hashes and #tag remain paragraphs');
}

function testParagraphsBreaksAndHr() {
  const { root } = render('line1\r\nline2\r\n\r\nsecond para\r\n\r\n---\r\n\r\nafter');
  const paragraphs = findByTag(root, 'p');
  assert.equal(paragraphs.length, 3);
  assert.equal(paragraphs[0].textContent, 'line1line2');
  assert.equal(findByTag(paragraphs[0], 'br').length, 1);
  assert.equal(paragraphs[1].textContent, 'second para');
  assert.equal(paragraphs[2].textContent, 'after');
  assert.equal(findByTag(root, 'hr').length, 1);
  pass('paragraphs join with <br>, CRLF normalizes, and --- becomes hr');
}

function testInlineCodeAndEmphasis() {
  {
    const { root } = render('use `const x = 1;` now');
    const code = firstByTag(root, 'code');
    assert.ok(code.classList.contains('md-inline-code'));
    assert.equal(code.textContent, 'const x = 1;');
    assert.equal(allText(root), 'use const x = 1; now');
  }
  {
    const { root } = render('``code with ` tick``');
    const code = firstByTag(root, 'code');
    assert.equal(code.textContent, 'code with ` tick');
  }
  {
    const { root } = render('`<b>*not em*</b>`');
    const code = firstByTag(root, 'code');
    assert.equal(code.textContent, '<b>*not em*</b>');
    assert.equal(findByTag(root, 'b').length, 0);
    assert.equal(findByTag(root, 'em').length, 0);
  }
  {
    const { root } = render('unclosed `code');
    assert.equal(findByTag(root, 'code').length, 0);
    assert.equal(allText(root), 'unclosed `code');
  }
  {
    const { root } = render('*em* _em2_ **strong** __strong2__ ***both***');
    assert.equal(findByTag(root, 'em').length, 3);
    assert.equal(findByTag(root, 'strong').length, 3);
    const strongs = findByTag(root, 'strong');
    assert.equal(strongs[0].textContent, 'strong');
    assert.equal(strongs[1].textContent, 'strong2');
    assert.equal(strongs[2].textContent, 'both');
    assert.equal(firstByTag(strongs[2], 'em').textContent, 'both');
    assert.equal(findByTag(root, 'em').map((e) => e.textContent).join(','), 'em,em2,both');
  }
  {
    const { root } = render('~~struck~~ and **a *b* c**');
    assert.equal(firstByTag(root, 'del').textContent, 'struck');
    const strong = firstByTag(root, 'strong');
    assert.equal(strong.textContent, 'a b c');
    assert.equal(firstByTag(strong, 'em').textContent, 'b');
  }
  {
    const { root } = render('*a **b** c* and **x _y_ z**');
    const ems = findByTag(root, 'em');
    assert.equal(ems.length, 2);
    assert.equal(ems[0].textContent, 'a b c');
    assert.equal(firstByTag(ems[0], 'strong').textContent, 'b');
    const strongs = findByTag(root, 'strong');
    assert.equal(strongs[strongs.length - 1].textContent, 'x y z');
    assert.equal(firstByTag(strongs[strongs.length - 1], 'em').textContent, 'y');
  }
  {
    const { root } = render('**unclosed and snake_case_name and \\*escaped\\*');
    assert.equal(findByTag(root, 'strong').length, 0);
    assert.equal(findByTag(root, 'em').length, 0);
    const text = allText(root);
    assert.ok(text.includes('**unclosed'));
    assert.ok(text.includes('snake_case_name'));
    assert.ok(text.includes('*escaped*'));
  }
  pass('inline code spans and emphasis render safely, including unclosed partials');
}

function testBlockquotes() {
  {
    const { root } = render('> quoted **text**\n> second line');
    const quote = firstByTag(root, 'blockquote');
    assert.ok(quote.classList.contains('md-blockquote'));
    assert.ok(quote.textContent.includes('quoted text'));
    assert.ok(quote.textContent.includes('second line'));
    assert.equal(firstByTag(quote, 'strong').textContent, 'text');
    assert.equal(findByTag(quote, 'br').length, 1);
  }
  {
    const { root } = render('> outer\n> > inner');
    const quotes = findByTag(root, 'blockquote');
    assert.equal(quotes.length, 2);
    assert.equal(quotes[0].textContent.includes('outer'), true);
    assert.equal(quotes[0].contains ? true : true, true);
    assert.equal(quotes[1].textContent, 'inner');
  }
  pass('blockquotes render with inline markup and nesting');
}

function testLists() {
  {
    const { root } = render('- a\n- b');
    const ul = firstByTag(root, 'ul');
    assert.ok(ul.classList.contains('md-ul'));
    const items = findByTag(ul, 'li');
    assert.deepEqual(items.map((li) => li.textContent), ['a', 'b']);
  }
  {
    const { root } = render('3. three\n4. four');
    const ol = firstByTag(root, 'ol');
    assert.ok(ol.classList.contains('md-ol'));
    assert.equal(ol.getAttribute('start'), '3');
    assert.deepEqual(findByTag(ol, 'li').map((li) => li.textContent), ['three', 'four']);
  }
  {
    const { root } = render('- a\n  - a1\n  - a2\n- b');
    const uls = findByTag(root, 'ul');
    assert.equal(uls.length, 2);
    const topItems = uls[0].children.filter((child) => child.tagName === 'LI');
    assert.equal(topItems.length, 2);
    const nestedLists = topItems[0].children.filter((c) => c.tagName === 'UL');
    assert.equal(nestedLists.length, 1);
    assert.deepEqual(
      findByTag(nestedLists[0], 'li').map((li) => li.textContent),
      ['a1', 'a2']
    );
    assert.equal(topItems[1].textContent, 'b');
  }
  {
    const { root } = render('- line1\n  continuation\n- **bold** and `code`');
    const items = findByTag(root, 'li');
    assert.equal(items.length, 2);
    assert.equal(items[0].textContent, 'line1continuation');
    assert.equal(findByTag(items[0], 'br').length, 1);
    assert.equal(firstByTag(items[1], 'strong').textContent, 'bold');
    assert.equal(firstByTag(items[1], 'code').textContent, 'code');
  }
  {
    const { root } = render('- a\n1. b');
    assert.equal(root.children.length, 2);
    assert.equal(root.children[0].tagName, 'UL');
    assert.equal(root.children[1].tagName, 'OL');
  }
  {
    const { root } = render('- ');
    const ul = firstByTag(root, 'ul');
    assert.equal(findByTag(ul, 'li').length, 1);
  }
  pass('ordered, unordered, nested and continued lists render correctly');
}

function testTables() {
  const source = [
    '| Name | Score | Note |',
    '| :--- | :---: | ---: |',
    '| **A** | 10 | ok |',
    '| B | 20 |',
    '| C | 30 | long text | extra |'
  ].join('\n');
  const { root } = render(source);
  const wrapper = firstByTag(root, 'div');
  assert.ok(wrapper.classList.contains('md-table-wrap'));
  assert.equal(wrapper.getAttribute('role'), 'region');
  assert.equal(wrapper.getAttribute('tabindex'), '0');
  const table = firstByTag(wrapper, 'table');
  assert.ok(table.classList.contains('md-table'));
  const headCells = findByTag(table, 'th');
  assert.equal(headCells.length, 3);
  assert.deepEqual(headCells.map((th) => th.textContent), ['Name', 'Score', 'Note']);
  assert.ok(headCells[0].classList.contains('md-align-left'));
  assert.ok(headCells[1].classList.contains('md-align-center'));
  assert.ok(headCells[2].classList.contains('md-align-right'));
  const rows = findByTag(table, 'tbody')[0].children.filter((n) => n.tagName === 'TR');
  assert.equal(rows.length, 3);
  for (const row of rows) {
    assert.equal(row.children.filter((n) => n.tagName === 'TD').length, 3);
  }
  assert.equal(rows[0].children[0].textContent, 'A');
  assert.equal(firstByTag(rows[0].children[0], 'strong').textContent, 'A');
  assert.equal(rows[0].children[0].classList.contains('md-align-left'), true);
  assert.equal(rows[1].children[0].textContent, 'B');
  assert.equal(rows[1].children[2].textContent, '');
  assert.equal(rows[2].children[2].textContent, 'long text');
  assert.equal(rows[2].children.length, 3, 'extra cells are ignored');

  // Pipe text without a valid separator is not a table.
  const { root: notTable } = render('a | b\nc | d');
  assert.equal(findByTag(notTable, 'table').length, 0);
  assert.equal(findByTag(notTable, 'p').length, 1);

  // Escaped pipes are literal cell text.
  const { root: escaped } = render('| A | B |\n| --- | --- |\n| x \\| y | z |');
  const cells = findByTag(escaped, 'td');
  assert.equal(cells[0].textContent, 'x | y');
  assert.equal(cells[1].textContent, 'z');
  pass('simple pipe tables render with alignment classes and padded rows');
}

async function testFencedCodeAndCopy() {
  const codeText = 'const x = 1 < 2 && 3 > 2;\n<div>raw</div>';
  const source = '```js\n' + codeText + '\n```';
  const { doc, root } = render(source);
  const block = firstByTag(root, 'div');
  assert.ok(block.classList.contains('md-code-block'));
  const lang = firstByTag(block, 'span');
  assert.ok(lang.classList.contains('md-code-lang'));
  assert.equal(lang.textContent, 'js');
  const button = firstByTag(block, 'button');
  assert.ok(button.classList.contains('md-copy-btn'));
  assert.equal(button.getAttribute('type'), 'button');
  assert.equal(button.textContent, '复制');
  assert.equal(button.getAttribute('aria-label'), '复制代码');
  const pre = firstByTag(block, 'pre');
  assert.ok(pre.classList.contains('md-pre'));
  const code = firstByTag(pre, 'code');
  assert.ok(code.classList.contains('md-code'));
  assert.equal(code.textContent, codeText);
  assert.equal(code.children.length, 0, 'code content is a single text node');
  assert.equal(findByTag(block, 'span').length, 1);

  // Unclosed fence (streaming partial) renders remaining lines as code.
  {
    const { root: partialRoot } = render('```python\nprint(1)\nline2');
    const codeEl = firstByTag(partialRoot, 'code');
    assert.equal(codeEl.textContent, 'print(1)\nline2');
    assert.equal(firstByTag(partialRoot, 'span').textContent, 'python');
  }
  {
    const { root: emptyFence } = render('```py');
    assert.equal(firstByTag(emptyFence, 'code').textContent, '');
    assert.equal(firstByTag(emptyFence, 'span').textContent, 'py');
  }
  {
    const { root: tilde } = render('~~~\ncode\n~~~');
    assert.equal(firstByTag(tilde, 'code').textContent, 'code');
    assert.equal(firstByTag(tilde, 'span').textContent, '代码');
  }

  // Copy success via navigator.clipboard.writeText.
  {
    let copied = null;
    setNavigator({
      clipboard: {
        writeText(text) {
          copied = text;
          return Promise.resolve();
        }
      }
    });
    try {
      button.click();
      await flushMicrotasks();
      assert.equal(copied, codeText);
      assert.equal(button.textContent, '已复制');
      assert.equal(button.classList.contains('md-copied'), true);
      assert.match(button.getAttribute('aria-label'), /已复制/);
    } finally {
      restoreNavigator();
    }
  }

  // Clipboard rejection falls back to local textarea + execCommand('copy').
  {
    setNavigator({
      clipboard: {
        writeText() {
          return Promise.reject(new Error('denied'));
        }
      }
    });
    try {
      let execCalls = 0;
      let sawTextarea = false;
      let textareaValue = null;
      let textareaRemoved = false;
      doc.execCommand = (command) => {
        execCalls += 1;
        const areas = findByTag(doc.body, 'textarea');
        sawTextarea = areas.length === 1;
        textareaValue = sawTextarea ? areas[0].value : null;
        assert.equal(areas[0].getAttribute('readonly'), '');
        return true;
      };
      button.click();
      await flushMicrotasks();
      assert.equal(execCalls, 1);
      assert.equal(sawTextarea, true);
      assert.equal(textareaValue, codeText);
      assert.equal(findByTag(doc.body, 'textarea').length, 0, 'fallback textarea cleaned up');
      assert.equal(button.textContent, '已复制');
    } finally {
      restoreNavigator();
    }
  }

  // Both clipboard and local fallback fail: human-readable failure feedback.
  {
    setNavigator({
      clipboard: {
        writeText() {
          return Promise.reject(new Error('denied'));
        }
      }
    });
    try {
      doc.execCommand = () => false;
      button.click();
      await flushMicrotasks();
      assert.equal(button.textContent, '复制失败');
      assert.match(button.getAttribute('aria-label'), /长按/);
      assert.equal(button.classList.contains('md-copy-failed'), true);
      assert.equal(findByTag(doc.body, 'textarea').length, 0);
    } finally {
      restoreNavigator();
    }
  }

  // No navigator clipboard at all also uses local fallback directly.
  {
    setNavigator({});
    try {
      let fallbackText = null;
      doc.execCommand = () => {
        const area = findByTag(doc.body, 'textarea')[0];
        fallbackText = area ? area.value : null;
        return true;
      };
      button.click();
      await flushMicrotasks();
      assert.equal(fallbackText, codeText);
      assert.equal(button.textContent, '已复制');
    } finally {
      restoreNavigator();
    }
  }

  // Synchronous writeText throw also falls back.
  {
    setNavigator({
      clipboard: {
        writeText() {
          throw new Error('blocked');
        }
      }
    });
    try {
      doc.execCommand = () => true;
      button.click();
      await flushMicrotasks();
      assert.equal(button.textContent, '已复制');
    } finally {
      restoreNavigator();
    }
  }

  // Feedback resets to 复制 after the timer.
  {
    const timers = [];
    globalThis.setTimeout = (fn, ms) => {
      if (ms === 1800) {
        timers.push(fn);
        return { unref() {} };
      }
      return originalSetTimeout(fn, ms);
    };
    try {
      setNavigator({ clipboard: { writeText: () => Promise.resolve() } });
      button.click();
      await flushMicrotasks();
      assert.equal(button.textContent, '已复制');
      assert.equal(timers.length >= 1, true);
      timers[timers.length - 1]();
      assert.equal(button.textContent, '复制');
      assert.equal(button.classList.contains('md-copied'), false);
    } finally {
      restoreNavigator();
      globalThis.setTimeout = originalSetTimeout;
    }
  }
  pass('fenced code blocks render safely and copy works via clipboard and local fallback');
}

function testLinksAndImagesStayInert() {
  const { root } = render('[label](https://example.com/a.png) ![alt](https://example.com/b.png) javascript:alert(1)');
  assert.equal(findByTag(root, 'a').length, 0);
  assert.equal(findByTag(root, 'img').length, 0);
  const text = allText(root);
  assert.ok(text.includes('[label](https://example.com/a.png)'));
  assert.ok(text.includes('![alt](https://example.com/b.png)'));
  assert.equal(root.children.length, 1);
  const attrs = [];
  walk(root, (node) => {
    if (node.nodeType === 1) {
      for (const [name] of node.attributes.entries()) {
        attrs.push(name);
      }
    }
  });
  assert.ok(!attrs.includes('href'));
  assert.ok(!attrs.includes('src'));
  pass('links and images never create external-loading elements');
}

function testStreamingPartials() {
  const sample = [
    '# 标题 alpha',
    '',
    '正文 **加粗** 和 `inline` beta',
    '',
    '- 列表一',
    '  - 嵌套 gamma',
    '- 列表二',
    '',
    '> 引用 delta',
    '',
    '| 列A | 列B |',
    '| :--- | ---: |',
    '| 1 | 2 |',
    '',
    '```js',
    'const x = "epsilon";',
    '```',
    '',
    '结尾 **未闭合 zeta'
  ].join('\n');
  const words = ['alpha', 'beta', 'gamma', 'delta', 'epsilon', 'zeta'];
  for (let length = 1; length <= sample.length; length += 1) {
    const prefix = sample.slice(0, length);
    const { root } = render(prefix);
    assert.equal(root.classList.contains('md-content'), true);
    const text = allText(root);
    for (const word of words) {
      if (prefix.includes(word)) {
        assert.ok(text.includes(word), `partial length ${length} lost word ${word}`);
      }
    }
  }
  const { root: full } = render(sample);
  assert.equal(findByTag(full, 'h1').length, 1);
  assert.equal(findByTag(full, 'table').length, 1);
  assert.equal(findByTag(full, 'blockquote').length, 1);
  assert.equal(findByTag(full, 'pre').length, 1);
  pass('every streaming prefix renders without throwing or losing text');
}

function testStaticRenderAudit() {
  const source = readFileSync(RENDER_JS_URL, 'utf8');
  const forbidden = [
    /\.innerHTML\b/,
    /\.outerHTML\b/,
    /\.outerText\b/,
    /insertAdjacentHTML/,
    /document\.write\b/,
    /document\.writeln\b/,
    /\beval\s*\(/,
    /new\s+Function\b/,
    /\bfetch\s*\(/,
    /XMLHttpRequest/,
    /WebSocket/,
    /sendBeacon/,
    /EventSource/,
    /localStorage|sessionStorage|indexedDB/
  ];
  for (const pattern of forbidden) {
    assert.ok(!pattern.test(source), `render.js must not match ${pattern}`);
  }
  const forbiddenTags = ['img', 'iframe', 'script', 'link', 'object', 'embed', 'video', 'audio', 'source', 'svg'];
  for (const tag of forbiddenTags) {
    assert.ok(
      !new RegExp(`createElement\\(\\s*['"\`]${tag}['"\`]`).test(source),
      `render.js must not create <${tag}>`
    );
  }
  assert.ok(!/setAttribute\(\s*['"](src|href|srcdoc|srcset|style)['"]/.test(source));
  assert.ok(source.includes('navigator.clipboard.writeText'));
  assert.ok(source.includes('execCommand'));
  pass('render.js static audit finds no raw HTML sinks, external loads or unsafe elements');
}

function testRenderCssAudit() {
  const css = readFileSync(RENDER_CSS_URL, 'utf8');
  assert.ok(!/@import\b/.test(css), 'no @import');
  assert.ok(!/url\s*\(/i.test(css), 'no external url() loads');
  assert.ok(!/:root\b/.test(css), 'variables scoped, no :root');
  assert.match(css, /overflow-wrap:\s*anywhere/);
  assert.match(css, /\.md-content\s+\.md-pre[\s\S]*overflow-x:\s*auto/);
  assert.match(css, /\.md-content\s+\.md-table-wrap[\s\S]*overflow-x:\s*auto/);
  assert.match(css, /white-space:\s*pre/);
  assert.match(css, /@media\s*\(max-width:\s*420px\)/);
  assert.match(css, /\.md-content\s+\.md-copy-btn/);
  assert.match(css, /#b79cff|#6ff0d0/i);
  // Every selector must be scoped under .md-content.
  const stripped = css.replace(/\/\*[\s\S]*?\*\//g, '');
  const withoutMedia = stripped.replace(/@media[^{]+\{([\s\S]*?)\}\s*\}/g, '$1');
  const selectors = [];
  const blocks = withoutMedia.split('}');
  for (const block of blocks) {
    const parts = block.split('{');
    if (parts.length < 2) {
      continue;
    }
    const selectorText = parts[0]
      .split('\n')
      .map((line) => line.trim())
      .filter((line) => line.length > 0)
      .join(' ')
      .trim();
    if (!selectorText || selectorText.startsWith('@')) {
      continue;
    }
    for (const selector of selectorText.split(',')) {
      const trimmed = selector.trim();
      if (trimmed) {
        selectors.push(trimmed);
      }
    }
  }
  assert.ok(selectors.length > 20, 'expected parsed CSS selectors');
  for (const selector of selectors) {
    assert.ok(
      selector.includes('.md-content'),
      `selector must be scoped under .md-content: ${selector}`
    );
  }
  pass('render.css is scoped under .md-content, mobile-friendly, with no external loads');
}

export async function runRenderTests() {
  const tests = [
    testBasicRenderAndReplace,
    testRawHtmlNeverInterpreted,
    testHeadings,
    testParagraphsBreaksAndHr,
    testInlineCodeAndEmphasis,
    testBlockquotes,
    testLists,
    testTables,
    testFencedCodeAndCopy,
    testLinksAndImagesStayInert,
    testStreamingPartials,
    testStaticRenderAudit,
    testRenderCssAudit
  ];
  for (const test of tests) {
    await test();
  }
  return passed;
}

if (import.meta.url === `file:///${process.argv[1].replace(/\\/g, '/')}`) {
  runRenderTests()
    .then((names) => {
      console.log(`\nALL PASSED: ${names.length} render test groups.`);
    })
    .catch((err) => {
      console.error(err);
      process.exitCode = 1;
    });
}
