package com.hanago.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 壳直接读引擎数据目录（/root/.hanako）里的几件事实，与桌面主进程同一读法：
 * - server-info.json 的 token：本机 loopback token，壳的鉴权凭据；
 * - server-info.json 的 version：正在跑的引擎版本（ready 之后才写，用来给「关于」页显示）；
 * - user/preferences.json 的 setupComplete：首次配置完成标记。
 */
object EngineFiles {

    fun hanakoDir(context: Context): File =
        File(RuntimeInstaller.baseDir(context), "rootfs/root/.hanako")

    /** server-info.json（引擎启动 ready 之后才写出）；不存在或坏掉返回 null。 */
    private fun serverInfo(context: Context): JSONObject? {
        val f = File(hanakoDir(context), "server-info.json")
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText())
        } catch (_: Throwable) {
            null
        }
    }

    /** 读 loopback token；server-info.json 还没写出来返回 null。 */
    fun readToken(context: Context): String? =
        serverInfo(context)?.optString("token")?.takeIf { it.isNotBlank() }

    /** 正在跑的引擎版本（server-info.json 的 version）；引擎没在跑返回 null。 */
    fun readRunningVersion(context: Context): String? =
        serverInfo(context)?.optString("version")?.takeIf { it.isNotBlank() }

    /** 已装 rootfs 的引擎版本（opt/hana-server/package.json 的 version，解压完就能读）；未安装返回 null。 */
    fun readInstalledVersion(context: Context): String? {
        val f = File(RuntimeInstaller.baseDir(context), "rootfs/opt/hana-server/package.json")
        if (!f.isFile) return null
        return try {
            JSONObject(f.readText()).optString("version").takeIf { it.isNotBlank() }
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
