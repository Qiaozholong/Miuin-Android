# Miuin Android 0.9.0-preview01 — 手机界面、JS 桥与公开版立绘说明（UI.md）

## 1. 交付文件范围

| 文件 | 职责 |
|---|---|
| `assets/index.html` | 中文移动优先入口页，包含顶栏（`离线 Mock` 标识、收起立绘、重置）、同源立绘 iframe（`/portrait.html`）、`对话 · Mock` / `沙盒 · ES5` 双工作区及纯文本放大预览弹窗 |
| `assets/style.css` | 蓝紫薄荷色移动优先样式，适配窄屏（`320×568`）与常规手机（`390×844`），支持安全区 `env(safe-area-inset-*)` 与立绘收起 |
| `assets/bridge.js` | 原生宿主桥接适配器（ESM），严格仅通过 `window.MiuinHost` 与 `window.onMiuinResult` 通信，导出 `run(code, input)`、`pick()`、`save(name, text)`、`cancel()` 等接口 |
| `assets/ui.js` | 前端交互控制器（ESM），对接 `assets/agent.js` 的 `createAgent({ run })`、桥接模块及立绘 `miuin.dialog` 协议，处理后台动作过期与会话重置 |
| `assets/portrait.html` | 公开版独立原创 SVG 柔和矢量人像，支持轻触/轻抚互动、视线跟随、自然眨眼，并实现与私有完整立绘一致的 `window.miuin.dialog` 接口 |
| `tests/ui/test_ui.py` | 基于 Python Playwright + 本机 Chrome 的自动化验证脚本（覆盖布局、交互、安全审计、私有立绘兼容、宿主缺失降级及真实 `agent.js` 联调） |

---

## 2. 接口与协议约定

### 2.1 JS 桥接模块（`assets/bridge.js`）

- 导出异步函数：
  - `run(code, input)`：校验 `code`（UTF-8 `≤ 8 KiB`）与序列化后的 `inputJson`（UTF-8 `≤ 64 KiB`），生成符合 `^[A-Za-z0-9_-]{1,64}$` 的请求 `id`，调用 `window.MiuinHost.run(id, code, inputJson)`，返回宿主回调中已解析的 JSON 值；失败时抛出含安全中文提示的 `Error`。
  - `pick()`：调用 `window.MiuinHost.pick(id)`，校验返回 `{ name, text }` 且 UTF-8 `≤ 64 KiB`。
  - `save(name, text)`：清理文件名非法字符并校验文本 `≤ 64 KiB`，调用 `window.MiuinHost.save(id, safeName, text)`，返回 `boolean`。
  - `cancel(targetId?)`：同步调用 `window.MiuinHost.cancel(id)` 并立即将对应 pending `run` Promise 置为已取消，避免宿主终止隔离进程后不回调导致界面卡死；迟到回调会被忽略。
- 辅助导出：`isHostAvailable()`、`LIMITS`、`utf8ByteLength(text)`、`getPendingRunCount()`。
- **安全约束**：绝不使用 `eval`、`new Function` 或在 WebView 内执行用户脚本；当 `window.MiuinHost` 不存在时直接返回安全中文错误，绝不伪造结果。

### 2.2 对话与 Agent 协作（`assets/ui.js` ↔ `assets/agent.js`）

- 通过 `createAgent({ run })` 创建仅内存会话实例（零持久化，不使用 `localStorage` / `sessionStorage` / `indexedDB`）。
- 快捷体验按钮直接发送约定的中文提示词：
  - `现在几点，眨下眼`
  - `汇总示例 CSV`
  - `汇总当前 CSV`
- 所有用户消息、助手回复、导入文件预览、成果卡片（如 `summary.json`）及沙盒输出一律使用 `textContent` 纯文本渲染，杜绝 HTML 注入。
- 发送失败或取消时：移除乐观用户气泡、**保留输入框原文**、不触发立绘表情，便于修改或重试。
- 支持通过 `pick()` 导入 UTF-8 CSV/TXT/JSON、预览或移除文件，以及通过 `save()` 导出助手成果与沙盒结果。

### 2.3 立绘协议与后台过期处理（`assets/portrait.html` / 私有立绘兼容）

- 顶栏下方通过同源 `<iframe src="/portrait.html">` 挂载立绘；构建时可用私有完整立绘替换 `portrait.html`（不入库）。
- 若同源可选立绘自带顶层 `<header>` / `<footer>` 控件栏与 `<main><canvas>` 结构，`assets/ui.js` 在 iframe 加载后自动注入最小内嵌样式（仅隐藏原有 `<header>` / `<footer>` 并让 `<main>` 占满 iframe、触发 `resize`），保留原有触摸、WebGL2 画布与事件仲裁；公开版 SVG 立绘不含该结构，完全不受影响。
- `assets/ui.js` **仅调用**约定的 `contentWindow.miuin.dialog` 三个方法：`begin()`、`play(ticket, kind)`（`kind` 仅限 `'wink' | 'smile' | 'surprise'`）、`clear()`，不依赖任何额外私有属性或调试方法。
- 后台过期与重置保护：
  - 监听 `visibilitychange`（`document.hidden`）与 `pagehide`：宿主与立绘各自递增生命周期 epoch、清空挂起 ticket 并调用 `dialog.clear()`；请求在后台完成后，回复文本仍可展示，但过期的立绘动作不会再播放。
  - 点击「重置」时调用同步 `agent.reset()`：若返回 `false`（请求进行中），提示先取消或等待完成而不破坏现场；若返回 `true`，递增会话 epoch、丢弃迟到响应、清空聊天区并调用 `dialog.clear()`。
- 公开版立绘 (`assets/portrait.html`) 全部由原创柔和 SVG 路径构成，不复制原版立绘或第三方素材，支持点击头部（微笑）、脸颊（眨眼）、领结（惊讶）、轻抚头部拖动与视线跟随，且触摸优先级高于对话动作。

### 2.4 沙盒工作区

- 提供可编辑 ES5 函数体（参数 `input`，显式 `return`）与输入 JSON 编辑区，实时显示 UTF-8 字节计数与超限提示。
- 内置示例：`数组求和 (reduce)`、`数值列汇总`、`文本行统计`，以及将当前已导入文件转为 JSON 的「填入当前文件」快捷按钮。
- 支持运行、取消运行、客户端 JSON 语法与字节上限校验、结果格式化预览、放大查看及自定义文件名保存导出。

---

## 3. 本地测试运行方法

测试脚本位于 `tests/ui/test_ui.py`，通过 Playwright 路由拦截模拟 Android WebView 的离线 `https://miuin.local/` 域名，并拦截外网请求（出现任何外部请求即失败）；当 `assets/agent.js` 缺失时仅在测试拦截器内提供约定模拟实现，存在时同时执行真实 `assets/agent.js` 端到端集成测试。

在项目根目录运行：

```powershell
python tests/ui/test_ui.py [screenshot_output_dir]
```

可通过环境变量指定本机工具路径：
- `MIUIN_CHROME_PATH`（可选，未设置时自动查找系统 Chrome）
- `MIUIN_NODE_PATH`（可选，未设置时自动查找系统 `node`）

未传入截图目录参数时，验证截图默认写入系统临时目录。
