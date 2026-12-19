package com.hanago.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlin.concurrent.thread

/**
 * 前台服务：持有 PRoot 与 Hana server，Activity 销毁后引擎仍活在后台。
 * 进程被系统回收后 START_STICKY 会重新拉起，onStartCommand 再走一遍 boot。
 */
class HanaEngineService : Service() {

    companion object {
        const val CHANNEL_ID = "hana-engine"
        const val NOTIFICATION_ID = 1
    }

    private var launcher: ProotLauncher? = null
    @Volatile
    private var stopped = false

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Hana 引擎",
            NotificationManager.IMPORTANCE_LOW
        )
        ch.description = "保持 Hana 引擎在后台运行"
        nm.createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Hana 正在运行")
            .setContentText("引擎在后台提供本机服务")
            .build()
        startForeground(NOTIFICATION_ID, n)

        if (!EngineHost.running) {
            EngineHost.running = true
            boot()
        }
        return START_STICKY
    }

    private fun boot() {
        thread(name = "hana-boot") {
            try {
                val rootfs = RuntimeInstaller.ensureInstalled(this) { EngineHost.log(it) }
                if (stopped) {
                    EngineHost.running = false
                    return@thread
                }
                val l = ProotLauncher(
                    context = this,
                    rootfs = rootfs,
                    onLog = { EngineHost.log(it) },
                    onReady = { p ->
                        EngineHost.port = p
                        EngineHost.log("[svc] ready port=$p")
                    },
                    onExit = { code ->
                        EngineHost.log("[proot] 退出 code=$code")
                        EngineHost.port = null
                        EngineHost.running = false
                    },
                )
                synchronized(this@HanaEngineService) {
                    if (stopped) {
                        EngineHost.running = false
                        return@thread
                    }
                    launcher = l
                    l.start()
                }
            } catch (t: Throwable) {
                EngineHost.lastError = t.message ?: t.javaClass.simpleName
                EngineHost.log("[boot] 失败: ${EngineHost.lastError}")
                EngineHost.running = false
            }
        }
    }

    override fun onDestroy() {
        stopped = true
        synchronized(this) {
            launcher?.stop()
            launcher = null
        }
        EngineHost.port = null
        EngineHost.running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
