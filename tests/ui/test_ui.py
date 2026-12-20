#!/usr/bin/env python3
"""
Miuin Android 0.9.0-preview01 — UI, Bridge & Public Portrait Playwright Test Suite.

Runs against local Chrome using Playwright route interception for https://miuin.local/
to mirror the Android WebView offline host contract without modifying production code.
If assets/agent.js is not present yet, a spec-compliant mock agent is served by the
test interceptor only; if assets/agent.js is present, an additional integration check runs.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

from playwright.sync_api import Browser, BrowserContext, Page, Route, sync_playwright

PROJECT_ROOT = Path(__file__).resolve().parents[2]
ASSETS_DIR = PROJECT_ROOT / "assets"
DEFAULT_SHOT_DIR = Path(tempfile.gettempdir()) / "miuin-ui-screenshots"


def resolve_chrome_path() -> Optional[str]:
    env_path = os.environ.get("MIUIN_CHROME_PATH")
    if env_path and Path(env_path).is_file():
        return env_path
    for name in ("chrome", "google-chrome", "chromium"):
        found = shutil.which(name)
        if found:
            return found
    for base_env in ("PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA"):
        base = os.environ.get(base_env)
        if base:
            candidate = Path(base) / "Google" / "Chrome" / "Application" / "chrome.exe"
            if candidate.is_file():
                return str(candidate)
    return None


def resolve_node_path() -> str:
    env_path = os.environ.get("MIUIN_NODE_PATH")
    if env_path and Path(env_path).is_file():
        return env_path
    found = shutil.which("node")
    if found:
        return found
    pf = os.environ.get("PROGRAMFILES")
    if pf:
        candidate = Path(pf) / "nodejs" / "node.exe"
        if candidate.is_file():
            return str(candidate)
    return "node"


CHROME_PATH = resolve_chrome_path()
NODE_PATH = resolve_node_path()

MIME_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml; charset=utf-8",
    ".txt": "text/plain; charset=utf-8",
}

CSP_HTML = (
    "default-src 'self'; "
    "script-src 'self' 'unsafe-inline'; "
    "style-src 'self' 'unsafe-inline'; "
    "img-src 'self' data: blob:; "
    "media-src 'self' data: blob:; "
    "font-src 'self' data:; "
    "connect-src 'self' data:; "
    "frame-src 'self'; "
    "frame-ancestors 'self'; "
    "object-src 'none'; "
    "base-uri 'self'; "
    "form-action 'self'"
)

ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")

# Test-only spec-compliant mock agent served ONLY when intercepting /agent.js in tests.
MOCK_AGENT_JS = r"""
export function createAgent({ run }) {
  let busy = false;
  const SAMPLE_CSV = 'item,amount,qty\n蓝莓,18.5,2\n薄荷,9.5,3\n紫罗兰,24,1\n';
  const CSV_SUMMARY_CODE = [
    'var text = String(input.text || "");',
    'var lines = text.split(/\\r?\\n/).filter(function(l){ return l.trim().length > 0; });',
    'if (lines.length < 2) return { rows: 0, columns: {} };',
    'var headers = lines[0].split(",").map(function(h){ return h.trim(); });',
    'var totals = {};',
    'var counts = {};',
    'for (var i = 1; i < lines.length; i++) {',
    '  var cols = lines[i].split(",");',
    '  for (var c = 0; c < headers.length; c++) {',
    '    var v = Number((cols[c] || "").trim());',
    '    if (!isNaN(v) && (cols[c] || "").trim() !== "") {',
    '      var key = headers[c];',
    '      totals[key] = (totals[key] || 0) + v;',
    '      counts[key] = (counts[key] || 0) + 1;',
    '    }',
    '  }',
    '}',
    'var columns = {};',
    'for (var k in totals) {',
    '  columns[k] = { count: counts[k], sum: Math.round(totals[k]*100)/100, avg: Math.round((totals[k]/counts[k])*100)/100 };',
    '}',
    'return { file: input.name, rows: lines.length - 1, columns: columns };',
  ].join('\n');

  return {
    async send(text, file) {
      if (busy) {
        return { status: 'busy', text: '正在处理上一条消息，请稍候。' };
      }
      busy = true;
      try {
        if (text.indexOf('__FAIL__') !== -1) {
          return { status: 'error', text: '模拟失败：请检查输入后重试。' };
        }
        if (text.indexOf('__DELAY_WINK__') !== -1) {
          const val = await run('return { delayed: true, label: input.label };', { label: 'bg-test' });
          return {
            status: 'ok',
            text: '延迟任务完成：' + val.label,
            reaction: 'wink',
          };
        }
        if (text.indexOf('现在几点') !== -1) {
          const timeVal = await run('return { time: "22:30", tz: "本地时间" };', {});
          return {
            status: 'ok',
            text: '现在是 ' + timeVal.time + '（' + timeVal.tz + '），给你眨一下眼。',
            reaction: 'wink',
          };
        }
        if (text.indexOf('汇总示例 CSV') !== -1) {
          const summary = await run(CSV_SUMMARY_CODE, { name: 'sample.csv', text: SAMPLE_CSV });
          const artifactText = JSON.stringify(summary, null, 2);
          return {
            status: 'ok',
            text: '已通过本地沙盒汇总示例 CSV，共 ' + summary.rows + ' 行。',
            reaction: 'smile',
            artifact: { name: 'summary.json', text: artifactText },
          };
        }
        if (text.indexOf('汇总当前 CSV') !== -1) {
          if (!file || !file.text) {
            return {
              status: 'error',
              text: '当前尚未导入 CSV 文件，请先点击「导入文件」。',
            };
          }
          const summary = await run(CSV_SUMMARY_CODE, { name: file.name, text: file.text });
          const artifactText = JSON.stringify(summary, null, 2);
          return {
            status: 'ok',
            text: '已汇总 ' + file.name + '，共 ' + summary.rows + ' 行。',
            reaction: 'surprise',
            artifact: { name: 'summary.json', text: artifactText },
          };
        }
        return {
          status: 'ok',
          text: '已收到（离线 Mock）：' + text,
          reaction: 'smile',
        };
      } catch (err) {
        return {
          status: 'error',
          text: (err && err.message) ? err.message : '工具执行失败。',
        };
      } finally {
        busy = false;
      }
    },
    reset() {
      if (busy) return false;
      return true;
    },
  };
}
"""

# Strict minimal private-portrait stub with standalone header/footer + canvas layout:
# ONLY implements contentWindow.miuin.dialog.{begin,play,clear}.
MINIMAL_PRIVATE_PORTRAIT_HTML = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>Minimal Standalone Canvas Portrait Stub</title>
<style>
  body { margin: 0; height: 100vh; display: flex; flex-direction: column; background: #131b30; }
  header, footer { padding: 24px; background: #223344; color: #fff; }
  main { flex: 1; min-height: 0; position: relative; }
  canvas { position: absolute; width: 100%; height: 100%; display: block; touch-action: none; }
  @media (orientation: landscape) and (max-height: 600px) {
    body { display: grid; grid-template-columns: 55% 45%; grid-template-rows: auto 1fr; }
    main { grid-row: 1 / 3; }
    header, footer { grid-column: 2; }
  }
</style>
</head>
<body>
<header>Standalone Header</header>
<main><canvas id="cv"></canvas></main>
<footer>Standalone Footer Controls</footer>
<div id="stub" data-played="" data-clears="0" data-taps="0" data-resizes="0" hidden></div>
<script>
(function () {
  var pending = null;
  var clears = 0;
  var taps = 0;
  var resizes = 0;
  var el = document.getElementById('stub');
  var cv = document.getElementById('cv');
  cv.addEventListener('pointerdown', function () {
    taps += 1;
    el.dataset.taps = String(taps);
  });
  window.addEventListener('resize', function () {
    resizes += 1;
    el.dataset.resizes = String(resizes);
  });
  window.miuin = Object.freeze({
    dialog: Object.freeze({
      begin: function () {
        var token = {};
        pending = token;
        return token;
      },
      play: function (token, kind) {
        if (!pending || token !== pending) return false;
        pending = null;
        if (kind !== 'wink' && kind !== 'smile' && kind !== 'surprise') return false;
        el.dataset.played = (el.dataset.played ? el.dataset.played + ',' : '') + kind;
        return true;
      },
      clear: function () {
        pending = null;
        clears += 1;
        el.dataset.clears = String(clears);
      }
    })
  });
})();
</script>
</body>
</html>
"""


def eval_es5_in_node(code: str, input_json: str) -> Dict[str, Any]:
    """Run ES5 function body safely inside an isolated Node child process (test harness only)."""
    runner = (
        "const vm = require('node:vm');"
        "const fs = require('node:fs');"
        "const payload = JSON.parse(fs.readFileSync(0, 'utf8'));"
        "const parsedInput = JSON.parse(payload.inputJson);"
        "const ctx = vm.createContext({ input: parsedInput });"
        "const wrapped = '(function(input){\\n' + payload.code + '\\n})(input)';"
        "const value = vm.runInContext(wrapped, ctx, { timeout: 2500 });"
        "const outJson = JSON.stringify(value === undefined ? null : value);"
        "if (Buffer.byteLength(outJson, 'utf8') > 65536) { throw new Error('脚本输出超过 64 KiB 限制'); }"
        "process.stdout.write(JSON.stringify({ ok: true, value: JSON.parse(outJson) }));"
    )
    proc = subprocess.run(
        [NODE_PATH, "-e", runner],
        input=json.dumps({"code": code, "inputJson": input_json}),
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=4,
    )
    if proc.returncode != 0:
        err_msg = (proc.stderr or "沙盒执行失败").strip().splitlines()[-1]
        return {"ok": False, "error": f"沙盒执行失败：{err_msg[:120]}"}
    return json.loads(proc.stdout)


class HostStubController:
    """Controls the simulated window.MiuinHost bridge inside Playwright tests."""

    def __init__(self) -> None:
        self.run_calls: List[Dict[str, str]] = []
        self.cancel_calls: List[str] = []
        self.pick_calls: List[str] = []
        self.save_calls: List[Dict[str, str]] = []
        self.pick_result: Dict[str, Any] = {
            "ok": True,
            "value": {
                "name": "sales.csv",
                "text": "item,amount,qty\n蓝莓蛋糕,32.5,2\n薄荷拿铁,18,4\n",
            },
        }
        self.save_result: Dict[str, Any] = {"ok": True, "value": True}
        self.hold_next_run: bool = False
        self.held_runs: Dict[str, Dict[str, str]] = {}

    def install(self, page: Page) -> None:
        def on_run(req_id: str, code: str, input_json: str) -> Dict[str, Any]:
            assert isinstance(req_id, str) and ID_RE.match(req_id), f"Invalid id: {req_id!r}"
            assert isinstance(code, str), "code must be string"
            assert isinstance(input_json, str), "inputJson must be string"
            assert len(code.encode("utf-8")) <= 8192, "code exceeds 8 KiB"
            assert len(input_json.encode("utf-8")) <= 65536, "inputJson exceeds 64 KiB"
            self.run_calls.append({"id": req_id, "code": code, "inputJson": input_json})
            if self.hold_next_run:
                self.hold_next_run = False
                self.held_runs[req_id] = {"code": code, "inputJson": input_json}
                return {"defer": True}
            return {"defer": False, "result": eval_es5_in_node(code, input_json)}

        def on_cancel(req_id: str) -> None:
            assert isinstance(req_id, str) and ID_RE.match(req_id), f"Invalid cancel id: {req_id!r}"
            self.cancel_calls.append(req_id)

        def on_pick(req_id: str) -> Dict[str, Any]:
            assert isinstance(req_id, str) and ID_RE.match(req_id), f"Invalid pick id: {req_id!r}"
            self.pick_calls.append(req_id)
            return self.pick_result

        def on_save(req_id: str, name: str, text: str) -> Dict[str, Any]:
            assert isinstance(req_id, str) and ID_RE.match(req_id), f"Invalid save id: {req_id!r}"
            assert isinstance(name, str) and name, "save name must be non-empty string"
            assert isinstance(text, str), "save text must be string"
            assert len(text.encode("utf-8")) <= 65536, "save text exceeds 64 KiB"
            self.save_calls.append({"id": req_id, "name": name, "text": text})
            return self.save_result

        page.expose_function("__pyHostRun", on_run)
        page.expose_function("__pyHostCancel", on_cancel)
        page.expose_function("__pyHostPick", on_pick)
        page.expose_function("__pyHostSave", on_save)

        page.add_init_script(
            """
            window.MiuinHost = Object.freeze({
              run(id, code, inputJson) {
                window.__pyHostRun(id, code, inputJson).then((res) => {
                  if (!res.defer && typeof window.onMiuinResult === 'function') {
                    window.onMiuinResult(id, res.result);
                  }
                });
              },
              cancel(id) {
                window.__pyHostCancel(id);
              },
              pick(id) {
                window.__pyHostPick(id).then((res) => {
                  if (typeof window.onMiuinResult === 'function') {
                    window.onMiuinResult(id, res);
                  }
                });
              },
              save(id, name, text) {
                window.__pyHostSave(id, name, text).then((res) => {
                  if (typeof window.onMiuinResult === 'function') {
                    window.onMiuinResult(id, res);
                  }
                });
              },
            });
            """
        )

    def resolve_held_run(self, page: Page, req_id: str, custom_result: Optional[Dict[str, Any]] = None) -> None:
        info = self.held_runs.pop(req_id)
        result = custom_result or eval_es5_in_node(info["code"], info["inputJson"])
        page.evaluate(
            "([id, res]) => window.onMiuinResult(id, res)",
            [req_id, result],
        )


def attach_miuin_routes(
    page: Page,
    *,
    force_mock_agent: bool = True,
    portrait_override_html: Optional[str] = None,
    external_requests: List[str],
) -> None:
    def handler(route: Route) -> None:
        url = route.request.url
        if not url.startswith("https://miuin.local/"):
            external_requests.append(url)
            route.abort("blockedbyclient")
            return

        rel = url[len("https://miuin.local/") :].split("?", 1)[0]
        if rel == "":
            rel = "index.html"

        if rel == "portrait.html" and portrait_override_html is not None:
            route.fulfill(
                status=200,
                content_type="text/html; charset=utf-8",
                headers={"Content-Security-Policy": CSP_HTML},
                body=portrait_override_html,
            )
            return

        if rel == "agent.js" and (force_mock_agent or not (ASSETS_DIR / "agent.js").exists()):
            route.fulfill(
                status=200,
                content_type="text/javascript; charset=utf-8",
                body=MOCK_AGENT_JS,
            )
            return

        target = (ASSETS_DIR / rel).resolve()
        if not str(target).startswith(str(ASSETS_DIR.resolve())) or not target.is_file():
            route.fulfill(status=404, content_type="text/plain; charset=utf-8", body="Not Found")
            return

        mime = MIME_TYPES.get(target.suffix.lower(), "application/octet-stream")
        headers = {"Content-Security-Policy": CSP_HTML} if target.suffix.lower() == ".html" else {}
        route.fulfill(
            status=200,
            content_type=mime,
            headers=headers,
            body=target.read_bytes(),
        )

    page.route("**/*", handler)


def assert_no_horizontal_overflow(page: Page, label: str) -> None:
    metrics = page.evaluate(
        "() => ({ scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth })"
    )
    assert metrics["scrollW"] <= metrics["innerW"] + 1, (
        f"Horizontal overflow in {label}: scrollWidth={metrics['scrollW']} > innerWidth={metrics['innerW']}"
    )


def static_security_audit() -> None:
    """Verify production UI assets contain no eval, persistence, innerHTML, or external URLs."""
    owned_files = [
        ASSETS_DIR / "index.html",
        ASSETS_DIR / "bridge.js",
        ASSETS_DIR / "portrait.html",
        ASSETS_DIR / "ui.js",
        ASSETS_DIR / "style.css",
    ]
    forbidden_patterns = [
        (r"\beval\s*\(", "eval()"),
        (r"\bnew\s+Function\b", "new Function"),
        (r"\blocalStorage\b", "localStorage"),
        (r"\bsessionStorage\b", "sessionStorage"),
        (r"\bindexedDB\b", "indexedDB"),
        (r"\.innerHTML\b", "innerHTML"),
        (r"https?://(?!miuin\.local|www\.w3\.org)", "external URL"),
    ]
    for path in owned_files:
        assert path.is_file(), f"Missing production asset: {path}"
        content = path.read_text(encoding="utf-8")
        for pattern, desc in forbidden_patterns:
            m = re.search(pattern, content)
            assert m is None, f"Forbidden {desc} found in {path.name}: {m.group(0)!r}"
    print("[PASS] Static security audit (no eval / no persistence / no innerHTML / no external URLs)")


def run_all_tests(shot_dir: Path) -> None:
    shot_dir.mkdir(parents=True, exist_ok=True)
    static_security_audit()

    with sync_playwright() as p:
        launch_kwargs: Dict[str, Any] = {
            "headless": True,
            "args": ["--disable-gpu", "--no-sandbox"],
        }
        if CHROME_PATH:
            launch_kwargs["executable_path"] = CHROME_PATH
        else:
            launch_kwargs["channel"] = "chrome"
        browser: Browser = p.chromium.launch(**launch_kwargs)

        # ------------------------------------------------------------------
        # 1. Normal Mobile Viewport (390x844): Chat, Portrait, Quick Actions,
        #    XSS Plain Text, Failure Preservation, File Import/Export, Reset
        # ------------------------------------------------------------------
        errors: List[str] = []
        external_reqs: List[str] = []
        context: BrowserContext = browser.new_context(
            viewport={"width": 390, "height": 844},
            device_scale_factor=2,
            has_touch=True,
            is_mobile=True,
        )
        page = context.new_page()
        page.on("pageerror", lambda e: errors.append(f"pageerror: {e}"))
        page.on("console", lambda m: errors.append(f"console.{m.type}: {m.text}") if m.type == "error" else None)

        host = HostStubController()
        host.install(page)
        attach_miuin_routes(page, force_mock_agent=True, external_requests=external_reqs)

        page.goto("https://miuin.local/index.html", wait_until="networkidle")
        page.wait_for_selector("#portraitFrame")
        assert_no_horizontal_overflow(page, "390x844 chat initial")

        # Verify Offline Mock badge & host ready badge
        assert "离线 Mock" in page.locator(".mode-badge").inner_text()
        assert "本地沙盒就绪" in page.locator("#hostBadge").inner_text()

        # Verify portrait iframe exposes ONLY the agreed dialog interface and is NOT chrome-adapted
        portrait_api = page.evaluate(
            """() => {
              const win = document.getElementById('portraitFrame').contentWindow;
              return {
                rootKeys: Object.keys(win.miuin || {}),
                dialogKeys: Object.keys((win.miuin && win.miuin.dialog) || {}).sort(),
                svgExists: Boolean(win.document.querySelector('svg#portrait')),
                hasEmbedAdapt: Boolean(win.document.getElementById('miuin-embed-adapt')),
              };
            }"""
        )
        assert portrait_api["rootKeys"] == ["dialog"], f"Unexpected portrait root keys: {portrait_api}"
        assert portrait_api["dialogKeys"] == ["begin", "clear", "play"], f"Unexpected dialog keys: {portrait_api}"
        assert portrait_api["svgExists"], "Public SVG portrait did not render"
        assert not portrait_api["hasEmbedAdapt"], "Public SVG portrait should not be modified by embed adaptation"

        page.screenshot(path=str(shot_dir / "01-normal-chat.png"))

        # Portrait touch interaction test (tap cheek -> wink with source=touch)
        portrait_frame = page.frame_locator("#portraitFrame")
        cheek_box = portrait_frame.locator('[data-zone="cheek"]').first.bounding_box()
        assert cheek_box is not None, "Cheek hit zone bounding box missing"
        page.mouse.click(cheek_box["x"] + cheek_box["width"] / 2, cheek_box["y"] + cheek_box["height"] / 2)
        assert portrait_frame.locator("#stage").get_attribute("data-expression") == "wink"
        assert portrait_frame.locator("#stage").get_attribute("data-source") == "touch"

        # Wait for transient touch reaction to return to idle before testing dialog reaction
        page.wait_for_function(
            "() => document.getElementById('portraitFrame').contentDocument.getElementById('stage').dataset.expression === 'idle'",
            timeout=3500,
        )

        # Quick prompt: 现在几点，眨下眼 -> dialog wink reaction
        page.locator("#resetBtn").click()
        page.locator('[data-quick="现在几点，眨下眼"]').click()
        page.wait_for_function(
            "() => document.querySelectorAll('#chatThread .msg.assistant').length >= 2"
        )
        last_reply = page.locator("#chatThread .msg.assistant .msg-bubble").last.inner_text()
        assert "22:30" in last_reply, f"Unexpected time reply: {last_reply}"
        assert page.locator("#chatInput").input_value() == "", "Input should clear on success"
        assert portrait_frame.locator("#stage").get_attribute("data-expression") == "wink"
        assert portrait_frame.locator("#stage").get_attribute("data-source") == "dialog"
        page.screenshot(path=str(shot_dir / "05-chat-wink.png"))

        # Plain-text XSS safety test
        xss_payload = '<img src=x onerror="window.__xssTriggered=1"><b>纯文本</b>'
        page.locator("#chatInput").fill(xss_payload)
        page.locator("#sendBtn").click()
        page.wait_for_function(
            "() => document.querySelectorAll('#chatThread .msg.user').length >= 2"
        )
        assert page.evaluate("() => window.__xssTriggered === undefined"), "XSS payload executed!"
        assert page.locator("#chatThread img").count() == 0, "HTML tag rendered instead of plain text!"
        user_bubble_text = page.locator("#chatThread .msg.user .msg-bubble").last.inner_text()
        assert user_bubble_text == xss_payload

        # Failure preserves original text in composer
        fail_text = "保留这段原文 __FAIL__"
        prev_user_count = page.locator("#chatThread .msg.user").count()
        page.locator("#chatInput").fill(fail_text)
        page.locator("#sendBtn").click()
        page.wait_for_function(
            "() => document.querySelector('#chatStatus').textContent.includes('模拟失败')"
        )
        assert page.locator("#chatInput").input_value() == fail_text, "Original text was NOT preserved on failure!"
        assert page.locator("#chatThread .msg.user").count() == prev_user_count, "Failed optimistic bubble remained!"

        # Quick prompt: 汇总示例 CSV -> artifact preview & save export
        page.locator('[data-quick="汇总示例 CSV"]').click()
        page.wait_for_selector("#chatThread .artifact-card")
        artifact_text = page.locator("#chatThread .artifact-pre").last.inner_text()
        assert '"rows": 3' in artifact_text, f"Unexpected summary artifact: {artifact_text}"
        page.screenshot(path=str(shot_dir / "06-chat-artifact.png"))

        # Open artifact modal & export via MiuinHost.save
        page.locator("#chatThread .artifact-card button", has_text="放大预览").last.click()
        assert page.locator("#previewModal").is_visible()
        page.locator("#modalExportBtn").click()
        page.wait_for_function(
            "() => document.querySelector('#chatStatus').textContent.includes('已成功导出')"
        )
        assert len(host.save_calls) == 1 and host.save_calls[0]["name"] == "summary.json"
        page.locator("#modalCloseBtn").click()
        assert not page.locator("#previewModal").is_visible()

        # Import file via pick(), preview, run 汇总当前 CSV, then remove file
        page.locator("#pickFileBtn").click()
        page.wait_for_selector("#fileChipLoaded:not([hidden])")
        assert page.locator("#fileChipName").inner_text() == "sales.csv"
        page.locator("#previewFileBtn").click()
        assert "蓝莓蛋糕" in page.locator("#previewBody").inner_text()
        page.locator("#modalCloseBtn").click()

        page.locator('[data-quick="汇总当前 CSV"]').click()
        page.wait_for_function(
            "() => document.querySelectorAll('#chatThread .artifact-card').length >= 2"
        )
        assert "sales.csv" in page.locator("#chatThread .artifact-pre").last.inner_text()

        # Background expiration test: start delayed wink request, hide document before it finishes
        host.hold_next_run = True
        page.locator("#chatInput").fill("测试后台过期 __DELAY_WINK__")
        page.locator("#sendBtn").click()
        page.wait_for_function("() => document.querySelector('#cancelChatBtn').hidden === false")
        assert len(host.held_runs) == 1
        held_id = next(iter(host.held_runs.keys()))

        # Simulate busy reset rejection while request is active
        page.locator("#resetBtn").click()
        assert "先点击「取消」" in page.locator("#chatStatus").inner_text()

        # Simulate background transition (document.hidden = true + visibilitychange)
        page.evaluate(
            """() => {
              Object.defineProperty(document, 'hidden', { configurable: true, get: () => true });
              document.dispatchEvent(new Event('visibilitychange'));
              const pDoc = document.getElementById('portraitFrame').contentDocument;
              Object.defineProperty(pDoc, 'hidden', { configurable: true, get: () => true });
              pDoc.dispatchEvent(new Event('visibilitychange'));
            }"""
        )
        # Return to foreground before resolving the in-flight delayed reply
        page.evaluate(
            """() => {
              Object.defineProperty(document, 'hidden', { configurable: true, get: () => false });
              document.dispatchEvent(new Event('visibilitychange'));
              const pDoc = document.getElementById('portraitFrame').contentDocument;
              Object.defineProperty(pDoc, 'hidden', { configurable: true, get: () => false });
              pDoc.dispatchEvent(new Event('visibilitychange'));
            }"""
        )
        host.resolve_held_run(page, held_id)
        page.wait_for_function(
            "() => document.querySelector('#chatThread .msg.assistant:last-of-type .msg-bubble').textContent.includes('延迟任务完成')"
        )
        # Reply rendered, but stale wink reaction MUST NOT have played!
        assert portrait_frame.locator("#stage").get_attribute("data-expression") == "idle", (
            "Stale background portrait reaction played after visibilitychange!"
        )

        # Cancel during chat request test
        host.hold_next_run = True
        cancel_text = "准备取消的消息 __DELAY_WINK__"
        page.locator("#chatInput").fill(cancel_text)
        page.locator("#sendBtn").click()
        page.wait_for_function("() => document.querySelector('#cancelChatBtn').hidden === false")
        held_cancel_id = next(iter(host.held_runs.keys()))
        page.locator("#cancelChatBtn").click()
        page.wait_for_function("() => document.querySelector('#cancelChatBtn').hidden === true")
        assert held_cancel_id in host.cancel_calls
        assert page.locator("#chatInput").input_value() == cancel_text, "Cancelled chat should preserve original text"

        # Reset works cleanly once idle
        page.locator("#resetBtn").click()
        assert page.locator("#chatThread .msg").count() == 1

        # Portrait collapse/expand toggle
        page.locator("#togglePortraitBtn").click()
        assert page.locator("#togglePortraitBtn").get_attribute("aria-expanded") == "false"
        page.locator("#togglePortraitBtn").click()
        assert page.locator("#togglePortraitBtn").get_attribute("aria-expanded") == "true"

        # ------------------------------------------------------------------
        # 2. Sandbox Workspace (390x844): Examples, Run, Cancel, Validation, Export
        # ------------------------------------------------------------------
        page.locator("#tabSandbox").click()
        assert page.locator("#panelSandbox").is_visible()
        assert_no_horizontal_overflow(page, "390x844 sandbox initial")
        page.screenshot(path=str(shot_dir / "03-normal-sandbox.png"))

        # Run default reduce example
        page.locator("#runSandboxBtn").click()
        page.wait_for_function("() => document.querySelector('#sandboxBadge').textContent === '运行成功'")
        sandbox_out = page.locator("#sandboxOutput").inner_text()
        parsed_out = json.loads(sandbox_out)
        assert parsed_out["total"] == 100 and parsed_out["count"] == 4, f"Unexpected sandbox output: {parsed_out}"
        page.screenshot(path=str(shot_dir / "07-sandbox-result.png"))

        # Export sandbox result
        prev_saves = len(host.save_calls)
        page.locator("#exportSandboxResultBtn").click()
        page.wait_for_function(
            "() => document.querySelector('#sandboxStatus').textContent.includes('已成功导出')"
        )
        assert len(host.save_calls) == prev_saves + 1
        assert host.save_calls[-1]["name"] == "sum-result.json"

        # Use currently imported file in sandbox
        page.locator("#useFileInSandboxBtn").click()
        assert "sales.csv" in page.locator("#sandboxInput").input_value()

        # Invalid JSON blocked client-side before calling MiuinHost.run
        prev_runs = len(host.run_calls)
        page.locator("#sandboxInput").fill("{bad json")
        page.locator("#runSandboxBtn").click()
        assert page.locator("#sandboxBadge").inner_text() == "输入无效"
        assert len(host.run_calls) == prev_runs

        # Over-8KiB code blocked client-side
        page.locator('[data-example="reduce"]').click()
        page.locator("#sandboxCode").fill("// " + "a" * 9000)
        page.locator("#runSandboxBtn").click()
        assert "8 KiB" in page.locator("#sandboxStatus").inner_text()
        assert len(host.run_calls) == prev_runs

        # Cancel in-flight sandbox execution & verify late host callback is ignored
        page.locator('[data-example="summary"]').click()
        host.hold_next_run = True
        page.locator("#runSandboxBtn").click()
        page.wait_for_function("() => document.querySelector('#sandboxBadge').textContent === '运行中…'")
        held_sb_id = next(iter(host.held_runs.keys()))
        page.locator("#cancelSandboxBtn").click()
        assert page.locator("#sandboxBadge").inner_text() == "已取消"
        assert held_sb_id in host.cancel_calls
        # Deliver late result for cancelled id -> must be ignored!
        host.resolve_held_run(page, held_sb_id)
        page.wait_for_timeout(120)
        assert page.locator("#sandboxBadge").inner_text() == "已取消"

        # Remove imported file back in chat tab
        page.locator("#tabChat").click()
        page.locator("#clearFileBtn").click()
        assert page.locator("#fileChipEmpty").is_visible()

        assert not errors, f"Console/page errors in 390x844 run: {errors}"
        assert not external_reqs, f"Unexpected external requests: {external_reqs}"
        context.close()
        print("[PASS] Normal phone (390x844) chat, portrait, file, background expiration, cancel, reset & sandbox")

        # ------------------------------------------------------------------
        # 3. Narrow Phone Viewport (320x568): Layout & Interaction Check
        # ------------------------------------------------------------------
        narrow_errors: List[str] = []
        narrow_ext: List[str] = []
        narrow_ctx = browser.new_context(
            viewport={"width": 320, "height": 568},
            device_scale_factor=2,
            has_touch=True,
            is_mobile=True,
        )
        narrow_page = narrow_ctx.new_page()
        narrow_page.on("pageerror", lambda e: narrow_errors.append(f"pageerror: {e}"))
        narrow_page.on(
            "console",
            lambda m: narrow_errors.append(f"console.{m.type}: {m.text}") if m.type == "error" else None,
        )
        narrow_host = HostStubController()
        narrow_host.install(narrow_page)
        attach_miuin_routes(narrow_page, force_mock_agent=True, external_requests=narrow_ext)

        narrow_page.goto("https://miuin.local/index.html", wait_until="networkidle")
        assert_no_horizontal_overflow(narrow_page, "320x568 chat")
        narrow_page.screenshot(path=str(shot_dir / "02-narrow-chat.png"))

        narrow_page.locator("#tabSandbox").click()
        assert_no_horizontal_overflow(narrow_page, "320x568 sandbox")
        narrow_page.screenshot(path=str(shot_dir / "04-narrow-sandbox.png"))

        assert not narrow_errors, f"Errors in narrow viewport: {narrow_errors}"
        assert not narrow_ext, f"External requests in narrow viewport: {narrow_ext}"
        narrow_ctx.close()
        print("[PASS] Narrow phone (320x568) layout & zero horizontal overflow")

        # ------------------------------------------------------------------
        # 4. Private Portrait Compatibility (Strict Minimal begin/play/clear only)
        # ------------------------------------------------------------------
        priv_errors: List[str] = []
        priv_ext: List[str] = []
        priv_ctx = browser.new_context(viewport={"width": 390, "height": 844})
        priv_page = priv_ctx.new_page()
        priv_page.on("pageerror", lambda e: priv_errors.append(f"pageerror: {e}"))
        priv_host = HostStubController()
        priv_host.install(priv_page)
        attach_miuin_routes(
            priv_page,
            force_mock_agent=True,
            portrait_override_html=MINIMAL_PRIVATE_PORTRAIT_HTML,
            external_requests=priv_ext,
        )
        priv_page.goto("https://miuin.local/index.html", wait_until="networkidle")
        # Verify minimal display adaptation hid standalone header/footer and gave canvas full iframe size
        adapt_metrics = priv_page.evaluate(
            """() => {
              const iframe = document.getElementById('portraitFrame');
              const d = iframe.contentDocument;
              const ir = iframe.getBoundingClientRect();
              const cr = d.querySelector('canvas').getBoundingClientRect();
              return {
                iframeW: Math.round(ir.width),
                iframeH: Math.round(ir.height),
                canvasW: Math.round(cr.width),
                canvasH: Math.round(cr.height),
                headerDisplay: getComputedStyle(d.querySelector('header')).display,
                footerDisplay: getComputedStyle(d.querySelector('footer')).display,
              };
            }"""
        )
        assert adapt_metrics["headerDisplay"] == "none", f"Header not hidden: {adapt_metrics}"
        assert adapt_metrics["footerDisplay"] == "none", f"Footer not hidden: {adapt_metrics}"
        assert abs(adapt_metrics["canvasW"] - adapt_metrics["iframeW"]) <= 1, f"Canvas width mismatch: {adapt_metrics}"
        assert abs(adapt_metrics["canvasH"] - adapt_metrics["iframeH"]) <= 1, f"Canvas height mismatch: {adapt_metrics}"

        # Touch pointer events still reach canvas directly
        priv_page.frame_locator("#portraitFrame").locator("#cv").click()
        taps = priv_page.frame_locator("#portraitFrame").locator("#stub").get_attribute("data-taps")
        assert int(taps or "0") >= 1, "Canvas touch pointer event did not fire"

        priv_page.locator('[data-quick="现在几点，眨下眼"]').click()
        priv_page.wait_for_function(
            "() => document.querySelectorAll('#chatThread .msg.assistant').length >= 2"
        )
        played = priv_page.frame_locator("#portraitFrame").locator("#stub").get_attribute("data-played")
        assert played == "wink", f"Private portrait stub did not receive wink: {played!r}"
        priv_page.locator("#resetBtn").click()
        clears = priv_page.frame_locator("#portraitFrame").locator("#stub").get_attribute("data-clears")
        assert int(clears or "0") >= 1, "Private portrait stub did not receive clear() on reset"
        assert not priv_errors, f"Private portrait errors: {priv_errors}"
        priv_ctx.close()
        print("[PASS] Private portrait compatibility (standalone chrome hidden, canvas full-size, touch & begin/play/clear)")

        # ------------------------------------------------------------------
        # 5. Missing MiuinHost Check: Fails Cleanly, Never Forges Results
        # ------------------------------------------------------------------
        nohost_errors: List[str] = []
        nohost_ext: List[str] = []
        nohost_ctx = browser.new_context(viewport={"width": 390, "height": 844})
        nohost_page = nohost_ctx.new_page()
        nohost_page.on("pageerror", lambda e: nohost_errors.append(f"pageerror: {e}"))
        attach_miuin_routes(nohost_page, force_mock_agent=True, external_requests=nohost_ext)
        nohost_page.goto("https://miuin.local/index.html", wait_until="networkidle")
        assert "未连接宿主" in nohost_page.locator("#hostBadge").inner_text()
        nohost_page.locator("#tabSandbox").click()
        nohost_page.locator("#runSandboxBtn").click()
        nohost_page.wait_for_function(
            "() => document.querySelector('#sandboxBadge').textContent === '运行失败'"
        )
        assert "未连接到 Android 宿主" in nohost_page.locator("#sandboxOutput").inner_text()
        assert not nohost_errors, f"Unexpected page errors without host: {nohost_errors}"
        nohost_ctx.close()
        print("[PASS] Missing MiuinHost fails safely without forging results")

        # ------------------------------------------------------------------
        # 6. Real assets/agent.js Integration Check (runs automatically if present)
        # ------------------------------------------------------------------
        if (ASSETS_DIR / "agent.js").is_file():
            real_errors: List[str] = []
            real_ext: List[str] = []
            real_ctx = browser.new_context(viewport={"width": 390, "height": 844})
            real_page = real_ctx.new_page()
            real_page.on("pageerror", lambda e: real_errors.append(f"pageerror: {e}"))
            real_page.on(
                "console",
                lambda m: real_errors.append(f"console.{m.type}: {m.text}") if m.type == "error" else None,
            )
            real_host = HostStubController()
            real_host.install(real_page)
            attach_miuin_routes(real_page, force_mock_agent=False, external_requests=real_ext)
            real_page.goto("https://miuin.local/index.html", wait_until="networkidle")

            real_page.locator('[data-quick="现在几点，眨下眼"]').click()
            real_page.wait_for_function(
                "() => document.querySelectorAll('#chatThread .msg.assistant').length >= 2"
            )
            real_page.locator('[data-quick="汇总示例 CSV"]').click()
            real_page.wait_for_selector("#chatThread .artifact-card")
            assert len(real_host.run_calls) >= 1, "Real agent.js did not invoke MiuinHost.run"

            # Also verify pick -> 汇总当前 CSV -> export with real agent.js
            real_page.locator("#pickFileBtn").click()
            real_page.wait_for_selector("#fileChipLoaded:not([hidden])")
            real_page.locator('[data-quick="汇总当前 CSV"]').click()
            real_page.wait_for_function(
                "() => document.querySelectorAll('#chatThread .artifact-card').length >= 2"
            )
            assert "sales.csv" in real_page.locator("#chatThread .artifact-pre").last.inner_text()
            real_page.locator("#chatThread .artifact-card button", has_text="保存导出").last.click()
            real_page.wait_for_function(
                "() => document.querySelector('#chatStatus').textContent.includes('已成功导出')"
            )
            assert len(real_host.save_calls) == 1 and real_host.save_calls[0]["name"] == "summary.json"
            real_page.screenshot(path=str(shot_dir / "08-real-agent-summary.png"))

            assert not real_errors, f"Real agent.js integration errors: {real_errors}"
            assert not real_ext, f"Real agent.js external requests: {real_ext}"
            real_ctx.close()
            print("[PASS] Real assets/agent.js end-to-end integration test")
        else:
            print("[INFO] assets/agent.js not yet on disk; real-agent integration pass skipped (mock interceptor verified)")

        browser.close()

    print(f"All UI tests passed! Screenshots saved to: {shot_dir}")


if __name__ == "__main__":
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_SHOT_DIR
    run_all_tests(out_dir)
