# 发版

GitHub Actions（`.github/workflows/build-apk.yml`）负责构建和发布，**release 资产由构建直接产出**，不用手工上传。

## 版本号

`app/build.gradle.kts` 里的 `versionName` 按 `hana-go-core` 的 ADR-0014 写：`<自己 x.y.z>-<代号>-<HanaAgent 适配版本>`；每发一版把 `versionCode` 加一。改完单独提一个「版本号：…」的提交。

## 发一版（推荐）

1. 改 `versionName` / `versionCode`，提交并推到 `main`
2. 打 tag 并推：

   ```sh
   git tag v0.2.0-alpha-1.5.118-beta
   git push origin v0.2.0-alpha-1.5.118-beta
   ```

3. 推 `v*` tag 会触发 build-apk：跑单测 → 打 debug APK → 如果该 tag 还没有 release，自动 `gh release create --prerelease` → 上传
   `hana-go-app-<去掉 v 的 tag>-arm64-debug.apk` 和同名 `.sha256`（`gh release upload --clobber`，重复传会覆盖旧资产）
4. 如果 release 是自动新建的，正文是一句占位，记得去补写更新说明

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

不传 `release_tag` 时，手动 dispatch 和平时推 `main` 一样：只构建、传 artifact，不碰 release。

## 构建里做了什么

- JDK 17（temurin）；Android SDK 装 `platforms;android-35`、`build-tools;35.0.0`、`build-tools;34.0.0`（AGP 8.7 默认要 34）
- `rootfs.payload` 不入库，构建时从本仓库 `v0.1.0-m1` release 的 `rootfs-arm64.payload` 下载改名
- `./gradlew :app:test` 与 `:app:assembleOfflineDebug :app:assembleOnlineDebug`（两个 flavor：offline 带内置 payload、online 不带走联网下载）
- 产物先传 Actions artifact（`hana-go-app-debug-arm64`，含 offline / online 两个 APK + sha256），命中 release 流程时再挂到 release
- workflow 权限 `contents: write`，用 Actions 自带的 `github.token`，不需要额外 secret

## Gitee 镜像

Gitee 上只镜像了 `hana-go-app` 一个仓（`gitee.com/hana-go/hana-go-app`，core / engine 没搬），它同时是在线下载源。

1. 推 `main` 与 tag（推 `main` 会触发 Gitee Go 流水线 `android-apk`，只出构建产物、不碰 release）：

   ```sh
   git push https://<用户名>:<token>@gitee.com/hana-go/hana-go-app.git main
   git push https://<用户名>:<token>@gitee.com/hana-go/hana-go-app.git v0.4.0-alpha-1.5.118-beta
   ```

2. 建发行版：Gitee API `POST /repos/hana-go/hana-go-app/releases`（`tag_name` / `name` / `body` / `prerelease=true`），标题与正文跟 GitHub 版一致，末尾加一段「关于 Gitee 上的附件」说明（只挂 online、offline 去 GitHub）。改正文用 `PATCH /releases/{id}`，**要带齐 `tag_name`**。
3. 附件：**只传 online 包 + 同名 `.sha256`**（`POST /releases/{id}/attach_files`，multipart `file`）。
   - Gitee 单附件上限按 100 MiB 口径：online 约 103 MB 能传；offline 约 458 MB 会报「文件大小已超出限制：100 MB」，不是切成多卷也是因为下面这条：
   - **单仓库附件总空间只有 1 GB**（payload 四卷占 ≈356 MB，每个版本的 online 包 ≈103 MB）。发版前先算一遍 payload + 历史 release 的累计额度，放不下就先清旧 release 的 online 附件（或删旧 release）；Gitee 侧永远只保留 online，offline 只放 GitHub。
