# 发版

GitHub Actions（`.github/workflows/build-apk.yml`）负责构建和发布，**release 资产由构建直接产出**，不用手工上传。

## 版本号

`app/build.gradle.kts` 里的 `versionName` 按 `hana-go-core` 的 ADR-0014 写：`<自己 x.y.z>-<代号>-<HanaAgent 适配版本>`；每发一版把 `versionCode` 加一。改完单独提一个「版本号：…」的提交。

## 更新渠道：先行版 / 正式版

壳的更新渠道分两档（见 `hana-go-core/docs/design/update.md` §1）：**稳定版（默认）**只收正式版，**先行版**跟最新一个 release。一个 tag 算哪档看版本串里自己版本号那一段（ADR-0014）：

- `alpha` / `beta` / `rc` 代号 → 先行版（release 标 prerelease），如 `v0.4.0-alpha-1.5.118-beta`
- 不带代号 → 正式版（release 不标 prerelease），如 `v1.0.0-1.5.118-beta`；注意引擎适配版本自带的 `-beta` 不算

GitHub Actions 建 release 时按这条自动判（不再一律 `--prerelease`）；Gitee 手工建 release 时 `prerelease` 字段同样按这条填。

版本清单 `update.json` 放在仓库根目录（`main` 上），结构是 `{"channels": {"stable": 条目或 null, "beta": 条目或 null}, "history": [历史条目…]}`（`beta` 键即先行版；`history` 是最近 20 个版本的历史记录，新的在前，见下文「发一版」），由 CI 在 tag 构建时生成并提交，见下文「发一版」。Gitee 镜像是把 `main` 整条推过去的，`update.json` 会一起带过去，所以壳优先读 Gitee 上的那一份。

## 发一版（推荐）

更新说明就是 annotated tag 的 tag message：CI 拿它既当 release 正文，又写进 `update.json` 的 `notes`（一处写、两处用）。

1. 改 `versionName` / `versionCode`，提交并推到 `main`
2. 打 **annotated** tag（`-a`，`-m` 里写更新说明，可多行纯文本）并推：

   ```sh
   git tag -a v0.5.0-alpha-1.5.118-beta -m "修复…；新增…"
   git push origin v0.5.0-alpha-1.5.118-beta
   ```

   `-a` 不能省：轻量 tag 没有 message，release 正文和 `notes` 只能回退成占位文「由 GitHub Actions 构建（`<sha>`）」。

3. 推 `v*` tag 会触发 build-apk：跑单测 → 打 debug APK → 如果该 tag 还没有 release，自动 `gh release create`（版本串自己那段带 alpha/beta/rc 才标 `--prerelease`，见「更新渠道」），**正文取 tag message** → 上传
   `hana-go-app-<去掉 v 的 tag>-arm64-offline-debug.apk`、`…-arm64-online-debug.apk` 及各自的 `.sha256`（`gh release upload --clobber`，重复传会覆盖旧资产）
4. 同一次运行的下一步生成并提交 `update.json`（仓库根目录）：
   - 条目字段：`versionCode` / `versionName`（读 `app/build.gradle.kts`）、`prerelease`、`tag`、`file`（online APK 的发布资产名）、`size`（字节数）、`sha256`（小写 hex）、`notes`（tag message，与 release 正文同字）
   - 渠道：这一版是先行版 → 只改 `channels.beta`，`channels.stable` 保持原样；是正式版 → `channels.stable` 与 `channels.beta` 都指向这一版
   - 历史：`history` 数组维护最近 20 条，每版一条 `{versionCode, versionName, prerelease, tag, notes}`（就是上面那串字段里的五个，`file` / `size` / `sha256` 不进）；新版（或同 versionCode 重跑）把它插到最前（同 versionCode 的旧项先删掉），超过 20 条截掉尾部。客户端「关于 → 历史版本」读的就是它
   - 以 `origin/main` 为基准写回并推到 `main`，提交信息带 `[skip ci]`（不会再触发一次 build-apk）；算出来的内容和 `main` 上现有的完全一样就不提交（幂等）

所以发一版不用再去网页上补写 release 正文：要改更新说明就改 tag message（删掉重打重推），或 `gh release edit <tag> --notes …` 补正文同时手动改 `update.json` 里那条的 `notes`（否则下次发该渠道时会被新值覆盖）。

5. **把 `main` 推到 Gitee 镜像**（见「Gitee 镜像」）并建 Gitee 发行版挂上 online 包。这一步不能省：CI 刚提交的 `update.json` 只在 GitHub 上，壳第一优先读 Gitee 上的清单，Gitee 上那份旧清单（合法、能解析）会让客户端认为已经是最新，**不会**回落到 GitHub。Gitee 发行版也要挂上这一版的 online 包（下载源第一优先也是 Gitee）。

## 只重发资产（不新建 tag）

release 已经有了，只想用最新 `main` 重新构建并覆盖资产：

```sh
gh workflow run build-apk.yml --ref main -f release_tag=v0.2.0-alpha-1.5.118-beta
```

或走 API：

```http
POST /repos/hana-go/hana-go-app/actions/workflows/build-apk.yml/dispatches
{"ref":"main","inputs":{"release_tag":"v0.2.0-alpha-1.5.118-beta"}}
```

不传 `release_tag` 时，手动 dispatch 和平时推 `main` 一样：只构建、传 artifact，不碰 release，也不碰 `update.json`。

传了 `release_tag`（命中 release 流程）时：

- release 已存在 → **不覆盖正文**（正文只在新建 release 时写，每次新建都取当时那个 tag 的 tag message）
- 资产照旧 `--clobber` 覆盖
- `update.json` 仍按本次构建算出的 size / sha256 / notes 等值更新写回 `main`；值跟 `main` 上现有的一样就跳过提交（幂等）

## 签名

2027-01-01 起所有构建（debug 构建类型，offline / online 两个 flavor）都用同一把固定发布密钥签，不再用 AGP 默认 debug 签名，也不再用 CI 每次新建的临时密钥。壳自更新靠这个：签名不一致的包系统不让覆盖安装。

- 证书 SHA-256 指纹：`92:C7:CC:C2:A9:8B:69:59:DA:77:BC:5A:AD:C6:C7:07:BF:23:F5:2B:1F:B1:1C:FB:AB:88:19:5C:65:AA:90:0D`
- keystore 不入库。本地放在 `%USERPROFILE%\.hanako\secrets\`：`hanago-release.jks`（keystore 本体）与 `hanago-signing.txt`（storeFile / storeType / storePassword / keyAlias / keyPassword）；换机时两文件原样拷到新机同一位置。本机构建靠仓库根 `keystore.properties`（已 gitignore，`storeFile` 写绝对路径，正斜杠）或环境变量；CI（GitHub Actions）靠四个 repository secret：
  - `HANAGO_KEYSTORE_BASE64`（jks 文件的 base64）
  - `HANAGO_KEYSTORE_PASSWORD`、`HANAGO_KEY_ALIAS`（`hanago`）、`HANAGO_KEY_PASSWORD`
- workflow 先还原 keystore（secret 缺失直接报错停住，不出包），打完包再用 `apksigner verify --print-certs` 校对指纹，对不上也 fail。
- 换 keystore 等于换应用身份：之前的包不能覆盖安装，用户必须先卸载（数据丢）。所以这把 keystore 加上口令要备份，别弄丢。
- Gitee Go 流水线没有签名密钥，产物只用来验证能不能编译出来，不能拿来发。

## 构建里做了什么

- JDK 17（temurin）；Android SDK 装 `platforms;android-35`、`build-tools;35.0.0`、`build-tools;34.0.0`（AGP 8.7 默认要 34）
- `rootfs.payload` 不入库，构建时从 `hana-go/hana-go-engine` 的引擎 release 下载 `rootfs-arm64.payload`（已校验 `.sha256`）改名；workflow 顶部 `env.ENGINE_RELEASE_TAG` 指定版本（2027-01-02 起为 `v1.6.74-beta`，旧版是 `v0.1.0-m1` 的 1.5.118-beta）
- `./gradlew :app:test` 与 `:app:assembleOfflineDebug :app:assembleOnlineDebug`（两个 flavor：offline 带内置 payload、online 不带走联网下载）
- 产物先传 Actions artifact（`hana-go-app-debug-arm64`，含 offline / online 两个 APK + sha256），命中 release 流程时再挂到 release；同一次运行里还会把版本清单 `update.json` 写回 `main`（提交带 `[skip ci]`）
- workflow 权限 `contents: write`，用 Actions 自带的 `github.token`，不需要额外 secret（签名用的四个 `HANAGO_*` secret 另算，见上）

## Gitee 镜像

Gitee 上只镜像了 `hana-go-app` 一个仓（`gitee.com/hana-go/hana-go-app`，core / engine 没搬），它同时是在线下载源。

第三个源（eventuath 的 `shijibushiji/hanago-apk-ci`）目前是旧的试验仓：客户端 `UpdateCenter` 的源列表里排第三（`update.json` 读 `raw/branch/main/update.json`、APK 读 `releases/download/<tag>/<file>`），没同步时 404，客户端自动跳过；要当真镜像用就得把 `update.json` 与 online 包也搬过去。

1. 推 `main` 与 tag（推 `main` 会触发 Gitee Go 流水线 `android-apk`，只出构建产物、不碰 release）：

   ```sh
   git push https://<用户名>:<token>@gitee.com/hana-go/hana-go-app.git main
   git push https://<用户名>:<token>@gitee.com/hana-go/hana-go-app.git v0.4.0-alpha-1.5.118-beta
   ```

2. 建发行版：Gitee API `POST /repos/hana-go/hana-go-app/releases`（`tag_name` / `name` / `body` / `prerelease`——先行版填 `true`、正式版填 `false`，口径同 GitHub），标题与正文跟 GitHub 版一致，末尾加一段「关于 Gitee 上的附件」说明（只挂 online、offline 去 GitHub）。改正文用 `PATCH /releases/{id}`，**要带齐 `tag_name`**。
3. 附件：**只传 online 包 + 同名 `.sha256`**（`POST /releases/{id}/attach_files`，multipart `file`）。
   - Gitee 单附件上限按 100 MiB 口径：online 约 103 MB 能传；offline 约 458 MB 会报「文件大小已超出限制：100 MB」，不是切成多卷也是因为下面这条：
   - **单仓库附件总空间只有 1 GB**（payload 四卷占 ≈356 MB，每个版本的 online 包 ≈103 MB）。发版前先算一遍 payload + 历史 release 的累计额度，放不下就先清旧 release 的 online 附件（或删旧 release）；Gitee 侧永远只保留 online，offline 只放 GitHub。
