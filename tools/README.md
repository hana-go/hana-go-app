# 原生二进制的来源

`app/src/main/jniLibs/` 下有两套 ABI：`x86_64`（雷电模拟器，12-06）与 `arm64-v8a`（真机，12-19）。每套 5 个 `.so` 都不是本项目代码：

| 文件 | x86_64 来源 | arm64-v8a 来源 | 许可 |
|---|---|---|---|
| `libproot.so`（= `proot`） | Termux `proot` 5.1.107.104 | Termux `proot` 5.1.107.105 | GPL-2.0 |
| `libproot-loader.so`（= `loader`） | 同包 `usr/libexec/proot/loader` | 同包 | GPL-2.0 |
| `libtalloc.so` | Termux `libtalloc` 2.5.0 x86_64 | Termux `libtalloc` 2.5.0 aarch64 | LGPL-3.0 |
| `libandroid-shmem.so` | Termux `libandroid-shmem` 0.7 x86_64 | Termux `libandroid-shmem` 0.7 aarch64 | BSD-3-Clause |
| `libprootx.so` | 本项目自编，源码见 `tools/prootx.c` | 同源码，`--target=aarch64-linux-android26` | AGPL-3.0（同本项目） |

`libprootx.so` 编译：`prootx.c` 用 Android NDK（API 26+）交叉编译（x86_64 用 `--target=x86_64-linux-android26`，arm64 用 `--target=aarch64-linux-android26`），只做两件事：`prctl(PR_SET_DUMPABLE, 1)` 与 `prctl(PR_SET_PTRACER, -1)`，然后 `execv` 指向同目录的 `libproot.so`。

命名规则：Android 10 起只允许执行 `nativeLibraryDir` 里的文件，所以 `proot` 与 `loader` 改名成 `lib*.so` 放在 `jniLibs`，由 `useLegacyPackaging = true` 解压出来。

当前 `app/build.gradle.kts` 用 `ndk.abiFilters += "arm64-v8a"`，只打 arm64（真机目标）；x86_64 的文件留着，切回模拟器时改这一行和 GeckoView 依赖。

本机来源包在 `..\..\_lab\`（不入库）。
