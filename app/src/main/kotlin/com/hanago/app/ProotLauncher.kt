package com.hanago.app

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 用 PRoot 在 Android 上拉起 Hana server。
 *
 * proot 二进制伪装成 libproot.so 放在 nativeLibraryDir：Android 10 起不允许
 * 执行 app 私有目录里的文件，nativeLibraryDir 是唯一还能 exec 的位置。
 * rootfs 里的 node 不直接由 Android 执行，而是 proot 翻译 execve 之后读文件，
 * 所以不受这条限制。
 */
class ProotLauncher(
    private val context: Context,
    private val rootfs: File,
    private val onLog: (String) -> Unit,
    private val onReady: (Int) -> Unit,
    private val onExit: (Int) -> Unit,
) {

    private var process: Process? = null
    private val readyFired = AtomicBoolean(false)

    fun start() {
        check(process == null) { "already started" }
        val libDir = context.applicationInfo.nativeLibraryDir
        val proot = File(libDir, "libproot.so")
        if (!proot.isFile) throw IOException("libproot.so 不在 $libDir")
        val wrapper = File(libDir, "libprootx.so")
        if (!wrapper.isFile) throw IOException("libprootx.so 不在 $libDir")

        val tmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        val empty = File(rootfs, "var/lib/hana-app").apply { mkdirs() }

        // proot 的 ELF 里 SONAME 是 libtalloc.so.2，而 jniLibs 只允许 lib*.so 这种名字。
        // 把需要的库再拷一份到可写目录，用正确的文件名给 linker。
        val libs = File(context.filesDir, "native-libs").apply { mkdirs() }
        val talloc = File(libDir, "libtalloc.so")
        if (!talloc.isFile) throw IOException("libtalloc.so 不在 $libDir")
        talloc.copyTo(File(libs, "libtalloc.so.2"), overwrite = true)
        File(libDir, "libandroid-shmem.so").takeIf { it.isFile }
            ?.copyTo(File(libs, "libandroid-shmem.so"), overwrite = true)

        val argv = listOf(
            // 先过一层自己写的 wrapper：把 dumpable 改回 1，否则 proot 的 TRACEME 被拒。
            wrapper.path,
            proot.path,
            "--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0",
            "--rootfs=${rootfs.path}", "--cwd=/root",
            "-b", "/dev",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/sys",
            "-b", "/system",
            "-b", "${empty.path}:/sys/fs/selinux",
            "-b", "${empty.path}:/dev/shm",
            "/usr/bin/env", "-i",
            "PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "HOME=/root",
            "LANG=C.UTF-8",
            "TMPDIR=/tmp",
            "HANA_ROOT=/opt/hana-server",
            "HANA_SERVER_ENTRY=/opt/hana-server/bundle/index.js",
            "HANA_HOME=/root/.hanako",
            "/bin/sh", "-c",
            "cd /opt/hana-server && exec /opt/node/bin/node bootstrap.js",
        )

        val builder = ProcessBuilder(argv).redirectErrorStream(false)
        builder.environment().apply {
            // Termux 版 proot 是动态链接 bionic 的，依赖必须能找到。
            // 注意这里必须用 put / this[key]，`"K" to v` 只是个 Pair，不会写进环境。
            put("PROOT_LOADER", File(libDir, "libproot-loader.so").path)
            put("PROOT_TMP_DIR", tmp.path)
            put("PROOT_L2S_DIR", File(rootfs, "root/.l2s").apply { mkdirs() }.path)
            put("LD_LIBRARY_PATH", "${libs.path}:$libDir")
        }
        onLog("[proot] 启动")
        val p = builder.start()
        process = p

        thread(name = "hana-stdout") {
            // stop() 会 destroy 进程，流上的阻塞读会被打断（InterruptedIOException / stream closed）。
            // 这里必须接住：未捕获异常会把整个 app 进程带崩（2027-01-02 引擎更新真机复现）。
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    onLog(line)
                    if (line.contains("ready: port=")) {
                        val port = line.substringAfter("ready: port=").trim().toIntOrNull()
                        if (port != null && readyFired.compareAndSet(false, true)) onReady(port)
                    }
                }
            } catch (_: Throwable) {
                // 进程停掉后的正常收尾
            }
        }
        thread(name = "hana-stderr") {
            try {
                p.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) onLog("[stderr] $line")
                }
            } catch (_: Throwable) {
                // 同上
            }
        }
        thread(name = "hana-wait") {
            val code = p.waitFor()
            if (process === p) process = null
            onExit(code)
        }
    }

    /**
     * 停掉引擎：返回 true 表示确实有一个 proot 进程在跑（它的 onExit 随后会写 EngineHost.exitedAt）。
     *
     * proot 自身对信号不响应（同一 uid 也 kill 不动：EPERM，dumpable 已被 proot 关掉），
     * `Process.destroy()` 发 SIGTERM 对它无效（真机 2027-01-02 实测：20 秒退不下来）。
     * 能动的路是它追踪的 node：先给 /proc/<proot>/task/<proot>/children 里的子进程发 SIGTERM，
     * node 退了 proot 跟着退（--kill-on-exit）；再照旧 destroy 兜底。
     */
    fun stop(): Boolean {
        val p = process
        process = null
        if (p == null) return false
        val pid = processPid(p)
        if (pid > 0) {
            for (child in childPids(pid.toLong())) {
                try {
                    ProcessBuilder("/system/bin/kill", "-s", "TERM", child.toString())
                        .redirectErrorStream(true)
                        .start()
                } catch (_: Throwable) {
                    // 单个子进程 kill 不了不挡后面的
                }
            }
        }
        p.destroy()
        return true
    }

    /**
     * 取 Process 的 pid。`Process.pid()` 是 Java 9 的 API，Kotlin 这侧解析不到；
     * 先试同名方法，再试 Android 实现的私有字段 `pid`；都拿不到返回 -1。
     */
    private fun processPid(p: Process): Int = try {
        (p.javaClass.getMethod("pid").invoke(p) as Long).toInt()
    } catch (_: Throwable) {
        try {
            val f = p.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            f.getInt(p)
        } catch (_: Throwable) {
            -1
        }
    }

    /** 读 /proc/<pid>/task/<pid>/children 的子进程 pid（空格分隔）；读不到返回空。 */
    private fun childPids(pid: Long): List<Long> = try {
        File("/proc/$pid/task/$pid/children").readText()
            .trim()
            .split(' ')
            .mapNotNull { it.toLongOrNull() }
    } catch (_: Throwable) {
        emptyList()
    }
}
