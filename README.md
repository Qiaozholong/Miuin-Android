# Miuin · Android 0.9.0-preview01

一个可以离线试用的 Android 互动角色与 JavaScript 工作区。对话使用 **规则式 Mock**，不连接大模型。示例数据和你写的脚本由本机 Rhino 执行。无需账号、Termux 或 Linux 镜像。

## 先试这三件事

1. 在对话页点「现在几点，眨下眼」。检查本机小时和短暂的表情反应。
2. 点「汇总示例 CSV」。内置数据有 4 行，数量合计 8，金额合计 210。预览结果后可通过系统文件选择器保存 `summary.json`。导入自己的 UTF-8 CSV 时，请使用首行列名，再点「汇总当前 CSV」。
3. 在沙盒页输入 JSON 数组 `[3,2,1,2]`，运行下面的函数体，预期得到数字 `8`。

```js
return input.reduce(function (sum, x) { return sum + x; }, 0);
```

只保留当前会话上下文。没有长期记忆、聊天数据库、MCP 或后台服务管理器。请主动导出需要保留的结果。导出的文件由你选择的文档提供方管理，重置聊天不会删除它们。

## 运行边界

- Android 8.0 起，建议使用新版 Android System WebView。包名 `dev.miuin.preview`。应用未申请联网和共享存储权限，文件通过系统选择器导入与导出。
- WebView 显示内置页面和原创 SVG 立绘。输入的脚本经 Android 桥传入未导出的隔离进程服务。脚本只接收 JSON，不能通过工具接口直接调用 Android、Node.js 或浏览器 API。
- 文件上限 64 KiB，脚本上限 8 KiB，结果上限 64 KiB，脚本默认执行时间 3 秒。取消与超时会终止执行。预览阶段请用非敏感的测试数据，尚未完成设备安全审计。
- 本仓库不包含私有立绘、签名材料或已下载的依赖。只使用自己信任且有权使用的立绘页面，替换的页面与应用共享宿主桥。

## 从源码构建

准备 Python 3.10+、JDK 17、Android SDK Platform 35 和 Build-Tools 35，设置 `ANDROID_SDK_ROOT`。在项目根目录运行

```sh
python tools/fetch_sandbox.py
python build.py
```

首次构建会生成本地测试签名。保留签名可用于以后覆盖安装，切勿提交。详细参数见 [BUILD.md](BUILD.md)。

## 验证

```sh
node tests/agent/run.mjs
python tests/sandbox/run_tests.py
python tests/ui/test_ui.py
```

对话测试使用 Node 26，界面测试另需 Python Playwright、Chrome 和 Node。桌面浏览器测试模拟 Android 桥，JVM 测试运行真实 Rhino。它们无法覆盖 Android WebView、隔离服务的 Binder 通信、软键盘和系统文件选择器。真机验收时请复测上面的三个场景、取消后重跑、切后台后恢复以及导出文件内容。

详见 [对话与工具](AGENT.md) · [沙盒](SANDBOX.md) · [界面](UI.md) · [许可说明](NOTICE.md)。
