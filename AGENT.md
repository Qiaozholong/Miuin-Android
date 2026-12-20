# Miuin Android 0.9.0-preview01 · Agent 核心与数据处理说明

本模块实现纯离线 Mock Agent 核心、会话工具调用协议与隔离沙盒 CSV 数值列汇总，仅依赖标准 ESM，零外部依赖，兼容 Android WebView（`https://miuin.local/`）与 Node 26。

## 目录与文件

- `assets/core/`：复用自 Miuin 0.8.0-beta `miuin-harness/src/core/` 的纯标准 ESM 会话内核（路径自洽，`.js` 扩展名确保 WebView MIME 兼容）：
  - `assets/core/index.js`：统一导出入口
  - `assets/core/session.js`：单会话内存历史（默认最多保留 8 轮）、忙锁、`reset()`
  - `assets/core/loop.js`：模型/工具调用轮次循环、工具结果配对、`beforeTool` / `afterTool` 钩子
  - `assets/core/registry.js`：显式内存工具注册表与参数校验（隐藏 `execute`/`validate`）
  - `assets/core/protocol.js`：协议校验、深拷贝、错误脱敏
  - `assets/core/usage.js`：调用计数统计
- `assets/agent.js`：离线 Mock Agent、工具注册（`request_reaction` / `summarize_csv` / `get_local_hour`）、固定可信 ES5 CSV 汇总脚本与内置示例数据。
- `tests/agent/`：Node 26 离线合成测试（无需 `package.json`）。
- `LICENSE.harness`、`LICENSE.upstream`：保留 `miuin-harness` 与上游 `QiaoZhoLong/mini-harness`（0.16.2）的 MIT 许可及上游声明。

## 接口约定

```js
import { createAgent } from './agent.js';

const agent = createAgent({ run });
const result = await agent.send(text, file); // file: null | { name: string, text: string }
const ok = agent.reset(); // 同步返回 boolean（处理中返回 false）
```

### 参数与返回值

- `run(code, input)`：由 `assets/bridge.js` 提供，异步调用 `MiuinHost.run` 在隔离 JS 沙盒执行 ES5 函数体，返回已解析的 JSON 值；失败或取消时抛错。
- `send(text, file)` 返回：
  - 成功：`{ status: 'ok', text, reaction?: 'wink' | 'smile' | 'surprise', artifact?: { name: 'summary.json', text } }`
  - 忙：`{ status: 'busy', text }`
  - 失败/取消：`{ status: 'error', text }`（失败时不返回 `reaction` 与 `artifact`，且不提交当前轮次到会话历史，可直接重试）
- `reset()`：同步清空当前内存会话与称呼上下文；若正在处理 `send()` 则返回 `false` 且不破坏进行中的状态，空闲时返回 `true`。
- 附加只读导出（供 UI 或测试按需读取）：`AGENT_HINTS`、`SAMPLE_CSV`、`CSV_SUMMARY_SCRIPT`、`REACTION_KINDS`、`LIMITS`、`utf8ByteLength`。

## UI 触发命令与文案建议

### 欢迎文案与引导

- 欢迎提示（`AGENT_HINTS.welcomeText`）：
  > 嗨，我是 Miuin（离线尝鲜版）。可以问我现在几点、让我微笑/惊讶/眨眼，导入 CSV 后发「汇总当前 CSV」，没文件也能发「用示例数据汇总」体验。
- 输入框占位（`AGENT_HINTS.placeholder`）：
  > 试试说：现在几点 / 朝我眨下眼 / 汇总当前 CSV / 用示例数据汇总

### 触发命令一览

| 能力 | 推荐触发词 / 快捷按钮 | 注册工具与参数 | 行为与结果 |
| --- | --- | --- | --- |
| 问本机时间 | `现在几点？`、`现在几点，眨下眼`、`现在适合休息吗` | `get_local_hour({})` | 返回本机小时（0–23） |
| 表情提议 | `笑一笑吧` / `微笑`、`露出惊讶的表情` / `惊讶`、`朝我眨下眼` / `眨眼` | `request_reaction({ kind })` | 返回 `reaction: 'smile' \| 'surprise' \| 'wink'` |
| 汇总当前导入 CSV | `汇总当前 CSV`、`汇总 CSV`、`统计数值列` | `summarize_csv({ source: 'file' })` | 将当前 `file` 经 `input` 送入隔离沙盒，返回文字汇总与 `summary.json`；未导入文件时不调用沙盒并引导导入或体验示例 |
| 无文件体验内置示例 | `用示例数据汇总`、`汇总示例 CSV`、`示例数据`、`体验示例` | `summarize_csv({ source: 'sample' })` | 使用内置 `sample-expenses.csv` 走真实沙盒 `run`，返回文字汇总与 `summary.json` |
| 当次会话称呼 | `叫我小乔`、`我叫什么` | 纯内存会话上下文（最多 8 轮） | 仅当前内存有效，`reset()` 后立即清空 |

支持同轮组合（例如 `现在几点，眨下眼` 或 `现在几点？朝我微笑并汇总当前 CSV`），所有工具均经过会话注册表与参数校验。

### 内置示例数据（`SAMPLE_CSV`）

- 文件名：`sample-expenses.csv`
- 内容包含 4 行数据、4 列（含引号包裹的逗号字段与小数）：
  - `数量`：4 项，合计 `8`，均值 `2`，最小 `1`，最大 `3`
  - `金额`：4 项，合计 `210`，均值 `52.5`，最小 `28.5`，最大 `72`

## 沙盒脚本与 CSV 处理规则

- **固定可信 ES5 脚本**：`CSV_SUMMARY_SCRIPT` 为常量字符串（≤ 8 KiB UTF-8），仅使用 ES5 语法（`var`、`function`、`Array.prototype.map`/`reduce`），显式 `return` 纯 JSON 对象。
- **严禁拼接输入**：CSV 文件名与正文始终通过 `run(CSV_SUMMARY_SCRIPT, { name, csv })` 的 `input` 参数传入，绝不拼入代码。
- **CSV 解析**：
  - 自动去除 UTF-8 BOM，兼容 `\r\n` / `\n` / `\r`。
  - 支持双引号字段、字段内逗号、字段内换行与 `""` 转义引号；引号未闭合或非法字符返回明确中文错误并允许重试。
  - 自动跳过纯空行与仅含空白字符的空行，并记录 `skippedEmptyLines`。
  - 数值列识别支持正负号、小数、科学计数法与千分位逗号（如 `"1,234.50"`），忽略列内空单元格并按有效项数计算合计、均值、最小、最大值；含非数值文本的混合列不作为数值列统计。
- **`summary.json` 成果结构**：
  ```json
  {
    "source": "file",
    "fileName": "sample-expenses.csv",
    "rowCount": 4,
    "columnCount": 4,
    "skippedEmptyLines": 0,
    "truncated": false,
    "numericColumns": [
      {
        "index": 2,
        "name": "数量",
        "count": 4,
        "emptyCount": 0,
        "sum": 8,
        "mean": 2,
        "min": 1,
        "max": 3
      }
    ]
  }
  ```
- **空结果行为**：空文件、仅含表头（0 数据行）或无数值列时，返回 `status: 'ok'` 并给出明确中文说明，不生成 `summary.json`（不返回 `artifact`），避免产出无意义或含 `NaN` 的文件。

## 安全与边界约束

- **无持久记忆、无外网、无密钥**：不使用 `localStorage` / `indexedDB` / `fetch` / `WebSocket`，不含任何模型密钥或外部接口逻辑。
- **不把整个文件塞入会话**：`summarize_csv` 仅接收 `{ source: 'file' | 'sample' }` 元参数，原始文件内容只在工具执行时从当轮快照读取并传给 `run`，不写入对话消息或工具参数历史；换文件或清空文件即时生效，不残留旧文件内容。
- **大小限制**：代码 ≤ 8 KiB、输入文件及序列化 `input` ≤ 64 KiB、输出 `summary.json` ≤ 64 KiB（UTF-8）。
- **原子失败语义**：任意工具失败、沙盒取消/超时、输出非法或工具后步骤失败时，整轮不提交历史，且严格不返回 `reaction` 与 `artifact`，随后可立即重试或 `reset()`。

## 离线测试

无需 `package.json`，使用 Node 26 在项目根目录运行：

```powershell
node .\tests\agent\run.mjs
```

覆盖范围：
1. `assets/core/` 会话内核测试（工具描述隔离、参数校验、`beforeTool` 拒绝、工具后失败回滚、`maxTurns` 窗口与忙锁）
2. 静态安全审计与 ES5 / 字节上限校验
3. 问时间、微笑/惊讶/眨眼、当次称呼与 `reset()`
4. 无文件内置示例与 UI 快捷命令（`现在几点，眨下眼`、`汇总示例 CSV`、`汇总当前 CSV`）
5. CSV 引号、逗号、转义引号、字段内换行、BOM、空行、千分位数值与会话不塞入原文校验
6. 空结果（空文件、仅空白、仅表头、无数值列）与错误输入/超 64 KiB 限制
7. 取消/超时/异常/畸形输出恢复，以及工具后失败不产生动作与成果
8. 并发请求忙锁、并发 `reset()` 保护与取消后解锁
9. 换文件、中途篡改对象隔离与清空文件
10. 与 `assets/bridge.js` 协议联调（正常执行、取消与重试）
