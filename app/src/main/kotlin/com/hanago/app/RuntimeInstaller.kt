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
        // tar 里顶层是 ubuntu/，解压到 base 下再改名。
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
        rootfs.deleteRecursively()
        if (!unpacked.renameTo(rootfs)) throw IOException("重命名 rootfs 失败")

        // 容器里没有 Android 的 DNS 来源，写死一组可用的，避免启动时解析失败。
        File(rootfs, "etc/resolv.conf").writeText(
            "nameserver 223.5.5.5\nnameserver 119.29.29.29\n"
        )
        File(rootfs, "root/.hanako").mkdirs()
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
