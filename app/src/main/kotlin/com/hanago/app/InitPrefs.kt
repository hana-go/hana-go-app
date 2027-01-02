package com.hanago.app

import android.content.Context
import org.json.JSONObject

/** 并行设置期间停在哪一页（被杀后回来接着走）。名字与设计文档一致。 */
enum class SetupStep(val wire: String) {
    Mode("mode"),
    Appearance("appearance"),
    DownloadConfirm("download_confirm"),
    Identity("identity"),
    Model("model"),
    Permissions("permissions"),
    Grant("grant"),
    ImportAssistant("import_assistant"),
    Finishing("finishing");

    companion object {
        fun parse(wire: String?): SetupStep? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 壳自己记的首启状态（SharedPreferences `hana_init`）。
 * 与 dsh-go 的 OnboardingPrefs 同构：状态归壳，引擎只给事实。
 */
class InitPrefs(context: Context) {

    private val p = context.applicationContext.getSharedPreferences("hana_init", Context.MODE_PRIVATE)

    /** 点过欢迎页的「开始」。 */
    var welcomeSeen: Boolean
        get() = p.getBoolean("welcome_seen", false)
        set(v) {
            p.edit().putBoolean("welcome_seen", v).apply()
        }

    /** 全新安装还没走过欢迎页（引擎首次解压时置上，点了「开始」清掉）。 */
    var pendingWelcome: Boolean
        get() = p.getBoolean("pending_welcome", false)
        set(v) {
            p.edit().putBoolean("pending_welcome", v).apply()
        }

    /** 在接模型页点了「稍后设置」：以后启动不弹模型页。 */
    var keySkipped: Boolean
        get() = p.getBoolean("key_skipped", false)
        set(v) {
            p.edit().putBoolean("key_skipped", v).apply()
        }

    /** 并行设置断点；null 表示没有进行中的步骤。 */
    var setupStep: SetupStep?
        get() = SetupStep.parse(p.getString("setup_step", null))
        set(v) {
            p.edit().apply {
                if (v == null) remove("setup_step") else putString("setup_step", v.wire)
            }.apply()
        }

    /** 外观：浅色 / 深色 / 跟随系统。 */
    var themeMode: ThemeMode
        get() = ThemeMode.parse(p.getString("theme_mode", null))
        set(v) {
            p.edit().putString("theme_mode", v.wire).apply()
        }

    // ---- 初始化 v2（design/onboarding.md「v2 重画」）新增的状态 ----

    /** 模式选择：目前只有 "local"（本地）；官方云 / 其他设备是敬请期待，不落盘。 */
    var appMode: String?
        get() = p.getString("mode", null)
        set(v) {
            p.edit().apply { if (v == null) remove("mode") else putString("mode", v) }.apply()
        }

    /** 资源下载确认页点了「确认」（后台下载）。 */
    var downloadConfirmed: Boolean
        get() = p.getBoolean("download_confirmed", false)
        set(v) {
            p.edit().putBoolean("download_confirmed", v).apply()
        }

    /** 资源下载确认页点了「稍后」：不下载，走完设置直接进主界面空态。 */
    var downloadSkipped: Boolean
        get() = p.getBoolean("download_skipped", false)
        set(v) {
            p.edit().putBoolean("download_skipped", v).apply()
        }

    /** 10 页能力清单勾了哪些（能力 id 集合）。 */
    var permissionCaps: Set<String>
        get() = p.getStringSet("permission_caps", emptySet())?.toSet() ?: emptySet()
        set(v) {
            p.edit().putStringSet("permission_caps", v).apply()
        }

    /** 9 页「导入助手」的来源（未选为 null）。 */
    var importSource: String?
        get() = p.getString("import_source", null)
        set(v) {
            p.edit().apply { if (v == null) remove("import_source") else putString("import_source", v) }.apply()
        }

    /** 点了「稍后」进主界面：引擎还没装，门禁先看它（主界面空态 + 「下载引擎」提示）。 */
    var enginePending: Boolean
        get() = p.getBoolean("engine_pending", false)
        set(v) {
            p.edit().putBoolean("engine_pending", v).apply()
        }

    /** 外观页的独立开关「启用雷霆大圆角 + 液态玻璃」（叠加在浅/深/跟随系统上）。 */
    var glassUi: Boolean
        get() = p.getBoolean("glass_ui", false)
        set(v) {
            p.edit().putBoolean("glass_ui", v).apply()
        }

    /**
     * v2 壳侧暂存配置（引擎还没就绪也能先填）：JSON 字符串，含 `identity` / `model` 两节。
     * 引擎起来后的收尾阶段由 [SetupWriter] 统一写进引擎，写成功后清掉。
     */
    var pendingSetup: String?
        get() = p.getString("pending_setup", null)
        set(v) {
            p.edit().apply { if (v == null) remove("pending_setup") else putString("pending_setup", v) }.apply()
        }

    // ---- 壳 APK 自更新（docs/design/update.md §1）----

    /** 更新渠道：稳定版（默认）/ 先行版。 */
    var updateChannel: UpdateChannel
        get() = UpdateChannel.parse(p.getString("update_channel", null))
        set(v) {
            p.edit().putString("update_channel", v.wire).apply()
        }

    /** 上次检查更新的时间（ms）；0 表示还没查过。冷启动静默检查按它做 24h 节流。 */
    var updateLastCheckMs: Long
        get() = p.getLong("update_last_check_ms", 0L)
        set(v) {
            p.edit().putLong("update_last_check_ms", v).apply()
        }

    /** 最近一次检查的预取缓存：JSON `{"channel": "...", "info": {...} | null, "at": ms}`。 */
    var updatePrefetch: String?
        get() = p.getString("update_prefetch", null)
        set(v) {
            p.edit().apply { if (v == null) remove("update_prefetch") else putString("update_prefetch", v) }.apply()
        }

    /** 已拉起安装器、等系统装完的记录：JSON `{"versionCode": int, "versionName": "..."}`。 */
    var updatePendingInstall: String?
        get() = p.getString("update_pending_install", null)
        set(v) {
            p.edit().apply { if (v == null) remove("update_pending_install") else putString("update_pending_install", v) }.apply()
        }

    // ---- 引擎 rootfs 更新（docs/design/update.md §2）----

    /** 上次检查引擎更新的时间（ms）；0 表示还没查过。冷启动静默检查按它做 24h 节流。 */
    var engineUpdateLastCheckMs: Long
        get() = p.getLong("engine_update_last_check_ms", 0L)
        set(v) {
            p.edit().putLong("engine_update_last_check_ms", v).apply()
        }

    /** 最近一次引擎更新检查的预取缓存：engine.json 的内容 + `at`（ms）。 */
    var engineUpdatePrefetch: String?
        get() = p.getString("engine_update_prefetch", null)
        set(v) {
            p.edit().apply { if (v == null) remove("engine_update_prefetch") else putString("engine_update_prefetch", v) }.apply()
        }

    /** 把 pendingSetup 的一节（identity / model）替成 obj。 */
    fun putPendingSection(section: String, obj: JSONObject) {
        val root = try {
            JSONObject(pendingSetup ?: "{}")
        } catch (_: Throwable) {
            JSONObject()
        }
        root.put(section, obj)
        pendingSetup = root.toString()
    }

    /** 读 pendingSetup 的一节；没存过返回 null。 */
    fun pendingSection(section: String): JSONObject? = try {
        JSONObject(pendingSetup ?: "{}").optJSONObject(section)
    } catch (_: Throwable) {
        null
    }
}
