# Miuin Android · 0.9.0-preview04

带互动立绘的 Android 对话助手。主应用可以独立运行。需要本地 Python 或 Shell 时，再安装同签名的 **Miuin Runtime preview02**。

| 模块 | 能力 | 运行要求 |
| --- | --- | --- |
| [主应用](main-app/) | 离线 Mock、可选 OpenAI 兼容模型、隔离的 Rhino 脚本、CSV 汇总和导出 | Android 8.0+ |
| [Runtime](runtime/) | Ubuntu Base 24.04.3、Python 3.12、PRoot、持久化工作区 | ARM64，无联网权限，独立应用 UID |

## preview04

- 从左上角切换对话。编辑和重新生成会开辟新分支，保留原对话。
- 支持流式 Markdown、代码复制、工具耗时和展开详情。输入时立绘会自动缩小。
- 模型可提议多步 Linux 操作。每回合最多 3 条不同命令，每条都必须在原生弹窗中批准。确认前请逐字检查命令。

## 试用

1. 启动主应用，在离线模式打开右上角的「工具与环境」，点「汇总示例 CSV」，预览统计结果并导出 summary.json。公开版使用 SVG 立绘。
2. 如需在线对话，在「模型设置」填入可信服务的 HTTPS Base URL、模型 ID 和 API Key。可选择 DeepSeek 或 OpenAI 预设。点「测试连接」会发一次简短的真实请求，可能计费。客户端使用 Chat Completions 与 SSE。密钥由原生层使用 Android Keystore 加密保存。启用模型后，会话内容及工具结果可能发给服务商，请勿输入敏感数据。
3. 安装 Runtime 并打开一次，完成初始化后回主应用点「重新检测」。发送 `/linux python3 -c "print(6*7)"`，核对原生弹窗中的命令，选择「仅本次执行」，预期返回 42。

显式 /linux 命令走本地路径，限单行、60 秒和 8 KiB 输出。PRoot 与 Runtime 共享 UID，命令能修改工作区和 Runtime 的私有数据。只执行可信命令，停止不能撤销已完成的写入。

## 预览版边界

- 对话使用 Android Keystore 保护的独立密钥在本机加密保存。最多 30 个会话，每个最多 100 条消息，总容量 2 MiB。主应用导入的文件不会自动复制到 Runtime 工作区。
- 新包名分别为 dev.miuin.app 和 dev.miuin.runtime，不自动迁移早期测试版数据。
- 本地版本已在一加 Ace 6 上验证双包绑定、审批、取消与恢复。已在真机验证普通连接请求与历史恢复。流式和模型工具调用主要通过模拟服务验证。

本次为源码发布。请参阅 [本地构建与测试](BUILD.md) 和 [依赖与授权](NOTICE.md)。
