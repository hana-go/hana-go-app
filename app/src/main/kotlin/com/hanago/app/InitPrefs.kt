package com.hanago.app

import android.content.Context

/** 并行设置期间停在哪一页（被杀后回来接着走）。名字与设计文档一致。 */
enum class SetupStep(val wire: String) {
    Appearance("appearance"),
    Identity("identity"),
    Model("model"),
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
}
