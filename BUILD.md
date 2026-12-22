# 从源码构建

在仓库根目录操作。以下示例使用 PowerShell 7、Python 3.11+、JDK 21、Git、Android SDK Platform 35 与 Build Tools 35。设置 ANDROID_HOME 和 JAVA_HOME。Node.js 22.18+ 用于运行 ESM 测试。

## 本地签名

两包必须使用同一个签名。仓库只包含公开证书指纹。自建时请在仓库之外准备自己的 PKCS12 密钥库和仅自己可读的单行密码文件。以下示例使用相同的密钥和密钥库密码。不要提交这些文件。

```powershell
$ks = Join-Path $HOME 'miuin.p12'
$pw = Join-Path $HOME 'miuin.pass'
# 仅在首次创建时执行，先准备好密码文件
keytool -genkeypair -alias miuin -keyalg RSA -keysize 3072 -validity 3650 -dname 'CN=Miuin Local' -storetype PKCS12 -keystore $ks -storepass:file $pw
keytool -list -v -keystore $ks -storepass:file $pw -alias miuin
```

将证书 SHA-256 转为无冒号的 64 位小写十六进制，用它替换以下四个文件中 EXPECTED_CERT_SHA256 的值。保留签名检查。自己的证书无法覆盖其他签名的安装包。

- main-app/build.py
- main-app/src/dev/miuin/app/SignatureTrust.java
- runtime/build.py
- runtime/src/dev/miuin/runtime/SignatureTrust.java

## 主应用

```powershell
$opts = @('--sdk', $env:ANDROID_HOME, '--jdk', $env:JAVA_HOME, '--keystore', $ks, '--store-pass-file', $pw, '--key-alias', 'miuin')
python main-app/tools/fetch_sandbox.py
python main-app/build.py @opts --build-dir work/main --out work/Miuin.apk
```

## 可选 Runtime

以下步骤从本地 RikkaHub 3.2.0 Git 标签读取 ARM64 PRoot，下载并校验固定的 Ubuntu 和 Python 包，在本机组装镜像。请先阅读 [依赖说明](NOTICE.md)。如果只运行主应用，可跳过本节。

```powershell
git clone --branch 3.2.0 --depth 1 https://github.com/rikkahub/rikkahub.git work/RikkaHub
python runtime/tools/prepare_proot.py --repo work/RikkaHub
python runtime/tools/prepare_rootfs.py
python runtime/build.py @opts --build-dir work/runtime --out work/Miuin-Runtime.apk
```

## 离线回归

```powershell
node main-app/tests/history/run.mjs
node main-app/tests/agent/run.mjs
node main-app/tests/tools05/run.mjs
node main-app/tests/domain06/run.mjs
node main-app/tests/preferences06/run.mjs
node main-app/tests/web07/routing.mjs
python main-app/tests/web07/test_route.py
node main-app/tests/ux/controllers.test.mjs
python main-app/tests/native05/run_tests.py --jdk $env:JAVA_HOME
node main-app/tests/ui/test_bridge.mjs
node main-app/tests/model/model_bridge.test.mjs
python main-app/tests/run_jvm_tests.py --sdk $env:ANDROID_HOME --jdk $env:JAVA_HOME
python main-app/tests/sandbox/run_tests.py
python runtime/tests/check_binding.py
python runtime/tests/workspace/run_tests.py --sdk $env:ANDROID_HOME
```

真机核验时先单独启动主应用，再安装并打开 Runtime。在主应用批准一次 Python 自检，拒绝一次命令，最后停止一次长任务并再次自检。

界面测试需要 Python Playwright 和本地 Chrome 或 Chromium。运行 python main-app/tests/history/browser_test.py 和 python main-app/tests/ux/test_ux.py。两者使用模拟宿主和离线测试数据。
