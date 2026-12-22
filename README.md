# Miuin Android · 0.9.0-preview07

带互动立绘的 Android 对话助手。主应用可以独立运行。需要本地 Python 或 Shell 时，再安装同签名的 **Miuin Runtime preview02**。

| 模块 | 能力 | 运行要求 |
| --- | --- | --- |
| [主应用](main-app/) | 离线 Mock、可选 OpenAI 兼容模型、隔离的 Rhino 脚本、CSV 汇总和导出 | Android 8.0+ |
| [Runtime](runtime/) | Ubuntu Base 24.04.3、Python 3.12、PRoot、持久化工作区 | ARM64，无联网权限，独立应用 UID |

## preview07

聊天栏的地球按钮可关闭或恢复联网。关闭后普通模型对话仍会发送到已配置的服务。工具权限设为「禁用」时，客户端和服务端联网都不可用。升级保留已有的搜索服务选择。

### 使用 DeepSeek 原生联网

1. 在模型设置保存并启用官方 HTTPS 服务（https://api.deepseek.com 或 https://api.deepseek.com/v1），模型填 deepseek-flash。
2. 在「工具权限与预算」打开「联网权限与搜索服务」，选择「自动联网」和「DeepSeek 原生」，保存。恢复自动联网需要确认。
3. 新建会话提问，例如「查一下 IANA 对 example.org 用途的说明，列出来源」。模型自行判断是否搜索或读取链接，开启开关并不保证每次都会搜索。

原生模式直接在 Chat Completions 中声明 deepseek_web_search 和 deepseek_read_url，使用当前模型的凭据，不另行请求独立 Search / Fetch 接口。服务端执行可能增加 Token 用量。普通模型连接测试和单独摘要请求不启用原生联网。协议细节见 [DeepSeek 联网工具指南](https://api-docs.deepseek.com/zh-cn/guides/web_tools/)。

服务端搜索无法逐次审批或在手机上过滤目标域名。有拒绝域名时，原生联网会被阻止。需要逐次确认、域名控制或下载文本时，选 DuckDuckGo 或 Brave。客户端逐次询问保留已信任域名的例外，下载仍需确认。模式、端点或模型不兼容时不会自动切换服务。Runtime 仍为可选的 preview02，不需要升级。

## preview06

- 助手预设、全局提示词、会话指令、上下文预览、估算、固定与排除。模型摘要需确认，可能计费。
- 原生模型设置支持多配置、手动获取模型列表、采样参数和用量估算。
- 联网默认询问。DuckDuckGo 网页搜索免密钥但可能限流，Brave Search 需单独密钥。仅读取公网 HTTPS，不跟随跳转。下载到 Runtime preview02 仅支持 64 KiB 以内的 UTF-8 文本。搜索词和结果可能交给外部服务。
- preview06 曾在 Ace 6 上实测模型对话和网页读取，DuckDuckGo 搜索未成功。

## preview05

- 从左上角切换对话。编辑和重新生成会开辟新分支，保留原对话。
- 支持流式 Markdown、代码复制、工具耗时和展开详情。输入时立绘会自动缩小。
- 在顶部点权限标记，再点「管理工具权限」。默认严格，可切换只读、标准、自动或禁用。可按工具管理会话授权和永久授权。删除、导入和导出工具始终单独确认。
- 自动模式或授权后的 Shell 和 Python 可以修改、删除 Runtime 内的文件。专用删除工具的确认无法约束脚本。仅向可信任务开放执行权限。
- 工作区支持分页浏览、读写、搜索、编辑差异预览、移动和文件交换。工具面板可查看任务进度。每回合预算最多 24 次模型请求和 16 次工具调用，可调低。执行超时默认 60 秒，上限 600 秒。

## 试用

1. 启动主应用，在离线模式打开右上角的「工具与环境」，点「汇总示例 CSV」，预览统计结果并导出 summary.json。公开版使用 SVG 立绘。
2. 如需在线对话，在「模型设置」填入可信服务的 HTTPS Base URL、模型 ID 和 API Key。可选择 DeepSeek 或 OpenAI 预设。点「测试连接」会发一次简短的真实请求，可能计费。客户端使用 Chat Completions 与 SSE。密钥由原生层使用 Android Keystore 加密保存。启用模型后，会话内容及工具结果可能发给服务商，请勿输入敏感数据。
3. 安装 Runtime 并打开一次，完成初始化后回主应用点「重新检测」。发送 `/linux python3 -c "print(6*7)"`，核对原生弹窗中的命令，选择「仅本次允许」，预期返回 42。

显式命令走本地路径。用单行 /linux uname -m 测试 Shell，用 /python print(6*7) 测试 Python（支持多行），用 /files 查看目录。新工作区协议需要 Runtime preview02，输出上限 32 KiB。升级后若服务绑定失败，先打开一次 Runtime 再回到主应用。PRoot 与 Runtime 共享 UID，命令能修改工作区和 Runtime 的私有数据。只执行可信命令，停止不能撤销已完成的写入。

## 预览版边界

- 对话使用 Android Keystore 保护的独立密钥在本机加密保存。最多 30 个会话，每个最多 100 条消息，总容量 2 MiB。主应用导入的文件不会自动复制到 Runtime 工作区。
- 新包名分别为 dev.miuin.app 和 dev.miuin.runtime，不自动迁移早期测试版数据。
- Ace 6 离线验收覆盖双包绑定、Shell、Python、目录读取及会话授权。模型工具循环使用模拟服务测试。

本次为源码发布。请参阅 [本地构建与测试](BUILD.md) 和 [依赖与授权](NOTICE.md)。
