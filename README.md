# AgyDroid Studio、CodexDroid 与 CodexDroid Remote

三个 Android 客户端共享 Jetpack Compose 聊天、流式回复、工具审批与宿主安全检查。Studio 和 CodexDroid 完整版可在手机上运行本地 CLI，内置终端，无需预装 Termux；Remote 仅连接远程开发机，不含本地运行时或终端。

| 产品 | 应用 ID | 支持的引擎 | APK / targetSdk |
| --- | --- | --- | --- |
| AgyDroid Studio | `io.evanescia.agydroid` | 本地 `agy`、本地 Codex、远程 Codex | `arm64-v8a` / 28 |
| CodexDroid（Full） | `io.evanescia.codexdroid` | 本地 Codex、远程 Codex | `arm64-v8a` / 28 |
| CodexDroid Remote | `io.evanescia.codexdroid.remote` | 远程 Codex | `universal` / 35 |

## 核心工程基线

- **开源许可证**：`GPL-3.0-or-later`（详见 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES.md](docs/THIRD_PARTY_NOTICES.md)）
- **平台**：统一 `compileSdk = 35`、`minSdk = 28`。仅含本地运行时的产品使用 `targetSdk = 28`，以在应用私有目录执行 CLI。
- **安装**：APK 不内置 `agy` 或 Codex CLI 二进制文件。本地引擎按需安装并校验；单装 `agy` 预留至少 500 MB，单装 Codex 至少 600 MB，双引擎至少 1024 MB。
- **远程连接**：连接 `codex app-server` 需要 Bearer 令牌。公网、局域网和 Tailscale 使用 `wss://`；明文 `ws://` 仅用于 `127.0.0.1` / `localhost` 回环转发。
- **信任边界声明**：`proot`（无 `-0` 普通 UID 模式）仅用于 `/data/data/com.termux/files/usr` 路径重映射，**不是安全隔离沙盒**

## 模块结构

两个应用模块、九个核心模块和四个功能模块。`app-shared/` 是两个应用共同编译的源码目录，不是独立 Gradle 模块。

- `:app`：Studio 宿主，组装 Agy、Codex 本地与远程引擎
- `:app-codex`：`full` 和 `remote` 两个产品变体，按变体隔离本地依赖与资产
- `app-shared/`：共用的 `AppNavGraph` 导航
- `:core:agent-api`：统一会话状态、引擎能力、切换编排、宿主接口与有界 stdio 传输
- `:core:codex-rpc`：Codex app-server JSON-RPC、WebSocket、会话状态归并、审批和远程动态工具
- `:core:runtime-base`：共享配置、加密凭据存储、日志脱敏与急停统计
- `:core:runtime`：本地底座安装、`proot`、进程组、工作区、Codex 安装与本地认证代理
- `:core:runtime-agy`：Studio 的 Agy 安装、回滚、认证桥接和 ACP 会话管理
- `:core:acp`：`agy acp --stdio` 协议、会话与流式更新
- `:core:mcp-host`：本地 MCP Streamable HTTP 服务和 `HostSecurityGuard` 安全门控
- `:core:device-control`：Shizuku、Root、无障碍驱动、坐标映射与急停球
- `:core:designsystem`：共享 Compose 主题、启动画面与界面组件
- `:feature:onboarding`：按产品和引擎提供安装或远程连接引导
- `:feature:chat`：流式回复、文本选择、复制与完整 Markdown 导出、补丁审批和问答
- `:feature:terminal`：本地多标签 `terminal-view` 终端与虚拟快捷键栏
- `:feature:settings`：账号、模型、远程端点、工作区、底座维护和设备操控设置

## V2 与验证边界

手机操控默认关闭。开启后，本地引擎按需启用带 Bearer 鉴权的回环 MCP 服务，远程引擎通过 WebSocket 注册 `dynamicTools`，无需开放手机 HTTP 端口。两种路径都由宿主独立检查会话、当前提问、授权模式和敏感窗口。Shizuku / Root 不可用时可启用无障碍兜底：API 28–29 使用 UI 树，不提供无障碍截图；API 30+ 支持截图。侧载后可能需要手动允许受限设置。

悬浮球和通知栏急停先阻断新请求，再取消手势并终止活跃驱动进程，本地目标 `≤ 500ms`。引擎取消另行计时。已派发的点击无法撤销。Remote 发布门禁检查每个未压缩原生库的 ZIP 数据偏移是否按 16 KB 对齐；这不替代 ELF 段对齐与真机验证。设备实测见[兼容性记录](docs/compatibility-evidence.md)。

## 构建与校验命令

首次从源码构建请使用 Linux 或 WSL，配置 JDK 17 与 Android SDK 35。开源运行时资产不提交到 Git，打包前先在仓库根目录执行和 CI 相同的准备步骤：

```bash
set -euo pipefail
for script in gradlew scripts/*.sh app/src/main/assets/shims/* app-codex/src/full/assets/shims/*; do sh -n "$script"; done
PYTHONPYCACHEPREFIX="${TMPDIR:-/tmp}/agydroid-pycache" python3 -m py_compile scripts/*.py
git ls-files -z | python3 scripts/verify-apk-release-gates.py --check-tracked-files
python3 -B -m unittest discover -s scripts -p 'test_release_gates.py'
REQUIRE_NATIVE_SO=true ./scripts/stage-runtime-assets.sh
./gradlew testDebugUnitTest :app-codex:testFullDebugUnitTest :app-codex:testRemoteDebugUnitTest
./gradlew lintRelease :app-codex:lintFullRelease :app-codex:lintRemoteRelease \
  :app:assembleDebug :app:assembleRelease \
  :app-codex:assembleFullDebug :app-codex:assembleFullRelease \
  :app-codex:assembleRemoteDebug :app-codex:assembleRemoteRelease \
  :app:compileDebugAndroidTestKotlin
python3 scripts/verify-apk-release-gates.py --profile studio --expected-version-name 1.1.0 app/build/outputs/mapping/release/mapping.txt app/build/outputs/apk/{debug,release}/*.apk
python3 scripts/verify-apk-release-gates.py --profile codex-full --expected-version-name 1.0.0 app-codex/build/outputs/mapping/fullRelease/mapping.txt app-codex/build/outputs/apk/full/{debug,release}/*.apk
python3 scripts/verify-apk-release-gates.py --profile codex-remote --expected-version-name 1.0.0 app-codex/build/outputs/mapping/remoteRelease/mapping.txt app-codex/build/outputs/apk/remote/{debug,release}/*.apk
```

上述命令会编译设备测试。连接设备后运行 `./gradlew :app:connectedDebugAndroidTest`，验证真实 Bitmap 遮罩和 WebP 编码。

发布前执行 `./scripts/archive-gpl-sources.sh` 生成对应源码归档和清单。推送 `v*` 标签会按标签校验 Studio 版本，推送 `codex-v*` 标签会按标签校验两个 CodexDroid 版本；两类标签均发布三个产品的 Debug 和 Release APK。手动 `dry_run` 使用临时签名，不发布。未设置 `SIGNING_STORE_FILE`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD` 时，本地 Release 默认未签名。
