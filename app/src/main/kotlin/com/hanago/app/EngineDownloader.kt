package com.hanago.app

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * v2 引擎联网下载：把 rootfs payload（.tar.gz）拉到缓存目录，解压仍交给 [RuntimeInstaller]。
 *
 * 源按优先级试：Gitee 发行版 → Gitea（https://hub.eventuath.com，季上司自建）→ GitHub release。
 * Gitee 单附件上限 100MB，payload 切成 4 卷；同一镜像的各卷依次下载、顺序追加进同一个 .part。
 * 下完先校验 sha256（不匹配就丢），再改成正式文件名；中途失败只留 .part 会被清掉。
 */
object EngineDownloader {

    /**
     * 候选镜像，按优先级；每个镜像是一组分卷 URL（单卷镜像就一个元素）。
     * Gitee 那条是 4 卷（rootfs-arm64.payload.001-.004）；Gitea 那条当前还没有资产（404，会自动跳过）。
     */
    val MIRRORS: List<List<String>> = listOf(
        (1..4).map {
            "https://gitee.com/hana-go/hana-go-app/releases/download/v0.1.0-m1/rootfs-arm64.payload.00$it"
        },
        listOf("https://hub.eventuath.com/shijibushiji/hana-go-app/releases/download/v0.1.0-m1/rootfs-arm64.payload"),
        listOf("https://github.com/hana-go/hana-go-app/releases/download/v0.1.0-m1/rootfs-arm64.payload"),
    )

    /** arm64 payload（1.5.118-beta）的 sha256；对不上就丢弃。空串表示跳过校验。 */
    const val SHA256 = "e46a9735b0eeb69fc8abd4a387318c881981176929a1e9cf9bfa4c5cc40fa61a"

    /** 流式算文件 sha256（小写十六进制）。 */
    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 依次尝试 [mirrors]（每个镜像是一组按序拼接的分卷），下完校验通过就返回 dest。
     * onProgress 给 0-100（拿不到 Content-Length 时给 null）；全失败抛 [IOException]（带最后一次的错误）。
     */
    fun download(
        dest: File,
        onLog: (String) -> Unit,
        onProgress: (Int?) -> Unit,
        mirrors: List<List<String>> = MIRRORS,
        expectedSha256: String = SHA256,
    ): File {
        var lastErr: Throwable? = null
        for ((i, parts) in mirrors.withIndex()) {
            val part = File(dest.path + ".part")
            part.delete()
            onLog(
                "[download] 源 ${i + 1}/${mirrors.size}: ${parts.first()}" +
                    if (parts.size > 1) "（共 ${parts.size} 卷）" else ""
            )
            try {
                onProgress(0)
                FileOutputStream(part).use { out ->
                    for ((pi, url) in parts.withIndex()) {
                        val conn = open(url)
                        try {
                            val total = conn.contentLengthLong
                            var got = 0L
                            conn.inputStream.use { input ->
                                val buf = ByteArray(1 shl 16)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    got += n
                                    if (total > 0) {
                                        val frac = got.toDouble() / total
                                        onProgress((((pi + frac) * 100.0) / parts.size).toInt().coerceIn(0, 100))
                                    }
                                }
                            }
                            if (total > 0 && got != total) {
                                throw IOException("第 ${pi + 1} 卷下载不完整（$got/$total）")
                            }
                            onProgress(((pi + 1) * 100) / parts.size)
                        } finally {
                            conn.disconnect()
                        }
                    }
                }
                if (expectedSha256.isNotEmpty()) {
                    val gotHash = sha256(part)
                    if (gotHash != expectedSha256) throw IOException("sha256 不符（$gotHash）")
                }
                if (!part.renameTo(dest)) throw IOException("重命名失败")
                onLog("[download] 完成 ${dest.length() / 1024 / 1024} MB")
                onProgress(100)
                return dest
            } catch (t: Throwable) {
                lastErr = t
                part.delete()
                onLog("[download] 失败: ${t.message ?: t.javaClass.simpleName}")
            }
        }
        throw IOException(lastErr?.message ?: "下载失败")
    }

    /** 打开 url（最多跟 5 次重定向）；非 200 抛 [IOException]。 */
    private fun open(url: String): HttpURLConnection {
        var cur = URL(url)
        var redirects = 0
        while (true) {
            val conn = (cur.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "hana-go-app")
            }
            val code = conn.responseCode
            if (code in 300..399 && redirects < 5) {
                val loc = conn.getHeaderField("Location")?.let { URL(cur, it) }
                conn.disconnect()
                if (loc == null) throw IOException("重定向缺 Location")
                cur = loc
                redirects++
                continue
            }
            if (code != 200) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
    }
}
