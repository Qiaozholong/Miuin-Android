# 代码与依赖

- 对话核心沿用 Miuin Harness 与 mini-harness 的 MIT 声明，见 [LICENSE.harness](main-app/LICENSE.harness) 和 [LICENSE.upstream](main-app/LICENSE.upstream)。
- 构建使用 Mozilla Rhino `org.mozilla:rhino-runtime:1.7.15`，按 [MPL 2.0](https://www.mozilla.org/MPL/2.0/) 分发。依赖准备脚本下载并校验未修改的运行库。对应的 [源码归档](https://repo.maven.apache.org/maven2/org/mozilla/rhino-runtime/1.7.15/rhino-runtime-1.7.15-sources.jar) 和 [上游项目](https://github.com/mozilla/rhino) 公开可得。
- 以上声明适用于各自组件。其余新增代码和素材暂未另行授予开源许可。

## 可选 Runtime

本仓库仅提供 Runtime 的集成源码和依赖准备工具。运行时构建所需的 PRoot ARM64 预编译文件来自 [RikkaHub 3.2.0](https://github.com/rikkahub/rikkahub/tree/3.2.0)，基于 [Termux PRoot](https://github.com/termux/proot) v5.1.107.96、talloc 和 libandroid-shmem。构建来源、版本、散列与许可见 [prepare_proot.py](runtime/tools/prepare_proot.py)。重新分发前需要履行相应的 GPL 等许可证义务，包括提供对应源码和构建材料。

[Ubuntu Base](https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/) 和 Python 等包按各自许可证提供，依赖列表见 [rootfs_manifest.py](runtime/tools/rootfs_manifest.py)。准备工具会在本地生成镜像。公开仓库不附带这些二进制或镜像。
