package com.hanago.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 壳直接读引擎数据目录（/root/.hanako）里的两件事实，与桌面主进程同一读法：
 * - server-info.json 的 token：本机 loopback token，壳的鉴权凭据；
 * - user/preferences.json 的 setupComplete：首次配置完成标记。
 */
object EngineFiles {

    fun hanakoDir(context: Context): File =
        File(RuntimeInstaller.baseDir(context), "rootfs/root/.hanako")

    /** 读 loopback token；server-info.json 还没写出来返回 null。 */
    fun readToken(context: Context): String? {
        val f = File(hanakoDir(context), "server-info.json")
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText()).optString("token").takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /** preferences.json 里的 setupComplete（桌面主进程启动时也读这一项）。 */
    fun setupComplete(context: Context): Boolean {
        val f = File(hanakoDir(context), "user/preferences.json")
        if (!f.isFile) return false
        return try {
            JSONObject(f.readText()).optBoolean("setupComplete", false)
        } catch (_: Throwable) {
            false
        }
    }
}
