package com.hanago.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 壳 APK 自更新（hana-go-core/docs/design/update.md §1「界面与流程」）。
 *
 * 渠道两档：稳定版（默认，只认正式版）/ 先行版（跟最新 release，含 prerelease）。
 * 版本清单是仓库 main 分支的静态 update.json；源顺序 Gitee → GitHub → eventuath。
 * 下载到 cacheDir/update，sha256 对上才拉起系统安装器（不做静默自更新）。
 */

/** 更新渠道。`wire` 是 update.json 的 channels 键，也是 prefs 里存的值。 */
enum class UpdateChannel(val wire: String, val label: String) {
    Stable("stable", "稳定版"),
    Beta("beta", "先行版");

    companion object {
        /** null / 未知一律回稳定版。 */
        fun parse(wire: String?): UpdateChannel = entries.firstOrNull { it.wire == wire } ?: Stable
    }
}

/** update.json 里 `channels.<wire>` 的一条。 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val prerelease: Boolean,
    val tag: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
    val notes: String,
)

/** update.json 顶层 `history[]` 的一条（关于页「历史版本」用）。 */
data class UpdateHistoryEntry(
    val versionCode: Int,
    val versionName: String,
    val prerelease: Boolean,
    val tag: String,
    val notes: String,
)

/** 历史版本最多留几条（和 CI 写回 update.json 时的截断长度一致）。 */
private const val HISTORY_MAX = 20

/** 关于页「更新」一栏的状态机。 */
sealed interface UpdateState {
    /** 还没查过。 */
    data object Idle : UpdateState

    /** 正在查清单。 */
    data object Checking : UpdateState

    /** 没有可装的版本；[text] 是「已是最新」或「已是最新（暂无正式版）」。 */
    data class UpToDate(val text: String) : UpdateState

    /** 清单里有比当前 versionCode 新的版本。 */
    data class Available(val info: UpdateInfo) : UpdateState

    /** 正在下载；拿不到总长时 [progress] 为 null。 */
    data class Downloading(val info: UpdateInfo, val progress: Int?) : UpdateState

    /** 下载完了，正在算 sha256。 */
    data class Verifying(val info: UpdateInfo) : UpdateState

    /** 已拉起系统安装器。 */
    data class InstallLaunching(val info: UpdateInfo) : UpdateState

    /** 覆盖安装完成（当前 versionCode 已到目标）。 */
    data class Installed(val versionName: String) : UpdateState

    /** 拉起过安装器但没装上（被取消 / 还没装上）。 */
    data class InstallInterrupted(val info: UpdateInfo?) : UpdateState

    /** 出错（下载失败 / 检查失败 / 没给「安装未知应用」权限）。 */
    data class Failed(val info: UpdateInfo?, val message: String) : UpdateState
}

/** 剥掉 markdown 符号后按行排（不引渲染库）；空行丢掉。 */
internal fun cleanNotes(notes: String): List<String> = notes.lines()
    .map { raw ->
        var s = raw.trim()
        s = MD_QUOTE.replace(s, "")
        s = MD_HEADING.replace(s, "")
        s = MD_BULLET.replace(s, "")
        s = s.replace("**", "").replace("__", "").replace("`", "")
        s.trim()
    }
    .filter { it.isNotEmpty() }

private val MD_HEADING = Regex("^#{1,6}\\s*")
private val MD_BULLET = Regex("^([-*+]|\\d+\\.)\\s+")
private val MD_QUOTE = Regex("^>\\s*")

private val PRERELEASE_CODE = Regex("^(alpha|beta|rc)\\d*$")

/**
 * 当前装着的版本是不是「先行版」（ADR-0014 口径）：只看版本串里**自己版本号那一段**——
 * `0.4.0-alpha-1.5.118-beta` → true（alpha 是壳的代号）；`1.0.0-1.5.118-beta` → false
 * （`1.5.118-beta` 是引擎适配版本，自带的 -beta 不算）。`0.5.0` → false。
 */
internal fun parseOwnPrerelease(versionName: String): Boolean {
    val s = versionName.trim().removePrefix("v").removePrefix("V")
    val dash = s.indexOf('-')
    if (dash < 0) return false
    val head = s.substring(dash + 1).substringBefore('-').trim().lowercase()
    return head.isNotEmpty() && PRERELEASE_CODE.matches(head)
}

/** 清单里的版本比当前新。 */
internal fun updateAvailable(info: UpdateInfo, currentVersionCode: Int): Boolean =
    info.versionCode > currentVersionCode

/**
 * 解析 update.json 里 [channel] 那一条；缺键 / 为 null / 字段不全 / 非法 JSON 都返回 null
 *（null = 该渠道暂无版本，或清单本身坏了——调用方要区分时先自己 JSONObject(body) 一遍）。
 */
internal fun parseManifest(json: String, channel: UpdateChannel): UpdateInfo? {
    return try {
        val channels = JSONObject(json).optJSONObject("channels") ?: return null
        parseManifestEntry(channels.optJSONObject(channel.wire))
    } catch (_: Throwable) {
        null
    }
}

/** 解析 channels 下的一条（也用于 prefs 里预取缓存的回读）。 */
private fun parseManifestEntry(entry: JSONObject?): UpdateInfo? {
    if (entry == null) return null
    val versionCode = entry.optInt("versionCode", 0)
    val versionName = str(entry, "versionName")
    val tag = str(entry, "tag")
    val fileName = str(entry, "file")
    val sha256 = str(entry, "sha256")
    if (versionCode <= 0 || versionName.isEmpty() || tag.isEmpty() || fileName.isEmpty() || sha256.isEmpty()) {
        return null
    }
    // 清单走 HTTPS 可信源，这两个检查只是防个路径穿越 / 拼 URL 跑偏
    if (fileName.contains('/') || fileName.contains('\\') || fileName.startsWith(".") || fileName.contains("..")) return null
    if (tag.contains('/') || tag.contains("..") || tag.any { it.isWhitespace() }) return null
    return UpdateInfo(
        versionCode = versionCode,
        versionName = versionName,
        prerelease = entry.optBoolean("prerelease", false),
        tag = tag,
        fileName = fileName,
        size = entry.optLong("size", 0L),
        sha256 = sha256,
        notes = if (entry.isNull("notes")) "" else entry.optString("notes"),
    )
}

/**
 * 解析 update.json 顶层 `history` 数组（新的在前）。每项要 versionCode>0 且 versionName 非空，否则跳过；
 * 按 versionCode 去重（先出现的算）；最多取 [HISTORY_MAX] 条；缺 history 键 / 非法 JSON → 空。
 */
internal fun parseHistory(json: String): List<UpdateHistoryEntry> {
    val root = try {
        JSONObject(json)
    } catch (_: Throwable) {
        return emptyList()
    }
    return parseHistoryArray(root.optJSONArray("history"))
}

/** 解析 `history` 数组本身（也用于预取缓存的回读）。 */
private fun parseHistoryArray(arr: JSONArray?): List<UpdateHistoryEntry> {
    if (arr == null) return emptyList()
    val out = ArrayList<UpdateHistoryEntry>()
    val seen = HashSet<Int>()
    for (i in 0 until arr.length()) {
        val item = arr.optJSONObject(i) ?: continue
        val versionCode = item.optInt("versionCode", 0)
        val versionName = str(item, "versionName")
        if (versionCode <= 0 || versionName.isEmpty()) continue
        if (!seen.add(versionCode)) continue
        out.add(
            UpdateHistoryEntry(
                versionCode = versionCode,
                versionName = versionName,
                prerelease = item.optBoolean("prerelease", false),
                tag = str(item, "tag"),
                notes = if (item.isNull("notes")) "" else item.optString("notes"),
            )
        )
        if (out.size >= HISTORY_MAX) break
    }
    return out
}

/** `"key": null` 要当空串（optString 对 JSONObject.NULL 会给出 "null"）。 */
private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key).trim()

/** 清单源（逐个试，前一个失败换下一个）。 */
private val MANIFEST_URLS = listOf(
    "https://gitee.com/hana-go/hana-go-app/raw/main/update.json",
    "https://raw.githubusercontent.com/hana-go/hana-go-app/main/update.json",
    "https://hub.eventuath.com/shijibushiji/hanago-apk-ci/raw/branch/main/update.json",
)

/** APK 下载源（`<base>/releases/download/<tag>/<file>`）；顺序 Gitee → GitHub → eventuath。 */
private val DOWNLOAD_BASES = listOf(
    "https://gitee.com/hana-go/hana-go-app",
    "https://github.com/hana-go/hana-go-app",
    "https://hub.eventuath.com/shijibushiji/hanago-apk-ci",
)

/** 24h：冷启动静默检查的节流窗口，也是预取缓存的有效期。 */
private const val STALE_MS = 24L * 60 * 60 * 1000

private sealed interface FetchResult {
    /** 清单拿到了；`info` 为 null 表示该渠道暂无版本；[history] 是顶层 `history` 数组（缺键 / 坏项 → 空）。 */
    data class Ok(val info: UpdateInfo?, val history: List<UpdateHistoryEntry> = emptyList()) : FetchResult

    /** 所有源都失败。 */
    data class Err(val message: String) : FetchResult
}

private data class PrefetchCache(
    val channel: UpdateChannel,
    val info: UpdateInfo?,
    val at: Long,
    val history: List<UpdateHistoryEntry> = emptyList(),
)

/** 装着的壳版本（读不到时给 0 / 空串）；待安装记录也用它。 */
private data class AppVersion(val versionCode: Int, val versionName: String)

/**
 * 进程级壳更新中心。UI 调它（主线程）；网络 / 校验在 [scope]（IO）里跑。
 * 状态归 [state]，prefs 只记渠道、上次检查时间、预取缓存和待安装记录。
 */
object AppUpdate {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 关于页读它；只由本对象写。 */
    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** 历史版本列表（update.json 的 history，新的在前）；关于页「历史版本」读它。只由本对象写。 */
    var history by mutableStateOf<List<UpdateHistoryEntry>>(emptyList())
        private set

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /** 检查世代 / 下载世代：取消或重新开始时 +1，旧协程据此不再写 state。主线程写、IO 线程读，所以加 @Volatile。 */
    @Volatile
    private var checkSeq = 0
    @Volatile
    private var downloadToken = 0

    /**
     * 进程启动时调：核对上次「已拉起安装器」的记录——当前 versionCode 已到目标 → [UpdateState.Installed]；
     * 否则 [UpdateState.InstallInterrupted]。没有记录时先拿 24h 内的预取缓存把 state 填出来（只在不处于其它状态时）。
     */
    fun init(context: Context) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        val cur = currentVersion(app)
        val cache = decodePrefetch(prefs.updatePrefetch)
        // 历史版本跟渠道无关：缓存里有就先填上（冷启动不联网也能看历史）
        if (cache != null && cache.history.isNotEmpty()) history = cache.history
        val pending = decodePending(prefs.updatePendingInstall)
        if (pending != null) {
            settlePending(prefs, cur, pending)
            return
        }
        if (state != UpdateState.Idle) return
        if (cache == null) return
        if (cache.channel != prefs.updateChannel) return
        if (System.currentTimeMillis() - cache.at >= STALE_MS) return
        state = resolveState(cache.info, cache.channel, cur.versionCode)
    }

    /**
     * 冷启动静默查：24h 内查过就不查；否则按当前渠道拉清单，结果 + 时间戳写 prefs；
     * 失败静默（不改 state、不写时间戳，下次启动再试）。只有用户还没操作过（state 仍是 Idle）才把结果写进 state。
     */
    fun prefetchIfStale(context: Context) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        val now = System.currentTimeMillis()
        val last = prefs.updateLastCheckMs
        if (last > 0 && now - last < STALE_MS) return
        val channel = prefs.updateChannel
        scope.launch {
            when (val r = fetchManifest(channel)) {
                is FetchResult.Ok -> {
                    prefs.updateLastCheckMs = now
                    prefs.updatePrefetch = encodePrefetch(channel, r.info, now, r.history)
                    // 清单里没有 history（旧清单）时别把已有的历史抹掉
                    if (r.history.isNotEmpty()) history = r.history
                    if (state == UpdateState.Idle) {
                        state = resolveState(r.info, channel, currentVersion(app).versionCode)
                    }
                }
                is FetchResult.Err -> Unit // 静默
            }
        }
    }

    /**
     * 无条件拉清单（关于页打开 / 点「检查更新」/ 切渠道）。
     * 下载 / 校验期间不打断；[quiet]=true（关于页打开时的自动刷新）不把画面顶成「检查中…」。
     * 全失败时旧的 Available 保留，否则 [UpdateState.Failed]。
     */
    fun checkNow(context: Context, quiet: Boolean = false) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        val channel = prefs.updateChannel
        // 进关于页时先把「已拉起安装器」结算掉（about 页可能在上次安装期间被销毁，那时收不到 ON_RESUME）
        if (state is UpdateState.InstallLaunching) {
            val pending = decodePending(prefs.updatePendingInstall)
            if (pending != null) settlePending(prefs, currentVersion(app), pending)
        }
        when (state) {
            is UpdateState.Downloading, is UpdateState.Verifying, is UpdateState.InstallLaunching -> return
            else -> Unit
        }
        val oldInfo = stateInfo(state)
        val oldAvailable = state as? UpdateState.Available
        checkJob?.cancel()
        val seq = ++checkSeq
        // 已有可看的新版块 / 已更新 / 安装未完成，或 quiet 的后台刷新：不把画面顶成「检查中…」
        if (!quiet && oldAvailable == null && state !is UpdateState.Installed && state !is UpdateState.InstallInterrupted) {
            state = UpdateState.Checking
        }
        checkJob = scope.launch {
            val now = System.currentTimeMillis()
            when (val r = fetchManifest(channel)) {
                is FetchResult.Ok -> {
                    if (seq != checkSeq) return@launch
                    prefs.updateLastCheckMs = now
                    prefs.updatePrefetch = encodePrefetch(channel, r.info, now, r.history)
                    // 清单里没有 history（旧清单）时别把已有的历史抹掉
                    if (r.history.isNotEmpty()) history = r.history
                    val next = resolveState(r.info, channel, currentVersion(app).versionCode)
                    // 刚升级完（Installed）时，关于页打开的静默刷新不要把它顶成「已是最新」；手动检查/切渠道照常显示结果
                    val cur = state
                    state = if (quiet && cur is UpdateState.Installed && next is UpdateState.UpToDate) cur else next
                }
                is FetchResult.Err -> {
                    if (seq != checkSeq) return@launch
                    // 同样：quiet 刷新失败时不要把刚升级的「已更新到 x.y.z」顶成「检查失败」
                    val cur = state
                    state = oldAvailable ?: (cur as? UpdateState.Installed)
                        ?: UpdateState.Failed(oldInfo, "检查失败：${r.message}")
                }
            }
        }
    }

    /** 存渠道，立刻重查。 */
    fun setChannel(context: Context, channel: UpdateChannel) {
        val app = context.applicationContext
        InitPrefs(app).updateChannel = channel
        checkNow(app)
    }

    /**
     * 下载 + 校验 + 拉起安装器。按源顺序试，sha256 不匹配就删掉换下一个源；半截包用 `.part`，失败 / 取消都删。
     * 取消后 state 回 [UpdateState.Available]。
     */
    fun downloadUpdate(context: Context, info: UpdateInfo) {
        val app = context.applicationContext
        downloadJob?.cancel()
        val token = ++downloadToken
        state = UpdateState.Downloading(info, null)
        downloadJob = scope.launch {
            val dir = File(app.cacheDir, "update").apply { mkdirs() }
            val dest = File(dir, info.fileName)
            // 清掉以前版本的残留（别的 apk / part），只留目标文件
            dir.listFiles()?.forEach { f ->
                if (f.name != dest.name && !f.name.startsWith(dest.name + ".")) f.delete()
            }
            // 缓存里已经有完整且校验过的包（上次点安装失败 / 重试）：直接去安装，不重下 100 MB
            if (downloadToken != token) return@launch
            if (dest.isFile && dest.length() > 0 && (info.size <= 0L || dest.length() == info.size)) {
                state = UpdateState.Verifying(info)
                val cachedHash = runCatching { EngineDownloader.sha256(dest) }.getOrNull()
                if (downloadToken != token) return@launch
                if (cachedHash != null && cachedHash.equals(info.sha256, ignoreCase = true)) {
                    install(app, dest, info)
                    return@launch
                }
                dest.delete()
            }
            var lastErr: String? = null
            for (base in DOWNLOAD_BASES) {
                // .part 带世代号：重入时新旧协程不会互删对方的半截包
                val part = File(dest.path + ".$token.part")
                part.delete()
                if (downloadToken != token) return@launch
                // 换源重下：回到「正在下载」（上一下源的 sha256 不符时状态停在「校验中…」）
                if (downloadToken == token) state = UpdateState.Downloading(info, null)
                try {
                    val conn = open("$base/releases/download/${info.tag}/${info.fileName}")
                    try {
                        val total = conn.contentLengthLong
                        var got = 0L
                        var lastPct = -1
                        FileOutputStream(part).use { out ->
                            conn.inputStream.use { input ->
                                val buf = ByteArray(1 shl 16)
                                while (true) {
                                    if (!isActive || downloadToken != token) throw CancellationException("取消下载")
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    got += n
                                    if (total > 0) {
                                        val pct = ((got * 100) / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            state = UpdateState.Downloading(info, pct)
                                        }
                                    }
                                }
                            }
                        }
                        if (total > 0 && got != total) throw IOException("下载不完整（$got/$total）")
                    } finally {
                        conn.disconnect()
                    }
                    if (downloadToken != token) {
                        part.delete()
                        return@launch
                    }
                    state = UpdateState.Verifying(info)
                    val gotHash = EngineDownloader.sha256(part)
                    if (!gotHash.equals(info.sha256, ignoreCase = true)) throw IOException("sha256 不符")
                    dest.delete()
                    if (!part.renameTo(dest)) throw IOException("重命名失败")
                    if (downloadToken != token) return@launch
                    install(app, dest, info)
                    return@launch
                } catch (c: CancellationException) {
                    part.delete()
                    if (downloadToken == token) state = UpdateState.Available(info)
                    return@launch
                } catch (t: Throwable) {
                    lastErr = t.message ?: t.javaClass.simpleName
                    part.delete()
                }
            }
            if (downloadToken == token) state = UpdateState.Failed(info, "下载失败：${lastErr ?: "未知错误"}")
        }
    }

    /** 取消下载：删 `.part`，state 回 [UpdateState.Available]。 */
    fun cancelDownload() {
        val info = (state as? UpdateState.Downloading)?.info ?: (state as? UpdateState.Verifying)?.info ?: return
        downloadToken++
        downloadJob?.cancel()
        downloadJob = null
        state = UpdateState.Available(info)
    }

    /**
     * 拉起系统安装器：先用 prefs 记下待安装目标（`update_pending_install`），再由 FileProvider 给 content:// URI。
     * 抛异常（多半是没给「安装未知应用」权限）→ 试着跳系统设置页，state = [UpdateState.Failed]。
     */
    fun install(context: Context, file: File, info: UpdateInfo) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        // 没给「安装未知应用」权限时，系统安装器只会弹一个看不懂的拒绝页；干脆直接提示 + 跳设置
        if (!app.packageManager.canRequestPackageInstalls()) {
            prefs.updatePendingInstall = null
            state = UpdateState.Failed(info, "需要允许安装未知应用")
            openUnknownSourcesSettings(app)
            return
        }
        prefs.updatePendingInstall = JSONObject()
            .put("versionCode", info.versionCode)
            .put("versionName", info.versionName)
            .toString()
        state = UpdateState.InstallLaunching(info)
        try {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
        } catch (_: Throwable) {
            // 安装器没起来（没授权 / 没入口）：记录作废，带用户去「安装未知应用」设置页
            prefs.updatePendingInstall = null
            openUnknownSourcesSettings(app)
            state = UpdateState.Failed(info, "需要允许安装未知应用")
        }
    }

    private fun openUnknownSourcesSettings(app: Context) {
        try {
            app.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {
        }
    }

    /** 从安装器 / 设置页回来时（ON_RESUME）：按当前 versionCode 对照待安装记录。 */
    fun onResume(context: Context) {
        val app = context.applicationContext
        val prefs = InitPrefs(app)
        val pending = decodePending(prefs.updatePendingInstall) ?: return
        settlePending(prefs, currentVersion(app), pending)
    }

    /**
     * 结算「已拉起安装器」的记录：当前 versionCode 达到（或跨过）目标 → [UpdateState.Installed] 并清记录；
     * 没到 → [UpdateState.InstallInterrupted]。
     */
    private fun settlePending(prefs: InitPrefs, cur: AppVersion, pending: AppVersion) {
        if (cur.versionCode >= pending.versionCode) {
            prefs.updatePendingInstall = null
            state = UpdateState.Installed(pending.versionName)
        } else {
            val info = when (val s = state) {
                is UpdateState.InstallLaunching -> s.info
                is UpdateState.InstallInterrupted -> s.info
                else -> null
            }
            state = UpdateState.InstallInterrupted(info)
        }
    }

    /** [UpdateState.InstallInterrupted] 的「重试」：缓存里的包还在就再拉一次安装器，否则重新查。 */
    fun retryInstall(context: Context) {
        val app = context.applicationContext
        val info = (state as? UpdateState.InstallInterrupted)?.info
        if (info != null) {
            val f = File(File(app.cacheDir, "update"), info.fileName)
            if (f.isFile) {
                install(app, f, info)
                return
            }
        }
        checkNow(app)
    }

    // ---- 内部 ----

    private fun resolveState(info: UpdateInfo?, channel: UpdateChannel, currentVersionCode: Int): UpdateState = when {
        info == null -> UpdateState.UpToDate(
            if (channel == UpdateChannel.Stable) "已是最新（暂无正式版）" else "已是最新"
        )
        updateAvailable(info, currentVersionCode) -> UpdateState.Available(info)
        else -> UpdateState.UpToDate("已是最新")
    }

    private fun stateInfo(s: UpdateState): UpdateInfo? = when (s) {
        is UpdateState.Available -> s.info
        is UpdateState.Downloading -> s.info
        is UpdateState.Verifying -> s.info
        is UpdateState.InstallLaunching -> s.info
        is UpdateState.InstallInterrupted -> s.info
        is UpdateState.Failed -> s.info
        else -> null
    }

    /** 当前装的版本：versionCode + versionName（读不到给 0 / 空串）。 */
    @Suppress("DEPRECATION")
    private fun currentVersion(context: Context): AppVersion = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        AppVersion(pi.versionCode, pi.versionName.orEmpty())
    } catch (_: Throwable) {
        AppVersion(0, "")
    }

    private fun decodePending(raw: String?): AppVersion? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val code = o.optInt("versionCode", 0)
            if (code <= 0) null else AppVersion(code, str(o, "versionName"))
        } catch (_: Throwable) {
            null
        }
    }

    private fun encodePrefetch(
        channel: UpdateChannel,
        info: UpdateInfo?,
        at: Long,
        history: List<UpdateHistoryEntry>,
    ): String = JSONObject()
        .put("channel", channel.wire)
        .put("info", info?.let { encodeInfo(it) } ?: JSONObject.NULL)
        .put("at", at)
        .put("history", encodeHistory(history))
        .toString()

    private fun encodeHistory(history: List<UpdateHistoryEntry>): JSONArray = JSONArray().also { arr ->
        history.forEach { h ->
            arr.put(
                JSONObject()
                    .put("versionCode", h.versionCode)
                    .put("versionName", h.versionName)
                    .put("prerelease", h.prerelease)
                    .put("tag", h.tag)
                    .put("notes", h.notes)
            )
        }
    }

    private fun encodeInfo(info: UpdateInfo): JSONObject = JSONObject()
        .put("versionCode", info.versionCode)
        .put("versionName", info.versionName)
        .put("prerelease", info.prerelease)
        .put("tag", info.tag)
        .put("file", info.fileName)
        .put("size", info.size)
        .put("sha256", info.sha256)
        .put("notes", info.notes)

    private fun decodePrefetch(raw: String?): PrefetchCache? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val channel = UpdateChannel.parse(if (o.isNull("channel")) null else o.optString("channel"))
            val info = if (o.has("info") && !o.isNull("info")) {
                parseManifestEntry(o.optJSONObject("info")) ?: return null
            } else {
                null
            }
            PrefetchCache(channel, info, o.optLong("at", 0L), parseHistoryArray(o.optJSONArray("history")))
        } catch (_: Throwable) {
            null
        }
    }

    /** 按源顺序拉清单：前一个源失败（网络 / 非 200 / 内容不是 JSON）换下一个。 */
    private fun fetchManifest(channel: UpdateChannel): FetchResult {
        var lastMsg = "更新清单获取失败"
        for (url in MANIFEST_URLS) {
            try {
                val conn = open(url)
                try {
                    val len = conn.contentLengthLong
                    if (len > 1L shl 20) throw IOException("清单过大（$len 字节）")
                    val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    // 200 但内容不是 JSON（镜像错误页）：算这个源失败，别当成「该渠道为空」
                    val root = JSONObject(body)
                    // 同一次 JSONObject 解析里取该渠道条目 + history
                    return FetchResult.Ok(
                        parseManifestEntry(root.optJSONObject("channels")?.optJSONObject(channel.wire)),
                        parseHistoryArray(root.optJSONArray("history")),
                    )
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                lastMsg = t.message ?: t.javaClass.simpleName
            }
        }
        return FetchResult.Err(lastMsg)
    }

    /** 打开 url（15s connect、最多跟 5 次重定向）；非 200 抛 [IOException]（同 EngineDownloader.open）。 */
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
