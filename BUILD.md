# Miuin Android 0.9.0-preview01 构建说明

本项目采用无 Gradle、手工 `javac` + `d8` + `aapt2` + `zipalign` + `apksigner` 的可复现构建流程，由根目录 [build.py](build.py) 驱动。

## 1. 环境准备

- **JDK**：JDK 17 或更高版本（编译参数固定为 `--release 8`），确保 `java` / `javac` / `keytool` 在 `PATH` 中，或通过 `--jdk` / `JAVA_HOME` 指定。
- **Python**：Python 3.10+。
- **Android SDK**：包含 `android-35/android.jar`（或 `platforms/android-35/android.jar`）以及 Build-Tools（支持标准 `build-tools/35.*` 目录或紧凑型 `android-15` 子树，需包含 `aapt2`、`zipalign`、`lib/d8.jar`、`lib/apksigner.jar`）。
- **本地沙盒依赖**：先按 `SANDBOX.md` 说明拉取本地 `libs/*.jar`（该目录 jar 仅留本地，不入库）。

## 2. 公开版构建（默认公开立绘）

默认使用仓库内置的 `assets/portrait.html` 构建公开尝鲜版，输出至被 `.gitignore` 忽略的 `build/` 目录：

```powershell
python build.py --sdk <ANDROID_SDK_DIR>
```

也可通过环境变量 `ANDROID_SDK_ROOT`（或 `ANDROID_HOME`）省去 `--sdk` 参数：

```powershell
$env:ANDROID_SDK_ROOT = "<ANDROID_SDK_DIR>"
python build.py
```

## 3. 使用独立测试签名（推荐放在项目外目录）

为避免私钥或口令文件落入源码目录，建议将本机测试签名放在项目外目录：

```powershell
python build.py `
  --sdk <ANDROID_SDK_DIR> `
  --keystore <OUTSIDE_DIR>\miuin-preview-debug.p12 `
  --store-pass-file <OUTSIDE_DIR>\miuin-preview-debug.pass `
  --create-keystore
```

- 首次运行会自动生成 RSA-2048 PKCS12 测试签名与随机口令文件，且脚本绝不会在终端打印口令或密钥。
- 后续构建无需 `--create-keystore`（保留也安全，已有 keystore 不会覆盖）。

## 4. 可选私有立绘覆盖构建（仅构建时替换，不入库）

如需在本地打包时替换为私有单文件立绘 HTML（例如旧版兼容立绘页面），使用 `--portrait` 参数：

```powershell
python build.py `
  --sdk <ANDROID_SDK_DIR> `
  --portrait <PATH_TO_PRIVATE_PORTRAIT_HTML>
```

构建脚本会先将 `assets/` 复制到临时目录 `build/staged-assets/`，仅替换其中的 `portrait.html`，**绝不会修改源码目录中的 `assets/portrait.html`**。默认输出文件名为 `build/miuin-android-0.9.0-preview01-private.apk`。

## 5. 自动校验项与产物特性

`build.py` 默认在打包完成后自动执行以下校验（可用 `--no-verify` 跳过）：

1. **签名校验**：`apksigner verify --verbose --min-sdk-version 26`，强校验 APK Signature Scheme **v2** 与 **v3** 同时为 `true`。
2. **字节对齐**：`zipalign -c 4` 通过。
3. **清单与权限校验**：`aapt2 dump badging` 确认包名为 `dev.miuin.preview`、`minSdkVersion=26`、`targetSdkVersion=35`，且**零 `uses-permission`**（无网络、无存储权限，文件读写仅走系统 SAF）。
4. **隔离进程服务校验**：`aapt2 dump xmltree` 确认 `.SandboxService` 声明了 `android:isolatedProcess="true"` 与 `android:exported="false"`。
5. **包内容校验**：确认包含 `AndroidManifest.xml`、`resources.arsc`、`classes.dex`、`assets/index.html`、`assets/portrait.html`，且未混入任何 `.p12`/`.jks`/`.keystore`/`.pass` 密钥文件。

## 6. 并存安装与宿主边界说明

- **可并存安装**：包名为 `dev.miuin.preview`，应用名为「Miuin 尝鲜版」，与旧版独立立绘包（`local.miuin.portrait`）互不冲突，可在同一设备并存。
- **离线安全边界**：WebView 仅通过白名单拦截 `https://miuin.local/` 下的打包资源，禁用外网加载、文件/内容协议访问、Cookie、DOM 持久存储、弹窗、下载与外部导航；仅允许同源 `/portrait.html` 作为立绘 iframe 加载。
- **无持久化记忆**：仅保留当前会话内存上下文，退出或重置后不落盘。
