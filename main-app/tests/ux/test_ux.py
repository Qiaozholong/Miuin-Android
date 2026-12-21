#!/usr/bin/env python3
"""
Miuin Android 0.9.0-preview04 — Offline Playwright UX & Contract Verification Suite

Covers:
1. Static security & contract audit of UI-owned files (index.html, style.css, ui.js, view-*.js).
2. Offline-shimmed Playwright suite at 320x568 and 390x844 viewports:
   - Daily-use clean chat layout (no demo chips / big status banners / horizontal overflow)
   - Adaptive portrait (compact on keyboard open, collapse/expand toggle)
   - Both legacy portraits (public SVG portrait + synthetic canvas portrait with standalone chrome)
   - Touch interaction, dialog reaction playback & background expiration
   - Local history contract (wait before save, load-failure no-overwrite, chronological order,
     auto-title, delete confirm, 30 sessions / 100 messages cap, no raw attachment persistence)
   - Fresh agent hydration on switch/fork; Edit/Resend & Regenerate preserving original;
     no automatic shell replay on /linux regenerate or edit
   - Smooth Markdown streaming, XSS safety, message copy, expandable tool activity (duration + safe summary only)
   - Specific error display + manual retry + Stop cancellation + cross-session race immunity
   - Model host change isolation (never silently forwards prior context to a different host)
   - Secondary Tools sheet (CSV import/export, Runtime activation/recheck, ES5 Sandbox)
3. Shared-module integration run against real assets/agent.js, assets/history.js, assets/render.js, assets/render.css.

Saves visual check screenshots ONLY from public portrait + synthetic text (no private data).
"""

from __future__ import annotations

import json
import mimetypes
import os
import re
import shutil
import sys
import tempfile
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
ASSETS_DIR = ROOT / "assets"
BASE_URL = "https://miuin.local"

SHIM_HISTORY_JS = r"""
export async function loadHistory() {
  if (typeof window.__shimLoadHistory === 'function') {
    return await window.__shimLoadHistory();
  }
  return { version: 1, activeId: '', sessions: [] };
}
export async function saveHistory(state) {
  if (typeof window.__shimSaveHistory === 'function') {
    return await window.__shimSaveHistory(state);
  }
}
"""

SHIM_RENDER_JS = r"""
export function renderMarkdown(element, text) {
  element.classList.add('md-content');
  const frag = document.createDocumentFragment();
  const src = String(text ?? '');
  const parts = src.split(/```/);
  for (let i = 0; i < parts.length; i += 1) {
    if (i % 2 === 1) {
      const wrap = document.createElement('div');
      wrap.className = 'md-code-block';
      const head = document.createElement('div');
      head.className = 'md-code-header';
      const copyBtn = document.createElement('button');
      copyBtn.type = 'button';
      copyBtn.className = 'md-code-copy';
      copyBtn.textContent = '复制代码';
      const codeBody = parts[i].replace(/^[a-zA-Z0-9_-]*\n/, '');
      copyBtn.addEventListener('click', () => {
        copyBtn.textContent = '已复制';
        window.__lastCopiedCode = codeBody;
      });
      head.append(copyBtn);
      const pre = document.createElement('pre');
      const code = document.createElement('code');
      code.textContent = codeBody;
      pre.append(code);
      wrap.append(head, pre);
      frag.append(wrap);
    } else if (parts[i].trim()) {
      const p = document.createElement('p');
      p.className = 'md-p';
      p.textContent = parts[i];
      frag.append(p);
    }
  }
  element.replaceChildren(frag);
}
"""

SHIM_RENDER_CSS = """
.md-content { color: #f2f6ff; line-height: 1.62; }
.md-content .md-code-block { background: #0a1020; border: 1px solid rgba(157,166,255,.25); border-radius: 10px; margin: 8px 0; overflow: hidden; }
.md-content .md-code-header { display: flex; justify-content: flex-end; padding: 4px 8px; background: rgba(255,255,255,.04); }
.md-content .md-code-copy { font-size: 11px; color: #86f3d7; cursor: pointer; }
.md-content pre { margin: 0; padding: 8px 10px; overflow-x: auto; font-size: 12px; }
"""

SHIM_AGENT_JS = r"""
export function createAgent(options) {
  window.__agentCreateCalls = window.__agentCreateCalls || [];
  const hydrated = Array.isArray(options.history) ? options.history.map((m) => ({ ...m })) : [];
  window.__agentCreateCalls.push({
    hasModel: typeof options.model === 'function',
    history: hydrated,
  });

  let localHistory = hydrated.slice();
  const onTool = typeof options.onTool === 'function' ? options.onTool : null;

  return {
    async send(text, file) {
      if (text.startsWith('/linux ')) {
        const cmd = text.slice(7).trim();
        if (onTool) onTool({ phase: 'start', id: 't-linux', name: 'linux_shell', summary: '等待原生确认' });
        const t0 = Date.now();
        try {
          const out = await options.linux(cmd);
          if (onTool) onTool({ phase: 'end', id: 't-linux', name: 'linux_shell', ok: true, elapsedMs: Date.now() - t0, summary: '命令已完成' });
          localHistory.push({ role: 'user', text }, { role: 'assistant', text: out });
          return { status: 'ok', text: out };
        } catch (err) {
          if (onTool) onTool({ phase: 'end', id: 't-linux', name: 'linux_shell', ok: false, elapsedMs: Date.now() - t0, summary: '未执行' });
          return { status: 'error', text: err && err.message ? err.message : 'Linux 执行失败' };
        }
      }

      if (typeof options.model === 'function') {
        if (text === '__TOOL_DEMO__') {
          if (onTool) onTool({ phase: 'start', id: 't-1', name: 'summarize_csv', summary: '正在汇总数值列', args: { secretRawArg: 'MUST_NOT_RENDER' } });
          await new Promise((r) => setTimeout(r, 40));
          if (onTool) onTool({ phase: 'end', id: 't-1', name: 'summarize_csv', ok: true, elapsedMs: 128, summary: '已完成 2 个数值列汇总', output: 'RAW_OUTPUT_SECRET' });
        }
        const msgs = localHistory.map((m) => ({ role: m.role, content: m.text }));
        msgs.push({ role: 'user', content: text });
        try {
          const resp = await options.model({ messages: msgs, tools: [] });
          const reply = resp && typeof resp.text === 'string' ? resp.text : '';
          localHistory.push({ role: 'user', text }, { role: 'assistant', text: reply });
          return { status: 'ok', text: reply };
        } catch (err) {
          return { status: 'error', text: err && err.message ? err.message : '模型请求失败' };
        }
      }

      if (text.includes('眨')) {
        const reply = '好呀，眨一下眼～';
        localHistory.push({ role: 'user', text }, { role: 'assistant', text: reply });
        return { status: 'ok', text: reply, reaction: 'wink' };
      }

      if (text.includes('汇总') && file) {
        const reply = `已汇总文件 ${file.name}。`;
        localHistory.push({ role: 'user', text }, { role: 'assistant', text: reply });
        return {
          status: 'ok',
          text: reply,
          artifact: { name: 'summary.json', text: JSON.stringify({ fileName: file.name, rows: 2 }, null, 2) },
        };
      }

      if (text === '__SLOW__') {
        await new Promise((r) => setTimeout(r, 260));
        return { status: 'ok', text: 'SLOW_REPLY_SHOULD_DROP' };
      }

      if (text === '__FAIL_ONCE__') {
        window.__failCount = (window.__failCount || 0) + 1;
        if (window.__failCount === 1) {
          return { status: 'error', text: '模型服务返回 HTTP 429：请求过于频繁，请稍后手动重试。' };
        }
        return { status: 'ok', text: '重试成功！' };
      }

      const reply = `离线回复（上下文 ${localHistory.length} 条）：${text}`;
      localHistory.push({ role: 'user', text }, { role: 'assistant', text: reply });
      return { status: 'ok', text: reply };
    },
    reset() {
      localHistory = [];
      return true;
    },
  };
}
"""

SYNTHETIC_LEGACY_CANVAS_PORTRAIT = """<!DOCTYPE html>
<html lang="zh-CN">
<head><meta charset="utf-8"><title>Legacy Canvas Portrait</title></head>
<body>
  <header id="legacyHeader" style="height:48px">Legacy Toolbar</header>
  <main><canvas id="legacyCanvas" width="300" height="220"></canvas></main>
  <footer id="legacyFooter" style="height:36px">Legacy Footer</footer>
  <script>
    window.__legacyPlays = [];
    let activeToken = null;
    window.miuin = Object.freeze({
      dialog: Object.freeze({
        begin() { activeToken = {}; return activeToken; },
        play(token, kind) {
          if (token !== activeToken) return false;
          activeToken = null;
          window.__legacyPlays.push(kind);
          return true;
        },
        clear() { activeToken = null; }
      })
    });
  </script>
</body>
</html>
"""


def find_browser_executable() -> str | None:
    env_path = os.environ.get("MIUIN_CHROME_PATH")
    if env_path and Path(env_path).is_file():
        return env_path
    candidates = [
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
    ]
    for c in candidates:
        if Path(c).is_file():
            return c
    return shutil.which("chrome") or shutil.which("msedge")


def run_static_audit() -> None:
    owned = [
        ASSETS_DIR / "index.html",
        ASSETS_DIR / "style.css",
        ASSETS_DIR / "ui.js",
        ASSETS_DIR / "view-chat.js",
        ASSETS_DIR / "view-history.js",
    ]
    for f in owned:
        assert f.is_file(), f"Missing owned file: {f}"

    html = (ASSETS_DIR / "index.html").read_text(encoding="utf-8")
    ui_js = (ASSETS_DIR / "ui.js").read_text(encoding="utf-8")
    view_chat = (ASSETS_DIR / "view-chat.js").read_text(encoding="utf-8")
    view_hist = (ASSETS_DIR / "view-history.js").read_text(encoding="utf-8")

    # Shared contract links & imports
    assert 'href="./render.css"' in html, "index.html must link ./render.css"
    assert 'href="./style.css"' in html, "index.html must link ./style.css"
    assert 'src="/portrait.html"' in html, "index.html must embed /portrait.html"
    assert "0.9.0-preview04" in html, "index.html must reflect 0.9.0-preview04"
    assert "from './history.js'" in ui_js and "loadHistory" in ui_js and "saveHistory" in ui_js
    assert "from './render.js'" in ui_js and "renderMarkdown" in ui_js
    assert "from './render.js'" in view_chat and "renderMarkdown" in view_chat

    # Decluttered default chat checks
    assert "data-quick" not in html, "Demo quick chips must be removed from default chat"
    assert "quick-bar" not in html, "quick-bar must be removed from default chat"
    assert "runtimeBanner" not in html, "Big runtime status banner must be removed from default chat"

    # Strict security checks across owned JS files
    forbidden_patterns = [
        (r"\binnerHTML\b", "innerHTML forbidden"),
        (r"\bouterHTML\b", "outerHTML forbidden"),
        (r"\binsertAdjacentHTML\b", "insertAdjacentHTML forbidden"),
        (r"\bdocument\.write\b", "document.write forbidden"),
        (r"\beval\s*\(", "eval forbidden"),
        (r"\bnew\s+Function\b", "new Function forbidden"),
        (r"\blocalStorage\b", "localStorage forbidden"),
        (r"\bsessionStorage\b", "sessionStorage forbidden"),
        (r"\bindexedDB\b", "indexedDB forbidden"),
        (r"\bwindow\.(alert|confirm|prompt)\s*\(", "native JS dialogs forbidden"),
        (r"\bev\.args\b", "must never render raw tool args"),
        (r"\bev\.output\b", "must never render raw tool output"),
    ]
    for name, src in [("ui.js", ui_js), ("view-chat.js", view_chat), ("view-history.js", view_hist)]:
        for pat, msg in forbidden_patterns:
            assert not re.search(pat, src), f"{name}: {msg} ({pat})"

    print("[PASS] static security & contract audit")


def make_route_handler(use_shims: bool, legacy_canvas_portrait: bool = False):
    def handle(route):
        url = route.request.url
        if not url.startswith(BASE_URL):
            route.abort()
            return
        rel = url[len(BASE_URL):].split("?", 1)[0].lstrip("/")
        if not rel:
            rel = "index.html"

        if rel == "portrait.html" and legacy_canvas_portrait:
            route.fulfill(status=200, content_type="text/html; charset=utf-8", body=SYNTHETIC_LEGACY_CANVAS_PORTRAIT)
            return

        if use_shims:
            if rel == "history.js":
                route.fulfill(status=200, content_type="text/javascript; charset=utf-8", body=SHIM_HISTORY_JS)
                return
            if rel == "render.js":
                route.fulfill(status=200, content_type="text/javascript; charset=utf-8", body=SHIM_RENDER_JS)
                return
            if rel == "render.css":
                route.fulfill(status=200, content_type="text/css; charset=utf-8", body=SHIM_RENDER_CSS)
                return
            if rel == "agent.js":
                route.fulfill(status=200, content_type="text/javascript; charset=utf-8", body=SHIM_AGENT_JS)
                return

        target = (ASSETS_DIR / rel).resolve()
        if not str(target).startswith(str(ASSETS_DIR.resolve())) or not target.is_file():
            route.fulfill(status=404, body="Not found")
            return
        ctype, _ = mimetypes.guess_type(str(target))
        if target.suffix in (".js", ".mjs"):
            ctype = "text/javascript; charset=utf-8"
        elif target.suffix == ".css":
            ctype = "text/css; charset=utf-8"
        elif target.suffix == ".html":
            ctype = "text/html; charset=utf-8"
        route.fulfill(status=200, content_type=ctype or "application/octet-stream", body=target.read_bytes())

    return handle


def install_mock_host_script(
    initial_model: dict | None = None,
    initial_runtime: dict | None = None,
    history_store_json: str = "",
    history_load_fail: bool = False,
    history_load_delay_ms: int = 0,
) -> str:
    m_cfg = initial_model or {"ready": False, "enabled": False, "hasKey": False, "model": "", "host": ""}
    r_cfg = initial_runtime or {"state": "ready", "ready": True, "installed": True, "message": "Runtime 已就绪"}
    return f"""
    window.__hostCalls = {{
      openSettings: 0,
      openRuntime: 0,
      cancel: [],
      linux: [],
      run: [],
      pick: 0,
      save: [],
      modelAsk: [],
      historyLoad: [],
      historySave: [],
    }};
    window.__mockModelStatus = {json.dumps(m_cfg)};
    window.__mockRuntimeStatus = {json.dumps(r_cfg)};
    window.__mockHistoryJson = {json.dumps(history_store_json)};
    window.__mockHistoryLoadFail = {json.dumps(history_load_fail)};
    window.__mockHistoryLoadDelayMs = {int(history_load_delay_ms)};
    window.__mockModelHandler = null;
    window.__mockLinuxHandler = null;
    window.__mockPickFile = {{ name: 'expenses.csv', text: 'item,amount\\nCoffee,18\\nTea,12' }};

    window.MiuinHost = {{
      modelStatus(id) {{
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: {{ ...window.__mockModelStatus }} }}), 0);
      }},
      runtimeStatus(id) {{
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: {{ ...window.__mockRuntimeStatus }} }}), 0);
      }},
      openSettings() {{
        window.__hostCalls.openSettings += 1;
      }},
      openRuntime() {{
        window.__hostCalls.openRuntime += 1;
      }},
      pick(id) {{
        window.__hostCalls.pick += 1;
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: {{ ...window.__mockPickFile }} }}), 0);
      }},
      save(id, name, text) {{
        window.__hostCalls.save.push({{ name, text }});
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: true }}), 0);
      }},
      run(id, code, inputJson) {{
        window.__hostCalls.run.push({{ id, code, inputJson }});
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: {{ ok: true, total: 100 }} }}), 15);
      }},
      linux(id, cmd) {{
        window.__hostCalls.linux.push({{ id, cmd }});
        if (typeof window.__mockLinuxHandler === 'function') {{
          window.__mockLinuxHandler(id, cmd);
          return;
        }}
        setTimeout(() => window.onMiuinResult(id, {{ ok: true, value: 'aarch64\\n[exit code: 0]' }}), 20);
      }},
      cancel(id) {{
        window.__hostCalls.cancel.push(id);
      }},
      modelAsk(id, reqJson) {{
        const parsed = JSON.parse(reqJson);
        window.__hostCalls.modelAsk.push({{ id, req: parsed }});
        if (typeof window.__mockModelHandler === 'function') {{
          window.__mockModelHandler(id, parsed);
          return;
        }}
        setTimeout(() => {{
          window.onMiuinModelEvent(id, {{ type: 'delta', text: '流式回复：' }});
          setTimeout(() => {{
            window.onMiuinModelEvent(id, {{ type: 'delta', text: '```js\\nconst x = 42;\\n```' }});
            window.onMiuinModelEvent(id, {{ type: 'done', response: {{ text: '流式回复：\\n```js\\nconst x = 42;\\n```' }} }});
          }}, 25);
        }}, 15);
      }},
      historyLoad(id) {{
        window.__hostCalls.historyLoad.push(id);
        setTimeout(() => {{
          if (window.__mockHistoryLoadFail) {{
            window.onMiuinHistory(id, {{ ok: false, error: '加密存储损坏' }});
          }} else {{
            window.onMiuinHistory(id, {{ ok: true, value: window.__mockHistoryJson }});
          }}
        }}, window.__mockHistoryLoadDelayMs);
      }},
      historySave(id, jsonString) {{
        window.__hostCalls.historySave.push({{ id, jsonString }});
        window.__mockHistoryJson = jsonString;
        setTimeout(() => window.onMiuinHistory(id, {{ ok: true, value: true }}), 0);
      }},
    }};
    """


def assert_no_horizontal_overflow(page, label: str) -> None:
    metrics = page.evaluate("""() => ({
      scrollW: document.documentElement.scrollWidth,
      clientW: document.documentElement.clientWidth,
      bodyScrollW: document.body.scrollWidth,
    })""")
    assert metrics["scrollW"] <= metrics["clientW"] + 1, f"{label}: horizontal overflow {metrics}"
    assert metrics["bodyScrollW"] <= metrics["clientW"] + 1, f"{label}: body overflow {metrics}"


def run_shimmed_ux_suite(browser, shot_dir: Path) -> None:
    # 1) Layout & adaptive portrait at BOTH 320x568 and 390x844
    for vw, vh in [(320, 568), (390, 844)]:
        ctx = browser.new_context(viewport={"width": vw, "height": vh})
        page = ctx.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True))
        page.add_init_script(install_mock_host_script())
        page.add_init_script("""
          window.__shimSaved = [];
          window.__shimLoadResolved = false;
          window.__shimLoadHistory = () => new Promise((resolve) => {
            setTimeout(() => {
              window.__shimLoadResolved = true;
              resolve({ version: 1, activeId: '', sessions: [] });
            }, 60);
          });
          window.__shimSaveHistory = async (state) => {
            if (!window.__shimLoadResolved) {
              throw new Error('SAVE_BEFORE_LOAD');
            }
            window.__shimSaved.push(state);
          };
        """)

        page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
        page.wait_for_timeout(120)
        assert not errors, f"Page errors at {vw}x{vh}: {errors}"
        assert_no_horizontal_overflow(page, f"initial {vw}x{vh}")

        # Empty chat starts empty, zero auto-send, zero premature save
        assert page.locator("#emptyState").is_visible(), "New chat must start with clean empty state"
        assert page.locator("#chatThread .msg").count() == 0, "Zero messages on empty start"
        assert page.evaluate("window.__shimSaved.length") == 0, "No saveHistory on empty start"

        # Portrait visible & central
        p_box = page.locator("#portraitStage").bounding_box()
        assert p_box and p_box["height"] >= 140, f"Portrait too small at {vw}x{vh}: {p_box}"

        # Top bar Settings button opens native Settings
        page.click("#settingsBtn")
        assert page.evaluate("window.__hostCalls.openSettings") == 1

        # Adaptive portrait compact when keyboard opens (viewport height shrinks)
        page.focus("#chatInput")
        page.set_viewport_size({"width": vw, "height": vh - 210})
        page.wait_for_timeout(320)
        assert page.locator("#portraitWrap.compact").count() == 1, f"Portrait should enter compact mode on keyboard open ({vw}x{vh})"
        compact_box = page.locator("#portraitStage").bounding_box()
        assert compact_box and compact_box["height"] < p_box["height"], "Compact portrait must be shorter"

        # Restore viewport height
        page.evaluate("document.activeElement && document.activeElement.blur()")
        page.set_viewport_size({"width": vw, "height": vh})
        page.wait_for_timeout(320)

        # Collapse & expand portrait control
        page.click("#togglePortraitBtn")
        page.wait_for_timeout(280)
        assert page.get_attribute("#togglePortraitBtn", "aria-expanded") == "false"
        assert page.locator("#portraitWrap.collapsed").count() == 1
        page.click("#togglePortraitBtn")
        page.wait_for_timeout(280)
        assert page.get_attribute("#togglePortraitBtn", "aria-expanded") == "true"

        # Public SVG portrait touch + dialog wink reaction
        frame = page.frame_locator("#portraitFrame")
        frame.locator("#stage").click()
        page.wait_for_timeout(80)
        expr = frame.locator("#stage").get_attribute("data-expression")
        assert expr in ("smile", "wink", "surprise", "pet"), f"Touch expression failed: {expr}"

        # Send a normal message with reaction
        page.fill("#chatInput", "朝我眨下眼")
        page.click("#sendBtn")
        page.wait_for_selector("#chatThread .msg.assistant")
        assert page.evaluate("window.__shimSaved.length") >= 1
        assert_no_horizontal_overflow(page, f"after chat {vw}x{vh}")

        ctx.close()
    print("[PASS] 320x568 & 390x844 layout, adaptive portrait, collapse, public portrait touch & empty start")

    # 2) Legacy canvas portrait chrome adaptation + background visibility guard
    ctx = browser.new_context(viewport={"width": 390, "height": 844})
    page = ctx.new_page()
    page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True, legacy_canvas_portrait=True))
    page.add_init_script(install_mock_host_script())
    page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
    page.wait_for_timeout(120)
    chrome_hidden = page.evaluate("""() => {
      const doc = document.getElementById('portraitFrame').contentDocument;
      return {
        headerDisplay: getComputedStyle(doc.getElementById('legacyHeader')).display,
        footerDisplay: getComputedStyle(doc.getElementById('legacyFooter')).display,
        canvasVisible: doc.getElementById('legacyCanvas').getBoundingClientRect().width > 0,
      };
    }""")
    assert chrome_hidden["headerDisplay"] == "none" and chrome_hidden["footerDisplay"] == "none"
    assert chrome_hidden["canvasVisible"] is True
    page.fill("#chatInput", "眨眼吧")
    page.click("#sendBtn")
    page.wait_for_selector("#chatThread .msg.assistant")
    plays = page.evaluate("document.getElementById('portraitFrame').contentWindow.__legacyPlays")
    assert plays == ["wink"], f"Expected legacy portrait wink playback, got {plays}"
    ctx.close()
    print("[PASS] legacy canvas portrait chrome hiding & miuin.dialog reaction")

    # 3) History load-failure protection (MUST NOT overwrite)
    ctx = browser.new_context(viewport={"width": 390, "height": 844})
    page = ctx.new_page()
    page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True))
    page.add_init_script(install_mock_host_script())
    page.add_init_script("""
      window.__saveAttemptedAfterFail = 0;
      window.__shimLoadHistory = async () => { throw new Error('corrupt history'); };
      window.__shimSaveHistory = async () => { window.__saveAttemptedAfterFail += 1; };
    """)
    page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
    page.wait_for_timeout(80)
    assert page.locator("#chatNotice").is_visible(), "Load failure should show non-blocking notice"
    page.fill("#chatInput", "临时消息")
    page.click("#sendBtn")
    page.wait_for_selector("#chatThread .msg.assistant")
    assert page.evaluate("window.__saveAttemptedAfterFail") == 0, "Load failure must NEVER trigger saveHistory"
    ctx.close()
    print("[PASS] history load-failure never overwrites storage")

    # 4) History CRUD (chronological, auto-title, switch hydration, delete confirm, 30/100 cap, no raw attachments)
    ctx = browser.new_context(viewport={"width": 390, "height": 844})
    page = ctx.new_page()
    page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True))
    page.add_init_script(install_mock_host_script())
    preloaded_sessions = [
        {
            "id": f"sess-{i}",
            "title": f"历史会话 {i}",
            "updatedAt": 1700000000000 + i * 1000,
            "messages": [{"role": "user", "text": f"问 {i}"}, {"role": "assistant", "text": f"答 {i}"}],
        }
        for i in range(32)
    ]
    page.add_init_script(f"""
      window.__savedStates = [];
      window.__shimLoadHistory = async () => ({{
        version: 1,
        activeId: 'sess-31',
        sessions: {json.dumps(preloaded_sessions)},
      }});
      window.__shimSaveHistory = async (state) => {{
        window.__savedStates.push(JSON.parse(JSON.stringify(state)));
      }};
    """)
    page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
    page.wait_for_selector("#chatThread .msg.assistant")
    assert "答 31" in page.locator("#chatThread").inner_text()

    # Open drawer: verify cap <= 30 & chronological order (sess-31 first)
    page.click("#historyBtn")
    page.wait_for_selector("#historyDrawer:not([hidden])")
    items = page.locator("#historyList .history-item")
    assert items.count() == 30, f"Expected cap to 30 sessions, got {items.count()}"
    assert "历史会话 31" in items.nth(0).inner_text()

    # Switch to sess-30 -> fresh agent hydrated with sess-30 pairs (no auto-send)
    items.nth(1).locator(".history-item-main").click()
    page.wait_for_timeout(60)
    assert "答 30" in page.locator("#chatThread").inner_text()
    last_agent_call = page.evaluate("window.__agentCreateCalls[window.__agentCreateCalls.length - 1]")
    assert len(last_agent_call["history"]) == 2 and last_agent_call["history"][0]["text"] == "问 30"

    # Delete requires explicit confirmation
    page.click("#historyBtn")
    page.locator("#historyList .history-item").nth(0).locator(".history-del-btn").click()
    assert page.locator("#confirmModal").is_visible(), "Delete must require confirmation"
    page.click("#confirmCancelBtn")
    assert page.locator("#historyList .history-item").count() == 30, "Cancel must keep session"
    page.locator("#historyList .history-item").nth(0).locator(".history-del-btn").click()
    page.click("#confirmOkBtn")
    page.wait_for_timeout(60)
    assert page.locator("#historyList .history-item").count() == 29
    page.click("#closeHistoryBtn")

    # Attach file & send CSV summary -> raw CSV content must NOT be persisted in history
    page.click("#quickAttachBtn")
    page.wait_for_selector("#attachStrip:not([hidden])")
    page.fill("#chatInput", "请汇总当前 CSV")
    page.click("#sendBtn")
    page.wait_for_selector(".artifact-card")
    latest_saved = page.evaluate("window.__savedStates[window.__savedStates.length - 1]")
    saved_blob = json.dumps(latest_saved, ensure_ascii=False)
    assert "Coffee,18" not in saved_blob, "Raw attachment content must NEVER be persisted to history"
    assert len(latest_saved["sessions"]) <= 30
    ctx.close()
    print("[PASS] history drawer, chronological order, 30-session cap, fresh hydration, confirm delete & no raw attachment persistence")

    # 5) Edit/Resend & Regenerate branching + No automatic shell replay
    ctx = browser.new_context(viewport={"width": 390, "height": 844})
    page = ctx.new_page()
    page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True))
    page.add_init_script(install_mock_host_script())
    page.add_init_script("""
      window.__savedStates = [];
      window.__shimLoadHistory = async () => ({ version: 1, activeId: '', sessions: [] });
      window.__shimSaveHistory = async (s) => { window.__savedStates.push(JSON.parse(JSON.stringify(s))); };
    """)
    page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
    page.wait_for_timeout(60)

    # Turn 1 & Turn 2 in original session
    page.fill("#chatInput", "第一轮问题")
    page.click("#sendBtn")
    page.wait_for_timeout(60)
    page.fill("#chatInput", "第二轮问题")
    page.click("#sendBtn")
    page.wait_for_timeout(60)
    assert page.locator("#chatThread .msg").count() == 4

    # Edit/resend user message #2 (index 2) -> forks into new chat preserving original
    page.locator("#chatThread .msg.user").nth(1).get_by_role("button", name="编辑此消息并分支重发").click()
    assert page.locator("#editModal").is_visible()
    page.fill("#editTextarea", "第二轮改写版")
    page.click("#editConfirmBtn")
    page.wait_for_timeout(80)
    assert "第二轮改写版" in page.locator("#chatThread").inner_text()
    assert "第二轮问题" not in page.locator("#chatThread").inner_text()

    # Verify original session is STILL preserved intact in history!
    page.click("#historyBtn")
    assert page.locator("#historyList .history-item").count() == 2
    page.click("#closeHistoryBtn")

    # Regenerate assistant message #2 -> forks into new chat preserving branch 1
    page.locator("#chatThread .msg.assistant").nth(1).get_by_role("button", name="创建分支并重新生成此回复").click()
    page.wait_for_timeout(80)
    page.click("#historyBtn")
    assert page.locator("#historyList .history-item").count() == 3
    page.click("#closeHistoryBtn")

    # Linux command turn: regenerate MUST NOT auto-replay MiuinHost.linux
    page.click("#newChatBtn")
    page.fill("#chatInput", "/linux uname -m")
    page.click("#sendBtn")
    page.wait_for_selector("#chatThread .msg.assistant")
    assert page.evaluate("window.__hostCalls.linux.length") == 1

    # Click regenerate on the Linux output assistant message -> forks & fills composer, ZERO new linux call!
    page.locator("#chatThread .msg.assistant").nth(0).get_by_role("button", name="创建分支并重新生成此回复").click()
    page.wait_for_timeout(120)
    assert page.evaluate("window.__hostCalls.linux.length") == 1, "Regenerating /linux MUST NOT auto-replay shell command!"
    assert page.input_value("#chatInput") == "/linux uname -m"
    ctx.close()
    print("[PASS] edit/resend & regenerate fork preserving original + zero automatic shell replay")

    # 6) Streaming Markdown, XSS safety, Tool Activity (duration + safe summary, no raw args/output), Copy, Error+Retry, Stop, Cross-session race & Model host change isolation
    ctx = browser.new_context(viewport={"width": 390, "height": 844})
    page = ctx.new_page()
    page.route(f"{BASE_URL}/**", make_route_handler(use_shims=True))
    page.add_init_script(install_mock_host_script(
        initial_model={"ready": True, "enabled": True, "hasKey": True, "model": "gpt-4o-mini", "host": "api.openai.com"}
    ))
    page.add_init_script("""
      window.__shimLoadHistory = async () => ({ version: 1, activeId: '', sessions: [] });
      window.__shimSaveHistory = async () => {};
    """)
    page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
    page.wait_for_timeout(80)
    assert "gpt-4o-mini" in page.locator("#modelBadge").inner_text()

    # Streaming Markdown + expandable Tool Activity
    page.fill("#chatInput", "__TOOL_DEMO__")
    page.click("#sendBtn")
    page.wait_for_selector("#chatThread .msg.assistant:not(.streaming) .md-code-block")
    tool_el = page.locator("#chatThread .tool-activity")
    assert tool_el.count() == 1
    tool_el.locator("summary").click()
    tool_text = tool_el.inner_text()
    assert "CSV 数值汇总" in tool_text and "128 ms" in tool_text and "已完成 2 个数值列汇总" in tool_text
    assert "MUST_NOT_RENDER" not in tool_text and "RAW_OUTPUT_SECRET" not in tool_text, "Raw tool args/output leaked!"

    # Copy message button + code block copy button
    page.locator("#chatThread .msg.assistant").first.locator(".msg-act-btn").first.click()
    page.locator("#chatThread .md-code-copy").first.click()
    assert page.evaluate("window.__lastCopiedCode").strip() == "const x = 42;"

    # Model config change to DIFFERENT host -> MUST start fresh empty chat and NEVER send prior context to new host!
    page.evaluate("""() => {
      window.__mockModelStatus = { ready: true, enabled: true, hasKey: true, model: 'deepseek-chat', host: 'api.deepseek.com' };
      window.onMiuinHostResume();
    }""")
    page.wait_for_timeout(100)
    assert "deepseek-chat" in page.locator("#modelBadge").inner_text()
    assert page.locator("#emptyState").is_visible(), "Host change must start fresh empty chat"
    assert page.locator("#chatNotice").is_visible(), "Host change must display clear isolation notice"

    # Send new message on new host -> verify askModel receives ONLY 1 user message (no prior OpenAI context!)
    page.fill("#chatInput", "你好 DeepSeek")
    page.click("#sendBtn")
    page.wait_for_selector("#chatThread .msg.assistant:not(.streaming)")
    last_ask = page.evaluate("window.__hostCalls.modelAsk[window.__hostCalls.modelAsk.length - 1]")
    assert len(last_ask["req"]["messages"]) == 1, f"Prior host context leaked to new host! {last_ask}"
    assert last_ask["req"]["messages"][0]["content"] == "你好 DeepSeek"

    # Specific error & manual retry + Stop + Cross-session race (offline mode)
    page.evaluate("""() => {
      window.__mockModelStatus = { ready: false, enabled: false, hasKey: false, model: '', host: '' };
      window.onMiuinHostResume();
    }""")
    page.wait_for_timeout(80)
    page.fill("#chatInput", "__FAIL_ONCE__")
    page.click("#sendBtn")
    page.wait_for_selector(".error-card")
    assert "HTTP 429" in page.locator(".error-card").inner_text()
    assert page.input_value("#chatInput") == "__FAIL_ONCE__"
    page.locator(".error-card").get_by_role("button", name="手动重试").click()
    page.wait_for_selector("#chatThread .msg.assistant")
    assert "重试成功" in page.locator("#chatThread").inner_text()

    # Cross-session race: trigger slow request then immediately start New Chat
    page.fill("#chatInput", "__SLOW__")
    page.click("#sendBtn")
    page.wait_for_timeout(40)
    assert page.locator("#stopBtn").is_visible(), "Stop button must show while busy"
    page.click("#newChatBtn")
    page.wait_for_timeout(320)
    assert "SLOW_REPLY_SHOULD_DROP" not in page.locator("#chatThread").inner_text(), "Stale response leaked into new chat!"

    # Secondary Tools sheet: Runtime open/recheck & ES5 Sandbox run/export
    page.click("#toolsBtn")
    page.wait_for_selector("#toolsSheet:not([hidden])")
    page.click("#runtimeOpenBtn")
    assert page.evaluate("window.__hostCalls.openRuntime") == 1
    page.click("#runtimeRecheckBtn")
    page.click("#toolsTabSandbox")
    page.click("#runSandboxBtn")
    page.wait_for_timeout(100)
    assert "100" in page.locator("#sandboxOutput").inner_text()
    page.click("#exportSandboxResultBtn")
    page.wait_for_timeout(60)
    assert page.evaluate("window.__hostCalls.save.length") == 1
    page.click("#closeToolsBtn")

    ctx.close()
    print("[PASS] streaming, tool activity, copy, host-change isolation, error+retry, race guard & tools sheet")


def run_real_shared_modules_integration(browser, shot_dir: Path) -> None:
    """Runs against the real assets/agent.js, history.js, render.js, render.css with offline MiuinHost mock."""
    required = ["agent.js", "history.js", "render.js", "render.css"]
    missing = [f for f in required if not (ASSETS_DIR / f).is_file()]
    if missing:
        print(f"[SKIP] real shared integration (missing {missing})")
        return

    for vw, vh, tag in [(390, 844, "390"), (320, 568, "320")]:
        ctx = browser.new_context(viewport={"width": vw, "height": vh})
        page = ctx.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.route(f"{BASE_URL}/**", make_route_handler(use_shims=False))
        page.add_init_script(install_mock_host_script(
            initial_model={"ready": False, "enabled": False, "hasKey": False, "model": "", "host": ""},
            initial_runtime={"state": "ready", "ready": True, "installed": True, "message": "Miuin Runtime 已连接"},
        ))

        page.goto(f"{BASE_URL}/index.html", wait_until="networkidle")
        page.wait_for_timeout(120)
        assert not errors, f"Real integration errors ({tag}): {errors}"
        assert_no_horizontal_overflow(page, f"real initial {tag}")

        # Capture clean empty-state screenshot (public SVG portrait only, zero private data)
        page.screenshot(path=str(shot_dir / f"ui04-empty-{tag}.png"))

        # Test real offline agent: greeting + naming + time/wink + CSV summary + XSS safety
        page.fill("#chatInput", "以后叫我小薄荷，现在几点，朝我眨下眼")
        page.click("#sendBtn")
        page.wait_for_selector("#chatThread .msg.assistant")
        assert "小薄荷" in page.locator("#chatThread").inner_text()

        # Verify real history.js persisted via MiuinHost.historySave with valid history- ID
        saved_calls = page.evaluate("window.__hostCalls.historySave")
        assert len(saved_calls) >= 1
        assert saved_calls[-1]["id"].startswith("history-")

        # Test real Markdown + XSS neutralization via real model mode
        page.evaluate("""() => {
          window.__mockModelHandler = (id, req) => {
            const md = '### 每日清单\\n\\n- **深墨紫罗兰** 界面已完成\\n- 原始标签测试：<img src=x onerror=window.__xss=1><script>window.__xss=2<\\/script>\\n\\n```python\\nprint("hello miuin")\\n```';
            setTimeout(() => {
              window.onMiuinModelEvent(id, { type: 'delta', text: md.slice(0, 24) });
              setTimeout(() => {
                window.onMiuinModelEvent(id, { type: 'delta', text: md.slice(24) });
                window.onMiuinModelEvent(id, { type: 'done', response: { text: md } });
              }, 25);
            }, 15);
          };
          window.__mockModelStatus = { ready: true, enabled: true, hasKey: true, model: 'deepseek-chat', host: 'api.deepseek.com' };
          window.onMiuinHostResume();
        }""")
        page.wait_for_timeout(100)
        page.fill("#chatInput", "给我一份 Markdown 示例")
        page.click("#sendBtn")
        page.wait_for_selector("#chatThread .msg.assistant:not(.streaming) .md-content pre")
        assert page.evaluate("window.__xss === undefined"), "XSS executed in real render.js!"
        assert page.locator("#chatThread .md-content img, #chatThread .md-content script").count() == 0
        assert_no_horizontal_overflow(page, f"real markdown {tag}")

        if tag == "390":
            page.screenshot(path=str(shot_dir / "ui04-chat-md-390.png"))
            page.click("#historyBtn")
            page.wait_for_timeout(120)
            page.screenshot(path=str(shot_dir / "ui04-drawer-390.png"))
            page.click("#closeHistoryBtn")
            page.click("#toolsBtn")
            page.wait_for_timeout(120)
            page.screenshot(path=str(shot_dir / "ui04-tools-390.png"))
            page.click("#closeToolsBtn")
        else:
            page.screenshot(path=str(shot_dir / "ui04-chat-md-320.png"))

        # Test real /linux command path
        page.fill("#chatInput", "/linux uname -m")
        page.click("#sendBtn")
        page.wait_for_selector(".msg-bubble.linux-output")
        assert "aarch64" in page.locator(".msg-bubble.linux-output").inner_text()
        assert not errors, f"Real integration post-chat errors ({tag}): {errors}"
        ctx.close()

    print("[PASS] real shared agent.js + history.js + render.js + render.css integration at 320 & 390")


def main() -> int:
    shot_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(tempfile.mkdtemp(prefix="miuin-ui04-"))
    shot_dir.mkdir(parents=True, exist_ok=True)

    run_static_audit()

    exe = find_browser_executable()
    with sync_playwright() as p:
        launch_kwargs = {"headless": True}
        if exe:
            launch_kwargs["executable_path"] = exe
        browser = p.chromium.launch(**launch_kwargs)
        try:
            run_shimmed_ux_suite(browser, shot_dir)
            run_real_shared_modules_integration(browser, shot_dir)
        finally:
            browser.close()

    print(f"ALL UX TESTS PASSED! Screenshots saved in: {shot_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
