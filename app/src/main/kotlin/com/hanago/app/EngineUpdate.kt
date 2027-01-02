package com.hanago.app

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 引擎 rootfs 更新（hana-go-core/docs/design/update.md §2）。
 *
 * 版本清单是 hana-go-engine 仓库 main 的静态 engine.json：源顺序 Gitee → GitHub → eventuath。
 * 清单里的 `mirrors` 每项是一组按序拼接的分卷 URL（单卷就一个）。
 * 流程：下载 → sha256 校验 → 停引擎（等 proot 进程退出）→ 换 rootfs（保留 /root/.hanako 与
 * /root/OH-WorkSpace，见 [RuntimeInstaller.replaceRootfs]）→ 重启引擎 → 读 server-info 确认版本。
 * 数据方案：「搬出再放回」（同盘 rename，不删不拷贝）。
 */

/** engine.json 的内容。 */
data class EngineUpdateInfo(
    val version: String,
    val tag: String,
    val sha256: String,
    val size: Long,
    val notes: String,
    /** 下载源，按顺序试；每项是一组分卷 URL（依次拼接成一个 payload）。 */
    val mirrors: List<List<String>>,
)

/** 关于页「引擎更新」一栏的状态机。 */
sealed interface EngineUpdateState {
    data object Idle : EngineUpdateState

    data object Checking : EngineUpdateState

    /** 没有可更新的版本；[installed] 是已装的引擎版本（没装为 null）。 */
    data class UpToDate(val installed: String?) : EngineUpdateState

    /** 清单里的版本比已装的新。 */
    data class Available(val info: EngineUpdateInfo) : EngineUpdateState

    /** 正在下载；拿不到总长时 [progress] 为 null。 */
    data class Downloading(val info: EngineUpdateInfo, val progress: Int?) : EngineUpdateState

    /** 下载完了，正在算 sha256。 */
    data class Verifying(val info: EngineUpdateInfo) : EngineUpdateState

    /** 停引擎、解包、换 rootfs；[progress] 是解包进度（0-100）。 */
    data class Replacing(val info: EngineUpdateInfo, val progress: Int?) : EngineUpdateState

    /** rootfs 换好了，正在等新引擎起来。 */
    data class Restarting(val info: EngineUpdateInfo) : EngineUpdateState

    /** 新引擎起来了、版本对上了。 */
    data class Done(val version: String) : EngineUpdateState

    /** 出错；[info] 非 null 时可以「重试」（缓存里的 payload 还在就不重下）。 */
    data class Failed(val info: EngineUpdateInfo?, val message: String) : EngineUpdateState
}

/** 引擎更新清单源（Gitee → GitHub → Gitea）。 */
private val ENGINE_MANIFEST_URLS = listOf(
    "https://gitee.com/hana-go/hana-go-engine/raw/main/engine.json",
    "https://raw.githubusercontent.com/hana-go/hana-go-engine/main/engine.json",
    "https://hub.eventuath.com/shijibushiji/hana-go-engine/raw/branch/main/engine.json",
)

/** 24h：冷启动静默检查的节流窗口，也是预取缓存的有效期。 */
private const val ENGINE_STALE_MS = 24L * 60 * 60 * 1000

/** 换完 rootfs 后等新引擎起来的时限（含数据迁移，真机参考 13-40 秒）。 */
private const val ENGINE_RESTART_TIMEOUT_MS = 180_000L

/** 等旧 proot 进程退出的时限。 */
private const val ENGINE_EXIT_TIMEOUT_MS = 20_000L

/** 取 JSON 串："key": null 要当空串（optString 对 JSONObject.NULL 会给出 "null"）。 */
private fun oStr(o: JSONObject, key: String): String =
    if (o.isNull(key)) "" else o.optString(key).trim()

/** 解析 engine.json（也用于 prefs 里预取缓存的回读）；字段不全 / 源不合法返回 null。 */
internal fun parseEngineManifest(json: String): EngineUpdateInfo? = try {
    parseEngineManifestObject(JSONObject(json))
} catch (_: Throwable) {
    null
}

private fun parseEngineManifestObject(o: JSONObject): EngineUpdateInfo? {
    val version = oStr(o, "version")
    val tag = oStr(o, "tag")
    val sha256 = oStr(o, "sha256")
    val size = o.optLong("size", 0L)
    if (version.isEmpty() || tag.isEmpty() || sha256.isEmpty() || size <= 0L) return null
    if (version.any { it.isWhitespace() } || version.contains('/') || version.contains("..")) return null
    if (tag.contains('/') || tag.contains("..") || tag.any { it.isWhitespace() }) return null
    val arr = o.optJSONArray("mirrors") ?: return null
    val mirrors = ArrayList<List<String>>()
    for (i in 0 until arr.length()) {
        val m = arr.optJSONArray(i) ?: continue
        val parts = ArrayList<String>()
        var ok = m.length() > 0
        for (j in 0 until m.length()) {
            val u = if (m.isNull(j)) "" else m.optString(j).trim()
            if (u.startsWith("https://") || u.startsWith("http://")) parts.add(u) else ok = false
        }
        if (ok) mirrors.add(parts)
    }
    if (mirrors.isEmpty()) return null
    return EngineUpdateInfo(
        version = version,
        tag = tag,
        sha256 = sha256,
        size = size,
        notes = if (o.isNull("notes")) "" else o.optString("notes"),
        mirrors = mirrors,
    )
}

/** 版本串前三个数字段（"1.6.74-beta" → [1, 6, 74]）；不足的补 0。 */
internal fun engineVersionTriple(v: String): List<Int> {
    val parts = Regex("\\d+").findAll(v.trim()).map { it.value.toIntOrNull() ?: 0 }.take(3).toList()
    return parts + List(3 - parts.size) { 0 }
}

/** 只比前三个数字段；相等返回 0。 */
internal fun compareEngineVersions(a: String, b: String): Int {
    val pa = engineVersionTriple(a)
    val pb = engineVersionTriple(b)
    for (i in 0 until 3) if (pa[i] != pb[i]) return pa[i].compareTo(pb[i])
    return 0
}

/**
 * 清单里的引擎版本比已装的新：串不同且数字段不小于已装的（数字段相同但串不同，=
 * 同版本的 prerelease 变动，算可更新）。没装过（null / 空）不算。
 */
internal fun engineUpdateAvailable(remote: String, installed: String?): Boolean {
    val r = remote.trim()
    val i = installed?.trim().orEmpty()
    if (r.isEmpty() || i.isEmpty() || r == i) return false
    return compareEngineVersions(r, i) >= 0
}

private sealed interface EngineManifestResult {
    data class Ok(val info: EngineUpdateInfo) : EngineManifestResult
    data class Err(val message: String) : EngineManifestResult
}

private data class EnginePrefetch(val info: EngineUpdateInfo, val at: Long)

/**
 * 进程级引擎更新中心。UI 调它（主线程）；网络 / 校验 / 换 rootfs 在 [scope]（IO）里跑。
 * 状态归 [state]，prefs 只记上次检查时间和预取缓存。
 */
object EngineUpdate {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 关于页读它；只由本对象写。 */
    var state by mutableStateOf<EngineUpdateState>(EngineUpdateState.Idle)
        private set

    private var checkJob: Job? = null
    private var updateJob: Job? = null

    /** 检查世代 / 更新世代：取消或重新开始时 +1，旧协程据此不再写 state。 */
    @Volatile
    private var checkSeq = 0
    @Volatile
    private var updateToken = 0

    /** 进程启动时调：24h 内的预取缓存把状态填出来（只在 state 还是 Idle 时）。 */
    fun init(context: Context) {
        val app = context.applicationContext
        if (state != EngineUpdateState.Idle) return
        val prefs = InitPrefs(app)
        val cache = decodePrefetch(prefs.engineUpdatePrefetch) ?: return
        if (System.currentTimeMillis() - cache.at >= ENGINE_STALE_MS) return
        state = resolve(cache.info, EngineFiles.readInstalledVersion(app))
    }

    /** 冷启动静默查：24h 内查过就不查；失败静默（不写时间戳，下次启动再试）。 */
    fun prefetchIfStale(context: Context) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        val now = System.currentTimeMillis()
        val last = prefs.engineUpdateLastCheckMs
        if (last > 0 && now - last < ENGINE_STALE_MS) return
        if (!RuntimeInstaller.isInstalled(app)) return
        scope.launch {
            when (val r = fetchManifest()) {
                is EngineManifestResult.Ok -> {
                    prefs.engineUpdateLastCheckMs = now
                    prefs.engineUpdatePrefetch = encodePrefetch(r.info, now)
                    if (state == EngineUpdateState.Idle) {
                        state = resolve(r.info, EngineFiles.readInstalledVersion(app))
                    }
                }
                is EngineManifestResult.Err -> Unit // 静默
            }
        }
    }

    /**
     * 拉清单（关于页打开时自动查 / 点「检查」）。下载、换 rootfs、重启期间不打断。
     * [quiet]=true 不把画面顶成「检查中…」；[quiet] 刷新不把「已更新到 x」顶成「已是最新」。
     */
    fun checkNow(context: Context, quiet: Boolean = false) {
        val app = context.applicationContext
        if (!RuntimeInstaller.isInstalled(app)) {
            state = EngineUpdateState.UpToDate(null)
            return
        }
        when (state) {
            is EngineUpdateState.Downloading, is EngineUpdateState.Verifying,
            is EngineUpdateState.Replacing, is EngineUpdateState.Restarting -> return
            else -> Unit
        }
        val oldInfo = stateInfo(state)
        val oldAvailable = state as? EngineUpdateState.Available
        checkJob?.cancel()
        val seq = ++checkSeq
        if (!quiet && oldAvailable == null && state !is EngineUpdateState.Done) {
            state = EngineUpdateState.Checking
        }
        checkJob = scope.launch {
            val now = System.currentTimeMillis()
            when (val r = fetchManifest()) {
                is EngineManifestResult.Ok -> {
                    if (seq != checkSeq) return@launch
                    val prefs = InitPrefs(app)
                    prefs.engineUpdateLastCheckMs = now
                    prefs.engineUpdatePrefetch = encodePrefetch(r.info, now)
                    // 拉清单期间更新可能已经开跑：别把进行中的状态顶回 Available / UpToDate
                    if (isBusyState(state)) return@launch
                    val next = resolve(r.info, installedVersion(app))
                    val cur = state
                    state = if (quiet && cur is EngineUpdateState.Done && next is EngineUpdateState.UpToDate) cur else next
                }
                is EngineManifestResult.Err -> {
                    if (seq != checkSeq) return@launch
                    if (isBusyState(state)) return@launch
                    val cur = state
                    state = oldAvailable ?: (cur as? EngineUpdateState.Done)
                        ?: EngineUpdateState.Failed(oldInfo, "检查失败：${r.message}")
                }
            }
        }
    }

    /**
     * 下载 + 校验 + 换 rootfs + 重启，一路做完写 [EngineUpdateState.Done]。
     * 下载阶段可以 [cancelUpdate]；进入换 rootfs 后不可取消。
     */
    fun startUpdate(context: Context, info: EngineUpdateInfo) {
        val app = context.applicationContext
        if (!RuntimeInstaller.isInstalled(app)) {
            state = EngineUpdateState.Failed(info, "引擎还没装好，不能更新")
            return
        }
        // 作废还在路上的「检查」：否则清单回来会把正在进行的更新状态顶回 Available
        checkJob?.cancel()
        checkSeq++
        updateJob?.cancel()
        val token = ++updateToken
        state = EngineUpdateState.Downloading(info, null)
        updateJob = scope.launch {
            val dir = File(app.cacheDir, "engine-update").apply { mkdirs() }
            val dest = File(dir, "rootfs-arm64.payload")
            // 清掉历次残留（旧 .part / 其它文件），只留目标文件（缓存命中时不重下）
            dir.listFiles()?.forEach { f -> if (f.name != dest.name) f.delete() }
            var engineStopConfirmed = false
            var stopAttempted = false
            try {
                if (updateToken != token) return@launch
                val payload = ensureDownloaded(app, info, dest, token) ?: return@launch
                if (updateToken != token) return@launch
                // 停引擎 → 换 rootfs → 重启 → 等新版起来
                state = EngineUpdateState.Replacing(info, 0)
                EngineHost.phase = EnginePhase.INSTALLING
                EngineHost.installProgress = 0
                stopAttempted = true
                stopEngineAndWait(app)
                engineStopConfirmed = true
                if (updateToken != token) return@launch
                RuntimeInstaller.replaceRootfs(
                    app,
                    payload,
                    onLog = { EngineHost.log(it) },
                    onProgress = { pct ->
                        if (pct != null) EngineHost.installProgress = pct
                        if (updateToken == token) state = EngineUpdateState.Replacing(info, pct)
                    },
                    expectedVersion = info.version,
                )
                payload.delete()
                if (updateToken != token) return@launch
                state = EngineUpdateState.Restarting(info)
                EngineHost.installProgress = null
                EngineHost.phase = EnginePhase.STARTING
                startEngineService(app)
                val err = awaitNewEngine(app, info, token)
                if (updateToken != token) return@launch
                if (err == null) {
                    // 新引擎起来了、版本也对上了：才删留存的旧 rootfs
                    runCatching { RuntimeInstaller.dropPreviousRootfs(app) }
                    state = EngineUpdateState.Done(info.version)
                } else {
                    state = EngineUpdateState.Failed(info, err)
                }
            } catch (c: CancellationException) {
                if (updateToken == token) {
                    val info0 = (state as? EngineUpdateState.Downloading)?.info
                    state = if (info0 != null) EngineUpdateState.Available(info0) else EngineUpdateState.Failed(info, "已取消")
                }
            } catch (t: Throwable) {
                if (updateToken == token) {
                    val msg = t.message ?: t.javaClass.simpleName
                    state = EngineUpdateState.Failed(info, msg)
                    runCatching {
                        when {
                            engineStopConfirmed -> {
                                // 引擎已停：失败多半在换 rootfs。重新拉服务，boot 里的 recover 会把半截的替换收拾回旧 rootfs。
                                EngineHost.installProgress = null
                                EngineHost.phase = EnginePhase.STARTING
                                startEngineService(app)
                            }
                            stopAttempted -> {
                                // 真去停过但没确认停下来（停引擎超时）：不在同一 rootfs 上再起一个 proot，交给界面的「重试」
                                EngineHost.installProgress = null
                                EngineHost.phase = EnginePhase.ERROR
                                EngineHost.lastError = msg
                            }
                            // 下载 / 校验阶段就失败：引擎压根没被碰过，phase / lastError 不动
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    /** 取消下载：只在「正在下载」时有效，state 回 [EngineUpdateState.Available]。换 rootfs 之后不可取消。 */
    fun cancelUpdate() {
        val info = (state as? EngineUpdateState.Downloading)?.info ?: return
        updateToken++
        updateJob?.cancel()
        updateJob = null
        state = EngineUpdateState.Available(info)
    }

    // ---- 内部 ----

    /** 正在下载 / 校验 / 换 rootfs / 重启：这些阶段清单结果不能把状态顶掉。 */
    private fun isBusyState(s: EngineUpdateState): Boolean =
        s is EngineUpdateState.Downloading || s is EngineUpdateState.Verifying ||
            s is EngineUpdateState.Replacing || s is EngineUpdateState.Restarting

    /** 已装的引擎版本（没装或读不到为 null）。 */
    private fun installedVersion(app: Context): String? = EngineFiles.readInstalledVersion(app)

    private fun resolve(info: EngineUpdateInfo?, installed: String?): EngineUpdateState = when {
        info == null -> EngineUpdateState.UpToDate(installed)
        engineUpdateAvailable(info.version, installed) -> EngineUpdateState.Available(info)
        else -> EngineUpdateState.UpToDate(installed ?: info.version)
    }

    private fun stateInfo(s: EngineUpdateState): EngineUpdateInfo? = when (s) {
        is EngineUpdateState.Available -> s.info
        is EngineUpdateState.Downloading -> s.info
        is EngineUpdateState.Verifying -> s.info
        is EngineUpdateState.Replacing -> s.info
        is EngineUpdateState.Restarting -> s.info
        is EngineUpdateState.Failed -> s.info
        else -> null
    }

    /**
     * 缓存里的 payload 完整且 sha256 对得上就直接用（重试时不重下 250 MB）；否则按 mirrors 顺序下载。
     * 取消（token 变了）返回 null。
     */
    private fun ensureDownloaded(app: Context, info: EngineUpdateInfo, dest: File, token: Int): File? {
        if (dest.isFile && dest.length() == info.size) {
            state = EngineUpdateState.Verifying(info)
            val cached = runCatching { EngineDownloader.sha256(dest) }.getOrNull()
            if (updateToken != token) return null
            if (cached != null && cached.equals(info.sha256, ignoreCase = true)) return dest
            dest.delete()
        }
        var lastErr: String? = null
        for (parts in info.mirrors) {
            if (updateToken != token) return null
            val part = File(dest.path + ".$token.part")
            part.delete()
            state = EngineUpdateState.Downloading(info, null)
            try {
                FileOutputStream(part).use { out ->
                    for ((pi, url) in parts.withIndex()) {
                        val conn = open(url)
                        try {
                            val total = conn.contentLengthLong
                            var got = 0L
                            var lastPct = -1
                            conn.inputStream.use { input ->
                                val buf = ByteArray(1 shl 16)
                                while (true) {
                                    if (updateToken != token) throw CancellationException("取消下载")
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    got += n
                                    if (total > 0) {
                                        val frac = got.toDouble() / total.toDouble()
                                        val pct = (((pi + frac) * 100.0) / parts.size).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            state = EngineUpdateState.Downloading(info, pct)
                                        }
                                    }
                                }
                            }
                            if (total > 0 && got != total) throw IOException("第 ${pi + 1} 卷下载不完整（$got/$total）")
                        } finally {
                            conn.disconnect()
                        }
                    }
                }
                if (updateToken != token) {
                    part.delete()
                    return null
                }
                state = EngineUpdateState.Verifying(info)
                val gotHash = EngineDownloader.sha256(part)
                if (updateToken != token) {
                    part.delete()
                    return null
                }
                if (!gotHash.equals(info.sha256, ignoreCase = true)) throw IOException("sha256 不符")
                if (part.length() != info.size) throw IOException("大小不符（${part.length()}，应为 ${info.size}）")
                dest.delete()
                if (!part.renameTo(dest)) throw IOException("重命名失败")
                if (updateToken != token) return null
                return dest
            } catch (c: CancellationException) {
                part.delete()
                throw c
            } catch (t: Throwable) {
                part.delete()
                lastErr = t.message ?: t.javaClass.simpleName
                EngineHost.log("[update] 引擎下载失败: $lastErr")
            }
        }
        throw IOException("下载失败：${lastErr ?: "没有可用的下载源"}")
    }

    /** 停前台服务并等旧 proot 进程真正退出（换 rootfs 前它必须放开旧文件）。 */
    private fun stopEngineAndWait(app: Context) {
        if (!EngineHost.running && EngineHost.port == null) return
        val t0 = System.currentTimeMillis()
        app.stopService(Intent(app, HanaEngineService::class.java))
        while (System.currentTimeMillis() - t0 < ENGINE_EXIT_TIMEOUT_MS) {
            if (EngineHost.exitedAt >= t0 && !EngineHost.running && EngineHost.port == null) return
            Thread.sleep(200)
        }
        throw IOException("引擎没能停下来（${ENGINE_EXIT_TIMEOUT_MS / 1000} 秒超时）")
    }

    private fun startEngineService(app: Context) {
        val svc = Intent(app, HanaEngineService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(svc) else app.startService(svc)
    }

    /** 等新引擎 READY 且 server-info.json 的版本对上；返回错误消息，成功返回 null。 */
    private fun awaitNewEngine(app: Context, info: EngineUpdateInfo, token: Int): String? {
        val deadline = System.currentTimeMillis() + ENGINE_RESTART_TIMEOUT_MS
        var lastSeen: String? = null
        while (System.currentTimeMillis() < deadline) {
            if (updateToken != token) return "已取消"
            if (EngineHost.phase == EnginePhase.ERROR) {
                return "更新后引擎没能启动：${EngineHost.lastError ?: "未知错误"}"
            }
            if (EngineHost.phase == EnginePhase.READY && EngineHost.port != null) {
                val running = EngineFiles.readRunningVersion(app)
                lastSeen = running
                if (running == info.version) return null
            }
            Thread.sleep(500)
        }
        return if (lastSeen != null && lastSeen != info.version) {
            "引擎已启动，但版本是 $lastSeen（预期 ${info.version}）"
        } else {
            "等待新引擎启动超时"
        }
    }

    private fun encodePrefetch(info: EngineUpdateInfo, at: Long): String {
        val o = JSONObject()
            .put("at", at)
            .put("version", info.version)
            .put("tag", info.tag)
            .put("sha256", info.sha256)
            .put("size", info.size)
            .put("notes", info.notes)
        val arr = JSONArray()
        info.mirrors.forEach { parts -> arr.put(JSONArray(parts)) }
        o.put("mirrors", arr)
        return o.toString()
    }

    private fun decodePrefetch(raw: String?): EnginePrefetch? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val info = parseEngineManifestObject(o) ?: return null
            EnginePrefetch(info, o.optLong("at", 0L))
        } catch (_: Throwable) {
            null
        }
    }

    /** 按源顺序拉清单：前一个源失败（网络 / 非 200 / 内容不是合法清单）换下一个。 */
    private fun fetchManifest(): EngineManifestResult {
        var lastMsg = "引擎更新清单获取失败"
        for (url in ENGINE_MANIFEST_URLS) {
            try {
                val conn = open(url)
                try {
                    val len = conn.contentLengthLong
                    if (len > 1L shl 20) throw IOException("清单过大（$len 字节）")
                    val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    val info = parseEngineManifest(body) ?: throw IOException("清单格式不对")
                    return EngineManifestResult.Ok(info)
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                lastMsg = t.message ?: t.javaClass.simpleName
            }
        }
        return EngineManifestResult.Err(lastMsg)
    }

    /** 打开 url（15s connect、最多跟 5 次重定向）；非 200 抛 [IOException]（同 AppUpdate.open）。 */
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
