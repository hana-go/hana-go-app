# hana-go-app

[HanaAgent](https://github.com/liliMozi/openhanako) 的 Android 客户端：纯 Kotlin + Compose 的原生界面，自带 PRoot 引擎（Ubuntu 24.04 + Node 24 + Hana server）。show_card 卡片用系统 WebView 渲染。

原项目是 [liliMozi](https://github.com/liliMozi) 的 HanaAgent，一个有记忆、有灵魂的私人 AI 助理。如果你有能力，欢迎去给[原项目](https://github.com/liliMozi/openhanako)点个 star；如果这个应用对你来说有帮助，也欢迎给我点个 star。

## 下载

- GitHub Releases：<https://github.com/hana-go/hana-go-app/releases>
- Gitee 镜像（只挂 online 包）：<https://gitee.com/hana-go/hana-go-app/releases>

每版两个包，同一 `applicationId`（`com.hanago.app`），按需装一个：

| 包 | 大小 | 说明 |
|---|---|---|
| `hana-go-app-<版本>-arm64-offline-debug.apk` | 约 458 MB | 内置 rootfs，首次启动直接本地解压，不联网下载 |
| `hana-go-app-<版本>-arm64-online-debug.apk` | 约 103 MB | 不带 rootfs，确认后联网下载 |

校验值见同名 `.sha256`。装完首次启动：允许通知权限，按初始化向导走（外观、身份、接模型），等引擎准备完进主界面。首次启动要解压或下载运行环境，几十秒到一两分钟。

## 现状

- 版本 `0.6.0-alpha-1.5.118-beta`（versionCode 6），先行版，适配 HanaAgent 内核 `1.5.118-beta`。
- 只打 `arm64-v8a`（`ndk.abiFilters`）；x86_64 的 jniLibs 留在仓库里，切回模拟器时改这一行与 GeckoView 依赖。
- minSdk 26，targetSdk 28（故意压低，PRoot 的 ptrace 需要）。
- 已实现：原生初始化向导、会话列表（抽屉）、聊天（流式 / 思考与工具折叠 / 审批条 / 附件上传）、show_card 卡片表面、设置（应用 / 我与助手）、壳自更新（检查更新、历史版本）。
- 已知缺口：容器里的 `bubblewrap` 用不了（手机内核无 user namespaces），`exec_command` 类工具失败；`node-pty` 未编；折叠屏适配未做；`state.set` 卡片交互未验。
- 2027-01-01 起统一切到固定发布密钥，之后的版本可以互相覆盖安装；`v0.4.0` 及以前的包签名不同，需先卸载再装。

## 构建与发版

- 文档、决策与里程碑：见 `hana-go-core` 仓库的 `docs/`
- 发版流程（推 `v*` tag 或手动 dispatch 触发构建，release 资产由 CI 直接产出）：见 `RELEASING.md`
- `app/src/main/assets/runtime/rootfs.payload`（约 356 MB）不入库，由 `hana-go-engine` 构建，或按 `hana-go-core` 文档里的步骤自备
- 随包原生二进制的来源与许可见 `tools/README.md`

## 许可

AGPL-3.0（见 `LICENSE`）。HanaAgent 本体为 Apache-2.0，随包分发并保留其 NOTICE；GeckoView 为 MPL-2.0；Termux proot 等原生二进制来源见 `tools/README.md`。完整的来源与义务见 `hana-go-core` 仓库的 `NOTICE.md`。
