"""
Offline real-browser verification for assets/render.js, assets/render.css and
assets/history.js using local Python Playwright + installed Chrome.

- Serves main-app/ on 127.0.0.1 with an ephemeral port (no external network).
- Exercises real DOM parsing/rendering, CSS layout at 320 and 390 widths,
  clipboard + local fallback copy feedback, streaming prefixes, and the history
  adapter with a mocked window.MiuinHost (no device, no credentials, no API).
- Synthetic content only; no screenshots of private data.

Run:
  python tests/history/browser_test.py
"""

from __future__ import annotations

import functools
import http.server
import os
import sys
import threading
from pathlib import Path

from playwright.sync_api import sync_playwright

APP_DIR = Path(__file__).resolve().parents[2]


class QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, format, *args):  # noqa: A002
        pass

    def end_headers(self):
        self.send_header("Cache-Control", "no-store")
        super().end_headers()


def find_chrome() -> str | None:
    env = os.environ.get("MIUIN_CHROME_PATH")
    candidates = []
    if env:
        candidates.append(env)
    candidates.extend(
        [
            r"C:\Program Files\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
        ]
    )
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return candidate
    return None


def start_server():
    handler = functools.partial(QuietHandler, directory=str(APP_DIR))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


SAMPLES = {
    "xss": "\n\n".join(
        [
            '<script>window.__pwned = 1</script>',
            '<img src="https://evil.example/x.png" onerror="window.__pwned = 2">',
            '<a href="javascript:window.__pwned=3" onclick="window.__pwned=4">click</a>',
            '<iframe src="https://evil.example/frame"></iframe>',
            '<style>body{display:none}</style>',
            "![alt](https://evil.example/b.png) [label](https://evil.example/a.png)",
        ]
    ),
    "layout": "\n\n".join(
        [
            "# 标题 Mint",
            "正文 **加粗** 与 `inline_code` 以及一段很长很长的连续文本 "
            + ("A" * 180),
            "- 列表一\n- 列表二",
            "> 引用文本",
            "```js\nconst veryLongLine = '" + ("x" * 160) + "';\n```",
            "| 列一 | 列二 | 列三 | 列四 | 列五 | 列六 |\n"
            "| :--- | :---: | ---: | --- | --- | --- |\n"
            "| 数据一 | 数据二 | 数据三 | 数据四 | 数据五 | 数据六 |\n"
            "| 更多一 | 更多二 | 更多三 | 更多四 | 更多五 | 更多六 |",
        ]
    ),
    "stream": "\n".join(
        [
            "# 标题 alpha",
            "",
            "正文 **加粗** 和 `inline` beta",
            "",
            "- 列表一",
            "  - 嵌套 gamma",
            "- 列表二",
            "",
            "> 引用 delta",
            "",
            "| 列A | 列B |",
            "| :--- | ---: |",
            "| 1 | 2 |",
            "",
            "```js",
            'const x = "epsilon";',
            "```",
            "",
            "结尾 **未闭合 zeta",
        ]
    ),
}


def main() -> int:
    passed = []

    def ok(name: str) -> None:
        passed.append(name)
        print(f"PASS {name}")

    server = start_server()
    base_url = f"http://127.0.0.1:{server.server_address[1]}/"
    chrome = find_chrome()
    try:
        with sync_playwright() as p:
            launch_kwargs = {"headless": True}
            if chrome:
                launch_kwargs["executable_path"] = chrome
            browser = p.chromium.launch(**launch_kwargs)
            page = browser.new_page(viewport={"width": 390, "height": 844})
            requests: list[str] = []
            page_errors: list[str] = []
            console_errors: list[str] = []
            page.on("request", lambda req: requests.append(req.url))
            page.on("pageerror", lambda err: page_errors.append(str(err)))

            def on_console(msg):
                if msg.type == "error":
                    console_errors.append(msg.text)

            page.on("console", on_console)
            page.goto(base_url + "tests/history/browser_harness.html")
            page.wait_for_function("window.__ready === true")

            # 1) Real DOM structure + raw HTML inertness.
            result = page.evaluate(
                """(source) => {
                  const root = document.getElementById('stage');
                  root.textContent = '';
                  window.__renderMarkdown(root, source);
                  const tags = Array.from(root.querySelectorAll('*')).map((el) => el.tagName.toLowerCase());
                  const forbidden = ['script','img','iframe','link','a','object','embed','video','audio','style','form','input','svg'];
                  const attrs = [];
                  for (const el of root.querySelectorAll('*')) {
                    for (const attr of Array.from(el.attributes)) attrs.push(attr.name);
                  }
                  return {
                    tags,
                    forbiddenFound: tags.filter((t) => forbidden.includes(t)),
                    text: root.textContent,
                    attrs,
                    pwned: window.__pwned === undefined ? null : window.__pwned,
                    hasMdContent: root.classList.contains('md-content'),
                  };
                }""",
                SAMPLES["xss"],
            )
            assert result["hasMdContent"] is True
            assert result["forbiddenFound"] == [], result["forbiddenFound"]
            assert result["pwned"] is None
            for attr in result["attrs"]:
                assert not attr.lower().startswith("on"), attr
                assert attr not in ("src", "href", "srcdoc", "srcset"), attr
            assert "<script>window.__pwned = 1</script>" in result["text"]
            assert "onerror=" in result["text"]
            ok("browser raw HTML/links/images render as inert text with no elements/loads")

            # 2) Structure: headings, lists, blockquote, table, code block, copy button.
            structure = page.evaluate(
                """(source) => {
                  const root = document.getElementById('stage');
                  root.textContent = '';
                  window.__renderMarkdown(root, source);
                  const q = (sel) => root.querySelector(sel) !== null;
                  return {
                    h1: q('h1.md-heading.md-h1'),
                    ul: q('ul.md-list.md-ul'),
                    li: root.querySelectorAll('li.md-li').length,
                    quote: q('blockquote.md-blockquote'),
                    tableWrap: q('div.md-table-wrap'),
                    th: root.querySelectorAll('th.md-th').length,
                    td: root.querySelectorAll('td.md-td').length,
                    codeBlock: q('div.md-code-block'),
                    copyBtn: q('button.md-copy-btn'),
                    inlineCode: q('code.md-inline-code'),
                    strong: q('strong.md-strong'),
                  };
                }""",
                SAMPLES["layout"],
            )
            assert structure == {
                "h1": True,
                "ul": True,
                "li": 2,
                "quote": True,
                "tableWrap": True,
                "th": 6,
                "td": 12,
                "codeBlock": True,
                "copyBtn": True,
                "inlineCode": True,
                "strong": True,
            }, structure
            ok("browser renders headings, lists, quotes, tables, code and copy button")

            # 3) CSS layout + palette at mobile widths 320 and 390.
            for width in (390, 320):
                page.set_viewport_size({"width": width, "height": 760})
                metrics = page.evaluate(
                    """(source) => {
                      const root = document.getElementById('stage');
                      root.textContent = '';
                      window.__renderMarkdown(root, source);
                      const cs = (el) => getComputedStyle(el);
                      const h1 = root.querySelector('h1');
                      const codeBlock = root.querySelector('.md-code-block');
                      const pre = root.querySelector('.md-pre');
                      const wrap = root.querySelector('.md-table-wrap');
                      const btn = root.querySelector('.md-copy-btn');
                      const p = root.querySelector('.md-p');
                      const card = root.querySelector('.md-code-block');
                      const rect = (el) => el.getBoundingClientRect();
                      return {
                        docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                        rootOverflow: root.scrollWidth - root.clientWidth,
                        pOverflow: p.scrollWidth - p.clientWidth,
                        h1Color: cs(h1).color,
                        codeBg: cs(card).backgroundColor,
                        rootColor: cs(root).color,
                        preOverflowX: cs(pre).overflowX,
                        wrapOverflowX: cs(wrap).overflowX,
                        preScrollable: pre.scrollWidth > pre.clientWidth,
                        wrapScrollable: wrap.scrollWidth > wrap.clientWidth,
                        preWhiteSpace: cs(pre).whiteSpace,
                        pWrap: cs(p).overflowWrap,
                        copyMinHeight: parseFloat(cs(btn).minHeight) || rect(btn).height,
                        copyHeight: rect(btn).height,
                        wrapRight: rect(wrap).right,
                        codeRight: rect(codeBlock).right,
                        innerWidth: window.innerWidth,
                        wrapWidth: rect(wrap).width,
                        codeWidth: rect(card).width,
                      };
                    }""",
                    SAMPLES["layout"],
                )
                assert metrics["docOverflow"] <= 1, metrics
                assert metrics["rootOverflow"] <= 1, metrics
                assert metrics["pOverflow"] <= 1, metrics
                assert metrics["h1Color"] == "rgb(111, 240, 208)", metrics
                assert metrics["codeBg"] == "rgb(15, 10, 30)", metrics
                assert metrics["rootColor"] == "rgb(239, 233, 255)", metrics
                assert metrics["preOverflowX"] == "auto", metrics
                assert metrics["wrapOverflowX"] == "auto", metrics
                assert metrics["preScrollable"] is True, metrics
                assert metrics["wrapScrollable"] is True, metrics
                assert metrics["preWhiteSpace"] == "pre", metrics
                assert metrics["pWrap"] == "anywhere", metrics
                assert metrics["copyMinHeight"] >= 38, metrics
                assert metrics["wrapRight"] <= metrics["innerWidth"] + 1, metrics
                assert metrics["codeRight"] <= metrics["innerWidth"] + 1, metrics
                ok(f"browser CSS wraps text and scrolls code/table inside width {width}")

            # 4) Copy button: clipboard API, local fallback, failure feedback.
            copy_states = page.evaluate(
                """async () => {
                  const sink = document.getElementById('sink');
                  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
                  const mountCode = () => {
                    sink.textContent = '';
                    window.__renderMarkdown(sink, '```js\\nconst copy = "<b>1</b>";\\n```');
                    const btn = sink.querySelector('.md-copy-btn');
                    const code = sink.querySelector('code.md-code').textContent;
                    return { btn, code };
                  };

                  const out = {};

                  // clipboard.writeText success
                  {
                    const { btn, code } = mountCode();
                    let copied = null;
                    Object.defineProperty(navigator, 'clipboard', {
                      value: { writeText(t) { copied = t; return Promise.resolve(); } },
                      configurable: true,
                    });
                    btn.click();
                    await sleep(30);
                    out.clipboardOk = {
                      copied,
                      code,
                      buttonText: btn.textContent,
                      copiedClass: btn.classList.contains('md-copied'),
                      aria: btn.getAttribute('aria-label'),
                    };
                  }

                  // clipboard rejection -> local textarea + execCommand fallback
                  {
                    const { btn, code } = mountCode();
                    Object.defineProperty(navigator, 'clipboard', {
                      value: { writeText() { return Promise.reject(new Error('denied')); } },
                      configurable: true,
                    });
                    let execCommandArg = null;
                    let areaValue = null;
                    let areaReadonly = null;
                    let areaCountDuring = 0;
                    const originalExec = document.execCommand;
                    document.execCommand = function (cmd) {
                      execCommandArg = cmd;
                      const area = document.querySelector('textarea');
                      areaValue = area ? area.value : null;
                      areaReadonly = area ? area.hasAttribute('readonly') : null;
                      areaCountDuring = document.querySelectorAll('textarea').length;
                      return true;
                    };
                    btn.click();
                    await sleep(30);
                    document.execCommand = originalExec;
                    out.fallback = {
                      execCommandArg,
                      areaValue,
                      areaReadonly,
                      areaCountDuring,
                      areaCountAfter: document.querySelectorAll('textarea').length,
                      code,
                      buttonText: btn.textContent,
                    };
                  }

                  // both clipboard and fallback fail
                  {
                    const { btn } = mountCode();
                    Object.defineProperty(navigator, 'clipboard', {
                      value: { writeText() { return Promise.reject(new Error('denied')); } },
                      configurable: true,
                    });
                    const originalExec = document.execCommand;
                    document.execCommand = () => false;
                    btn.click();
                    await sleep(30);
                    document.execCommand = originalExec;
                    out.failed = {
                      buttonText: btn.textContent,
                      aria: btn.getAttribute('aria-label'),
                      failedClass: btn.classList.contains('md-copy-failed'),
                      areaCountAfter: document.querySelectorAll('textarea').length,
                    };
                  }

                  // no clipboard API -> local fallback directly
                  {
                    const { btn, code } = mountCode();
                    Object.defineProperty(navigator, 'clipboard', {
                      value: undefined,
                      configurable: true,
                    });
                    let areaValue = null;
                    const originalExec = document.execCommand;
                    document.execCommand = function () {
                      const area = document.querySelector('textarea');
                      areaValue = area ? area.value : null;
                      return true;
                    };
                    btn.click();
                    await sleep(30);
                    document.execCommand = originalExec;
                    out.noClipboard = { areaValue, code, buttonText: btn.textContent };
                  }
                  return out;
                }"""
            )
            assert copy_states["clipboardOk"]["buttonText"] == "已复制"
            assert copy_states["clipboardOk"]["copied"] == copy_states["clipboardOk"]["code"]
            assert copy_states["clipboardOk"]["copiedClass"] is True
            assert "已复制" in copy_states["clipboardOk"]["aria"]
            assert copy_states["fallback"]["execCommandArg"] == "copy"
            assert copy_states["fallback"]["areaValue"] == copy_states["fallback"]["code"]
            assert copy_states["fallback"]["areaReadonly"] is True
            assert copy_states["fallback"]["areaCountDuring"] == 1
            assert copy_states["fallback"]["areaCountAfter"] == 0
            assert copy_states["fallback"]["buttonText"] == "已复制"
            assert copy_states["failed"]["buttonText"] == "复制失败"
            assert "长按" in copy_states["failed"]["aria"]
            assert copy_states["failed"]["failedClass"] is True
            assert copy_states["failed"]["areaCountAfter"] == 0
            assert copy_states["noClipboard"]["areaValue"] == copy_states["noClipboard"]["code"]
            assert copy_states["noClipboard"]["buttonText"] == "已复制"
            ok("browser copy uses clipboard API, local fallback, and readable failure feedback")

            # 5) Streaming partials in real browser.
            stream_result = page.evaluate(
                """(sample) => {
                  const root = document.getElementById('stage');
                  const words = ['alpha', 'beta', 'gamma', 'delta', 'epsilon', 'zeta'];
                  for (let length = 1; length <= sample.length; length += 1) {
                    const prefix = sample.slice(0, length);
                    root.textContent = '';
                    window.__renderMarkdown(root, prefix);
                    const text = root.textContent;
                    for (const word of words) {
                      if (prefix.includes(word) && !text.includes(word)) {
                        return { ok: false, length, word };
                      }
                    }
                  }
                  root.textContent = '';
                  window.__renderMarkdown(root, sample);
                  return {
                    ok: true,
                    h1: root.querySelectorAll('h1').length,
                    table: root.querySelectorAll('table').length,
                    quote: root.querySelectorAll('blockquote').length,
                    pre: root.querySelectorAll('pre').length,
                  };
                }""",
                SAMPLES["stream"],
            )
            assert stream_result["ok"] is True, stream_result
            assert stream_result["h1"] == 1
            assert stream_result["table"] == 1
            assert stream_result["quote"] == 1
            assert stream_result["pre"] == 1
            ok("browser renders every streaming partial prefix without losing text")

            # 6) history.js in a real browser with an async mock native host.
            history_result = page.evaluate(
                """async () => {
                  const store = { value: '' };
                  let saveCalls = 0;
                  let loadCalls = 0;
                  let failLoad = false;
                  window.MiuinHost = {
                    historyLoad(id) {
                      loadCalls += 1;
                      setTimeout(() => {
                        if (failLoad) {
                          window.onMiuinHistory(id, { ok: false, error: '读取失败' });
                        } else {
                          window.onMiuinHistory(id, { ok: true, value: store.value });
                        }
                      }, 5);
                    },
                    historySave(id, json) {
                      saveCalls += 1;
                      setTimeout(() => {
                        store.value = json;
                        window.onMiuinHistory(id, { ok: true, value: true });
                      }, 10);
                    },
                  };
                  const mod = await import('../../assets/history.js?browser=1');
                  const empty = await mod.loadHistory();
                  const mk = (title) => ({
                    version: 1,
                    activeId: 's1',
                    sessions: [
                      {
                        id: 's1',
                        title,
                        updatedAt: 1,
                        messages: [{ role: 'user', text: title }],
                      },
                    ],
                  });
                  await Promise.all([
                    mod.saveHistory(mk('one')),
                    mod.saveHistory(mk('two')),
                    mod.saveHistory(mk('three')),
                  ]);
                  const callsAfterCoalesced = saveCalls;
                  const loaded = await mod.loadHistory();
                  failLoad = true;
                  let loadError = '';
                  try {
                    await mod.loadHistory();
                  } catch (err) {
                    loadError = err.message;
                  }
                  let saveError = '';
                  try {
                    await mod.saveHistory(mk('overwrite'));
                  } catch (err) {
                    saveError = err.message;
                  }
                  return {
                    empty,
                    loadedTitle: loaded.sessions[0].title,
                    callsAfterCoalesced,
                    loadCalls,
                    storedTitle: JSON.parse(store.value).sessions[0].title,
                    loadError,
                    saveError,
                    callbackInstalled: typeof window.onMiuinHistory === 'function',
                  };
                }"""
            )
            assert history_result["empty"] == {
                "version": 1,
                "activeId": "",
                "sessions": [],
            }, history_result
            assert history_result["loadedTitle"] == "three", history_result
            assert history_result["callsAfterCoalesced"] == 2, history_result
            assert history_result["storedTitle"] == "three", history_result
            assert "已暂停保存" in history_result["loadError"], history_result
            assert "已暂停保存" in history_result["saveError"], history_result
            assert history_result["callbackInstalled"] is True
            ok("browser history.js coalesces saves and blocks overwrite after failed load")

            # 7) No external requests were made by any rendering/copying step.
            external = [
                url for url in requests if not url.startswith(base_url)
            ]
            assert external == [], external
            assert page_errors == [], page_errors
            assert console_errors == [], console_errors
            ok("browser run made no external requests and raised no page/console errors")

            browser.close()
    finally:
        server.shutdown()
        server.server_close()

    print(f"\nALL PASSED: {len(passed)} browser test groups.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except AssertionError as err:
        print(f"FAIL: {err}", file=sys.stderr)
        sys.exit(1)
