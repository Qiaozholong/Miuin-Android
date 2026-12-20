# Miuin Android 0.9.0-preview01 — 受限 JavaScript 沙盒说明（SANDBOX）

## 1. 架构概览

受限 JS 沙盒分为两层，均位于包 `dev.miuin.preview`（Java 8，兼容 `minSdk 26` / `compileSdk 35` / `targetSdk 35`，无 Gradle 依赖）：

1. **纯 Java 执行核心（零 `android.*` 依赖，可直接跑 JVM 单元测试）**
   - `src/dev/miuin/preview/SandboxLimits.java`：输入/代码/输出 UTF-8 字节上限、任务 ID 校验、超时与栈深常量。
   - `src/dev/miuin/preview/SandboxResult.java`：统一封装结果信封 `{"ok":true,"value":...}` 与 `{"ok":false,"error":"..."}`。
   - `src/dev/miuin/preview/SandboxJson.java`：严格 RFC 8259 JSON 解析器（直接生成纯 Rhino JS 值，防 `__proto__` 原型污染）与受限序列化器（支持流式 UTF-8 字节预算、循环引用检测、深度限制、`ConsString` 与稀疏数组防爆、`U+2028/U+2029` 转义）。
   - `src/dev/miuin/preview/SandboxEngine.java`：基于 Mozilla Rhino 1.7.15 的解释模式执行引擎。
2. **Android 隔离进程与异步宿主桥接**
   - `src/dev/miuin/preview/SandboxProtocol.java`：纯 Java `Binder` 单向异步协议（`IBinder.FLAG_ONEWAY`，无需 `aidl` 构建步骤）。
   - `src/dev/miuin/preview/SandboxService.java`：运行于 `android:isolatedProcess="true"`、`android:exported="false"` 的 Android 隔离进程服务，单线程顺序执行任务并自带独立进程自杀 watchdog。
   - `src/dev/miuin/preview/SandboxClient.java`：宿主侧非阻塞异步客户端，提供 `run` / `cancel` / `close`，自带独立宿主侧 watchdog、连接代次防竞态与失控进程解绑回收/自动重连机制。

---

## 2. 第三方依赖与许可

- **依赖坐标**：`org.mozilla:rhino-runtime:1.7.15`（Maven Central，纯 Java 8 字节码，不含 `org.mozilla.javascript.tools.*` 桌面调试/Shell/编译工具，减少攻击面与 DEX 体积）
- **许可证**：Mozilla Public License, Version 2.0（MPL-2.0），原文见 <https://www.mozilla.org/MPL/2.0/index.txt>
- **项目主页**：<https://mozilla.github.io/rhino/>
- **锁定校验值**：
  - 文件名：`libs/rhino-runtime-1.7.15.jar`（本地依赖，由 `.gitignore` 忽略，**不入 Git 仓库**）
  - 大小：`1224752` bytes
  - SHA-256：`4f38c96499c614145b87442700e196df39b0af808b1b1204eaccaa15bef17c2b`
- **拉取脚本**：`tools/fetch_sandbox.py`（仅使用 Python 标准库，原子写入并强制校验大小与 SHA-256）。

---

## 3. 安全边界与加固措施

| 风险面 | 防护实现 |
|---|---|
| 动态字节码 / ART 不兼容 | 强制 `Context.setOptimizationLevel(-1)` 纯解释模式执行 |
| Java 类 / 反射 / 宿主桥逃逸 | 每次任务 `initSafeStandardObjects(null, false)` + 拒绝全部类名的 `ClassShutter` + 拒绝全部 Java 对象包装的 `WrapFactory`（`setJavaPrimitiveWrap(false)`）+ 删除 `Packages/java/javax/org/com/edu/net/JavaAdapter/JavaImporter/getClass/eval/load/readFile/readUrl/runCommand` 等全局属性 |
| 跨任务状态污染 | 每次 `execute` 创建全新 Rhino `Context` 与全局作用域 `scope`，任务间零共享可变状态 |
| 函数体拼接注入 | 包装前通过 Rhino `Parser` 校验 `AstRoot` 仅含单个 `FunctionNode`（阻断 `return 1; } (...)(); {` 等闭合逃逸）；输入/输出严格走 JSON 传值，绝不拼接进代码 |
| 输入原型污染 | `SandboxJson` 解析对象键通过 `ScriptableObject.defineOwnProperty` 写入自有数据属性，`{"__proto__":...}` 不会修改 `Object.prototype` |
| 死循环 / JS 捕获超时 | `observeInstructionCount` 每 5,000 指令检查墙钟截止时间与取消标记，并抛出继承自 `java.lang.Error` 的 `SandboxAbortError`，JS `try/catch/finally` 无法拦截 |
| 尾递归绕过指令计数 | 挂载轻量 `Debugger` / `DebugFrame`（`setGeneratingDebug(true)`），拦截 Rhino 解释器尾调用循环并配合 `setMaximumInterpreterStackDepth(256)` 限制调用栈 |
| 正则回溯（ReDoS）/ 原生阻塞 / OOM | 双重独立 Watchdog：服务侧 watchdog 超宽限期直接 `Process.killProcess(myPid())` + `Runtime.getRuntime().halt(137)`；宿主侧 watchdog 超时或收到活跃任务 `cancel(id)` 时立即回调失败、发送 `TX_TERMINATE` 并 `unbindService` 回收失控隔离进程，后续任务自动拉起全新隔离进程 |
| 内存与输出越限 | 限制代码 <= 8 KiB UTF-8、输入 JSON <= 64 KiB UTF-8、输出 JSON <= 64 KiB UTF-8、JSON 嵌套 <= 64 层；序列化前检查 `ConsString.length()` 与 `NativeArray.getLength()` 防止字符串倍增炸弹与稀疏数组 OOM |
| OS 级文件 / 网络权限 | `SandboxService` 声明 `isolatedProcess="true"` 与 `exported="false"`，宿主无网络和存储权限，服务代码本身无任何文件、网络、反射或 WebView 访问 |
| 错误信息泄漏 | 统一返回安全中文提示，自动过滤 `org.mozilla.*` / `java.*` / `android.*` / `dev.miuin.*` 等内部类名，不暴露 Java 堆栈 |

---

## 4. 宿主接口约定

- 构造：`new SandboxClient(Context context)`（内部持有 `ApplicationContext`，不泄漏 `Activity`）
- 执行：`void run(String id, String code, String inputJson, android.webkit.ValueCallback<String> callback)`
  - 完全异步非阻塞（Binder `FLAG_ONEWAY` + 后台 IPC 线程），`callback` 保证在主线程且最多触发一次，返回完整 result JSON 字符串：
    - 成功：`{"ok":true,"value":<JSON 值>}`
    - 失败：`{"ok":false,"error":"<安全中文提示>"}`
  - 默认超时 `3000 ms`，代码须为函数体（参数 `input` 为已解析 JSON 值），必须显式 `return` JSON 兼容值。
- 取消：`void cancel(String id)`（取消排队任务或立即中止并回收当前运行中的隔离服务进程，回调信息包含 `取消`）。
- 关闭：`void close()`（幂等，取消未完成任务、解绑服务并关闭后台线程）。
- 清单要求（由宿主维护）：
  ```xml
  <service
      android:name=".SandboxService"
      android:exported="false"
      android:isolatedProcess="true" />
  ```

---

## 5. 可复验命令

在项目根目录 `Miuin-Android` 下执行（将 `<PYTHON>`、`<ANDROID_JAR>`、`<D8>` 替换为本机实际路径）：

### 5.1 拉取并校验本地 Rhino JAR

```powershell
& "<PYTHON>" tools/fetch_sandbox.py
& "<PYTHON>" tools/fetch_sandbox.py --verify-only
```

### 5.2 运行纯 Java 执行层 JVM 测试

```powershell
& "<PYTHON>" tests/sandbox/run_tests.py
```

覆盖 12 组测试：
- ES5 `Array.map/reduce/filter` 与 CSV 数值汇总管线
- 基本类型、Unicode/Emoji、`Date`、`null`、`undefined` 属性省略
- 缺 `return`、返回函数/`NaN`/`Infinity`/循环引用/超深嵌套、语法与运行异常、非法输入 JSON
- 死循环超时、`try/catch`/`finally` 逃逸防御、getter 序列化阶段死循环
- 跨线程协作取消与预取消
- 尾递归与非尾递归调用栈限制
- 代码 8 KiB、输入 64 KiB、输出 64 KiB 精确边界（含多字节 UTF-8、倍增 `ConsString` 炸弹、稀疏数组炸弹）
- 禁止所有 Java / IO / 网络 / 反射 / `eval` / `Function` 逃逸访问
- 函数体闭合注入防御、`__proto__` 原型污染防御、结果信封伪造与 `U+2028/U+2029` 转义、无内部类名泄漏
- 跨任务无状态隔离、异常/超时后可立即恢复再调用、多线程并发隔离与任务 ID 校验

### 5.3 同步验证 Android 35 编译与 `d8`（`minApi 26`）打包

```powershell
& "<PYTHON>" tests/sandbox/run_tests.py `
  --android-jar "<ANDROID_JAR>" `
  --d8 "<D8>"
```

---

## 6. 真机未测边界与剩余风险

本次验证仅在本机桌面 JVM 与 Android 35 `javac` + `d8` 工具链下完成，**未安装到真实手机或 Android 模拟器运行**，以下真机运行时边界需在真机/模拟器阶段补充实测：

1. **`isolatedProcess="true"` 进程拉起与 SELinux 隔离行为**：需在 Android 8.0（API 26）至 Android 15（API 35）真机验证 `SandboxService` 在独立 isolated UID 下绑定延迟、首次冷启动耗时（当前 `BIND_TIMEOUT_MS = 5000 ms`）以及多厂商 ROM 后台限制策略。
2. **原生 ReDoS / OOM 触发硬杀后的进程回收与重连恢复**：服务侧 `Process.killProcess` + `Runtime.getRuntime().halt(137)` 与宿主侧 `unbindService` + `DeathRecipient` 自动重连逻辑依赖 Android ActivityManagerService 真实调度，JVM 层无法模拟 AMS 生命周期。
3. **真实 Binder IPC 与大载荷边界**：虽然单次请求限制在约 140 KiB（远低于 1 MiB Binder 事务缓冲区上限），仍需真机验证连续高频调用及 `cancel` 竞争下 Binder 句柄与线程资源无泄漏。
4. **WebView 主线程交互与前后台切换**：需在真机验证 `MainActivity` 息屏/切后台/配置变更/`onDestroy` 调用 `SandboxClient.close()` 时无 `ServiceConnectionLeaked` 警告，且长耗时脚本不造成 WebView 掉帧或 ANR。
5. **极端内存分配炸弹**：在受限手机内存下，单一脚本若在短时间内快速申请大数组触发 ART OOM，可能使隔离进程直接被 LMK 杀死；虽有 `DeathRecipient` 兜底返回安全错误并允许重试，但真机响应耗时仍需实测确认。
