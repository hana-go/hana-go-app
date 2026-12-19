package com.hanago.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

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

    fun ensureInstalled(context: Context, onLog: (String) -> Unit): File {
        val base = baseDir(context)
        val rootfs = File(base, "rootfs")
        val marker = File(base, "rootfs.ready")

        if (marker.isFile && File(rootfs, ENTRY).isFile) {
            onLog("[install] 已安装，跳过解压")
            return rootfs
        }

        base.mkdirs()
        val payload = File(context.cacheDir, "rootfs.tar.gz")
        if (!payload.isFile || payload.length() == 0L) {
            onLog("[install] 从 assets 复制 rootfs.tar.gz")
            // 先写 .part 再改名：中途被杀不会留下一个看似完整、实际截断的 payload。
            val partial = File(context.cacheDir, "rootfs.tar.gz.part")
            partial.delete()
            try {
                context.assets.open(ASSET).use { input ->
                    FileOutputStream(partial).use { out -> input.copyTo(out, 1 shl 16) }
                }
                if (!partial.renameTo(payload)) throw IOException("重命名 payload 失败")
            } catch (t: Throwable) {
                partial.delete()
                throw t
            }
        }
        onLog("[install] payload ${payload.length() / 1024 / 1024} MB")

        try {
            unpackInto(payload, base, rootfs, onLog)
        } catch (t: Throwable) {
            // 解压失败多半是 payload 本身残缺；删了让下次重新从 assets 拷。
            payload.delete()
            throw t
        }
        payload.delete()
        marker.writeText("1")
        onLog("[install] 完成")
        return rootfs
    }

    private fun unpackInto(
        payload: File,
        base: File,
        rootfs: File,
        onLog: (String) -> Unit,
    ) {
        // tar 里顶层是 ubuntu/，解压到 base 下再改名。
        File(base, "ubuntu").deleteRecursively()
        val tar = File("/system/bin/tar")
        if (!tar.isFile) throw IOException("找不到 /system/bin/tar")
        onLog("[install] 解压中")
        val process = ProcessBuilder(tar.path, "-xzf", payload.path, "-C", base.path)
            .redirectErrorStream(true)
            .start()
        process.inputStream.bufferedReader().forEachLine { line ->
            if (line.isNotBlank()) onLog("[tar] $line")
        }
        val code = process.waitFor()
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
}
