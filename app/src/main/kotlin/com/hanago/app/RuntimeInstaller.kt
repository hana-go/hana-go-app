package com.hanago.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.concurrent.thread

/**
 * 把 assets 里的 rootfs.tar.gz 解压到私有目录。
 *
 * 用系统的 toybox tar 而不是自己写 tar 解析：rootfs 里有大量符号链接和
 * 硬链接，Java 的流式解包处理不好，toybox 在 Android 9 上是现成的。
 */
object RuntimeInstaller {

    // 不能叫 .tar.gz：aapt2 会把 assets 里以 .gz 结尾的文件当成预压缩资源，
    // 自动解掉 gzip 层并把名字改成 .tar，运行时就找不到文件了。
    private const val ASSET = "runtime/rootfs.payload"
    private const val ENTRY = "opt/hana-server/bundle/index.js"

    fun baseDir(context: Context): File = File(context.filesDir, "runtime")

    fun isInstalled(context: Context): Boolean {
        val base = baseDir(context)
        return File(base, "rootfs.ready").isFile && File(File(base, "rootfs"), ENTRY).isFile
    }

    /**
     * 确保 rootfs 就位。onProgress 给 0-100 的百分比；null 表示阶段内无法估量（不确定进度）。
     * 拷贝 payload 阶段占 0-25，tar 解包阶段占 25-100（按解压目录大小对 gzip ISIZE 估）。
     */
    fun ensureInstalled(
        context: Context,
        onLog: (String) -> Unit,
        onProgress: (Int?) -> Unit = {},
    ): File {
        val base = baseDir(context)
        val rootfs = File(base, "rootfs")
        val marker = File(base, "rootfs.ready")

        if (marker.isFile && File(rootfs, ENTRY).isFile) {
            onLog("[install] 已安装，跳过解压")
            onProgress(100)
            return rootfs
        }

        base.mkdirs()
        val payload = File(context.cacheDir, "rootfs.tar.gz")
        if (!payload.isFile || payload.length() == 0L) {
            if (hasBuiltInPayload(context)) {
                onLog("[install] 从 assets 复制 rootfs.tar.gz")
                // 先写 .part 再改名：中途被杀不会留下一个看似完整、实际截断的 payload。
                val partial = File(context.cacheDir, "rootfs.tar.gz.part")
                partial.delete()
                try {
                    val total = assetLength(context)
                    var copied = 0L
                    val buf = ByteArray(1 shl 16)
                    context.assets.open(ASSET).use { input ->
                        FileOutputStream(partial).use { out ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copied += n
                                if (total > 0) onProgress(((copied * 25) / total).toInt().coerceIn(0, 25))
                            }
                        }
                    }
                    if (!partial.renameTo(payload)) throw IOException("重命名 payload 失败")
                } catch (t: Throwable) {
                    partial.delete()
                    throw t
                }
            } else {
                // v2 online APK：没内置 payload，联网下载（0-25% 阶段给下载进度）
                onLog("[install] 没有内置 payload，改为联网下载")
                EngineDownloader.download(
                    dest = payload,
                    onLog = onLog,
                    onProgress = { pct -> if (pct != null) onProgress(((pct * 25) / 100).coerceIn(0, 25)) },
                )
            }
        } else {
            onProgress(25)
        }
        onLog("[install] payload ${payload.length() / 1024 / 1024} MB")

        try {
            unpackInto(payload, base, rootfs, onLog, onProgress)
        } catch (t: Throwable) {
            // 解压失败多半是 payload 本身残缺；删了让下次重新从 assets 拷。
            payload.delete()
            throw t
        }
        payload.delete()
        marker.writeText("1")
        onLog("[install] 完成")
        onProgress(100)
        return rootfs
    }

    /** 这台 APK 有没有内置 payload（offline 包有；online 包没有 → 走联网下载）。 */
    fun hasBuiltInPayload(context: Context): Boolean = try {
        context.assets.list("runtime")?.contains("rootfs.payload") == true
    } catch (_: Throwable) {
        false
    }

    /** assets 里 payload 的原始大小；APK 里是压缩存储时 openFd 会抛异常，返回 -1（进度不确定）。 */
    private fun assetLength(context: Context): Long = try {
        context.assets.openFd(ASSET).use { it.length }
    } catch (_: Throwable) {
        -1L
    }

    private fun unpackInto(
        payload: File,
        base: File,
        rootfs: File,
        onLog: (String) -> Unit,
        onProgress: (Int?) -> Unit,
    ) {
        val unpacked = extractToUbuntu(payload, base, onLog) { pct -> onProgress(pct) }
        rootfs.deleteRecursively()
        if (!unpacked.renameTo(rootfs)) throw IOException("重命名 rootfs 失败")

        // 容器里没有 Android 的 DNS 来源，写死一组可用的，避免启动时解析失败。
        writeResolvConf(rootfs)
        File(rootfs, "root/.hanako").mkdirs()
    }

    /**
     * 把 payload 解包成 base/ubuntu（tar 里顶层是 ubuntu/），返回解好的目录。
     * 先清掉旧的 base/ubuntu；失败时旧 rootfs 不受影响。进度 25..99（对 gzip ISIZE 估）。
     */
    private fun extractToUbuntu(
        payload: File,
        base: File,
        onLog: (String) -> Unit,
        onProgress: (Int) -> Unit,
    ): File {
        File(base, "ubuntu").deleteRecursively()
        val tar = File("/system/bin/tar")
        if (!tar.isFile) throw IOException("找不到 /system/bin/tar")
        onLog("[install] 解压中")
        val expected = gzipIsize(payload)
        onProgress(25)
        val process = ProcessBuilder(tar.path, "-xzf", payload.path, "-C", base.path)
            .redirectErrorStream(true)
            .start()
        // 解压进度：轮询解压目录大小对 gzip ISIZE。toybox tar 不报进度，只能这样估。
        val polling = java.util.concurrent.atomic.AtomicBoolean(true)
        val poller = if (expected > 0) {
            thread(name = "install-progress", isDaemon = true) {
                val unpacked = File(base, "ubuntu")
                while (process.isAlive && polling.get()) {
                    try {
                        val ratio = dirSize(unpacked).toDouble() / expected.toDouble()
                        val pct = (25 + (ratio * 74).toInt()).coerceIn(25, 99)
                        if (polling.get()) onProgress(pct)
                        Thread.sleep(600)
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: Throwable) {
                        // 目录正在变，读失败就跳过这一轮
                    }
                }
            }
        } else null
        process.inputStream.bufferedReader().forEachLine { line ->
            if (line.isNotBlank()) onLog("[tar] $line")
        }
        val code = process.waitFor()
        polling.set(false)
        poller?.interrupt()
        poller?.join(800)
        // toybox tar 在非 root 下改不了属主，会以 1 退出，但文件是完整的。
        // 判据用关键文件是否存在，不用退出码。
        val unpacked = File(base, "ubuntu")
        if (!File(unpacked, ENTRY).isFile) {
            throw IOException("tar 退出码 $code，且 $ENTRY 不存在")
        }
        if (code != 0) onLog("[install] tar 退出码 $code（属主改不了，文件已完整）")
        return unpacked
    }

    // ---- 引擎 rootfs 更新（docs/design/update.md §2）----

    /**
     * 换 rootfs 时要保留的运行数据（相对 rootfs 的路径）。
     * `root/.hanako` 是引擎数据目录（配置、会话、记忆、token）；`root/OH-WorkSpace` 是工作区文件。
     * 其它东西（opt/hana-server、opt/node 等）都随新 rootfs 替换。
     */
    private val PRESERVED_DIRS = listOf("root/.hanako", "root/OH-WorkSpace")

    private fun writeResolvConf(rootfs: File) {
        rootfs.mkdirs()
        File(rootfs, "etc/resolv.conf").apply { parentFile?.mkdirs() }.writeText(
            "nameserver 223.5.5.5\nnameserver 119.29.29.29\n"
        )
    }

    /** 保留数据临时安置点：base/keep/<rootfs 内相对路径>（和 rootfs 同盘，rename 是原子的）。 */
    private fun keepDir(context: Context): File = File(baseDir(context), "keep")

    /** 把 rootfs 里的保留目录搬到 keep 下；src 不存在的跳过。 */
    private fun stashPreserved(rootfs: File, keep: File, onLog: (String) -> Unit) {
        for (rel in PRESERVED_DIRS) {
            val src = File(rootfs, rel)
            if (!src.exists()) continue
            val dst = File(keep, rel)
            dst.parentFile?.mkdirs()
            dst.deleteRecursively()
            if (!src.renameTo(dst)) throw IOException("运行数据搬出失败：$rel")
        }
        onLog("[update] 运行数据已搬出")
    }

    /** 把 keep 下的保留目录放回 rootfs（dst 已存在则替换），最后清掉 keep 目录。 */
    private fun restorePreserved(rootfs: File, keep: File) {
        for (rel in PRESERVED_DIRS) {
            val src = File(keep, rel)
            if (!src.exists()) continue
            val dst = File(rootfs, rel)
            dst.parentFile?.mkdirs()
            dst.deleteRecursively()
            if (!src.renameTo(dst)) throw IOException("运行数据回填失败：$rel")
        }
        keep.deleteRecursively()
    }

    /**
     * 用新 payload 替换已装的 rootfs（引擎更新），保留 [PRESERVED_DIRS] 里的运行数据。
     * 调用前引擎必须已经停掉（proot 进程退出，否则它手里还攥着旧 rootfs 里的文件）。
     * 顺序：解包到 base/ubuntu（失败不动旧 rootfs）→ 旧 rootfs 的保留目录搬到 base/keep →
     * 旧 rootfs 改名 base/rootfs.old、base/ubuntu 改名 rootfs → 保留目录放回 →
     * 旧 rootfs 改名 base/rootfs.prev（留着当回退备份，等新引擎确认可用后由 [dropPreviousRootfs] 删）。
     * 中途被杀时，下次启动 [recoverAfterInterruptedReplace] 接着收尾。
     * [expectedVersion] 非空时还会校新 rootfs 的 opt/hana-server/package.json 版本，不对就不换。
     * 进度 0-100（解包占 0-89）。
     */
    fun replaceRootfs(
        context: Context,
        payload: File,
        onLog: (String) -> Unit,
        onProgress: (Int?) -> Unit = {},
        expectedVersion: String? = null,
    ): File {
        val base = baseDir(context)
        val rootfs = File(base, "rootfs")
        val keep = keepDir(context)
        if (!isInstalled(context)) throw IOException("引擎还没装好，不能更新")
        onProgress(0)
        val unpacked = extractToUbuntu(payload, base, onLog) { pct -> onProgress((pct * 90) / 100) }
        if (!expectedVersion.isNullOrBlank()) {
            val got = packageVersion(unpacked)
            if (got != expectedVersion) {
                unpacked.deleteRecursively()
                throw IOException("新 rootfs 的引擎版本是 ${got ?: "未知"}，与清单 $expectedVersion 不一致")
            }
        }
        // 新 rootfs 不应带保留目录（打包时清过）；万一带了也丢掉，等会回填旧数据
        for (rel in PRESERVED_DIRS) File(unpacked, rel).deleteRecursively()
        stashPreserved(rootfs, keep, onLog)
        val old = File(base, "rootfs.old")
        old.deleteRecursively()
        if (!rootfs.renameTo(old)) {
            restorePreserved(rootfs, keep)
            throw IOException("旧 rootfs 改名失败")
        }
        if (!unpacked.renameTo(rootfs)) {
            old.renameTo(rootfs)
            restorePreserved(rootfs, keep)
            throw IOException("新 rootfs 就位失败")
        }
        restorePreserved(rootfs, keep)
        writeResolvConf(rootfs)
        File(base, "rootfs.ready").writeText("1")
        // 旧 rootfs 不马上删：改名成 rootfs.prev 留着，新引擎确认可用后由调用方 [dropPreviousRootfs] 删
        val prev = File(base, "rootfs.prev")
        prev.deleteRecursively()
        if (old.renameTo(prev)) {
            onLog("[update] 旧 rootfs 留存为 rootfs.prev")
        } else {
            old.deleteRecursively()
        }
        onLog("[update] rootfs 已替换")
        onProgress(100)
        return rootfs
    }

    /** 新引擎确认可用后删掉留存的旧 rootfs（base/rootfs.prev）。 */
    fun dropPreviousRootfs(context: Context) {
        File(baseDir(context), "rootfs.prev").deleteRecursively()
    }

    /** 读 rootfs 里 opt/hana-server/package.json 的 version；读不到返回 null。 */
    private fun packageVersion(rootfs: File): String? {
        val f = File(rootfs, "opt/hana-server/package.json")
        if (!f.isFile) return null
        return try {
            org.json.JSONObject(f.readText()).optString("version").takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 换 rootfs 中途被杀（进程被回收 / 断电）后，下次启动引擎前先收尾：
     * 旧 rootfs 被挪开而新的没到位 → 旧的放回（回滚）；解包产物没换上 → 丢掉；
     * 数据还留在 base/keep → 放回 rootfs。没有残留时什么都不做。
     * 只处理 base/rootfs.old（换到一半的残留）；换完后留存的 rootfs.prev 不在这管的范围。
     */
    fun recoverAfterInterruptedReplace(context: Context) {
        val base = baseDir(context)
        val rootfs = File(base, "rootfs")
        val old = File(base, "rootfs.old")
        val ubuntu = File(base, "ubuntu")
        val keep = keepDir(context)
        if (!old.isDirectory && !keep.isDirectory && !ubuntu.isDirectory) return
        // 1) 旧 rootfs 被挪开、新的没到位：先把旧的放回；放不回去就保留现场（old / keep 都不删），报错交上层
        if (!File(rootfs, ENTRY).isFile && old.isDirectory) {
            rootfs.deleteRecursively()
            if (!old.renameTo(rootfs)) throw IOException("换 rootfs 中断后回滚失败：旧 rootfs 放不回去")
        }
        // 2) 解包产物：有旧 rootfs 用旧的（丢掉 ubuntu）；连 rootfs 都没有才拿解好的顶上
        if (File(rootfs, ENTRY).isFile) {
            ubuntu.deleteRecursively()
        } else if (File(ubuntu, ENTRY).isFile) {
            rootfs.deleteRecursively()
            if (!ubuntu.renameTo(rootfs)) throw IOException("换 rootfs 中断后：解包产物就位失败")
        } else {
            ubuntu.deleteRecursively()
        }
        // 3) 数据还在 keep 里：放回 rootfs（rootfs 不在就留着 keep，不删）
        if (keep.isDirectory && rootfs.isDirectory) restorePreserved(rootfs, keep)
        // 4) 只有 rootfs 就位、数据也回了（keep 已清）才删旧的残留
        if (old.isDirectory && File(rootfs, ENTRY).isFile && !keep.exists()) old.deleteRecursively()
    }

    /** 递归统计目录内普通文件字节数（只用于进度估算）。 */
    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile) sum += f.length() }
        return sum
    }

    /** gzip 文件尾 4 字节是小端存的原大小（mod 2^32），用来估解压进度。 */
    private fun gzipIsize(file: File): Long = try {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 4) return 0L
            raf.seek(len - 4)
            val b = ByteArray(4)
            raf.readFully(b)
            (b[0].toLong() and 0xFF) or
                ((b[1].toLong() and 0xFF) shl 8) or
                ((b[2].toLong() and 0xFF) shl 16) or
                ((b[3].toLong() and 0xFF) shl 24)
        }
    } catch (_: Throwable) {
        0L
    }
}
