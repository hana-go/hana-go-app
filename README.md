# hana-go-app

把 HanaAgent 搬上 Android 的客户端壳：纯 Kotlin + GeckoView，自带 PRoot 引擎（Ubuntu 24.04 + Node 24 + Hana server）。

- 文档、决策与里程碑：见 `hana-go-core` 仓库的 `docs/`
- 现状：arm64 真机（华为 BRE-AL80，Android 12）跑通——首次安装解压 → PRoot → Hana server → GeckoView 加载 `/mobile/` → 登录 → 对话；前台服务保活；M1 是 WebView 套 PWA，M2 才是原生
- 当前只打 `arm64-v8a`（`ndk.abiFilters`）；x86_64 的 jniLibs 留在仓库里，切回模拟器时改这一行与 GeckoView 依赖
- `app/src/main/assets/runtime/rootfs.payload`（约 356 MB）不入库，按 `hana-go-core` 文档里的步骤自备
- 随包原生二进制的来源与许可见 `tools/README.md`
- 发版流程（推 `v*` tag 或手动 dispatch 触发构建，release 资产由 CI 直接产出）：见 `RELEASING.md`
- 许可：AGPL-3.0（见 `LICENSE`）；Hana 本体为 Apache-2.0，NOTICE 见 `hana-go-core`
