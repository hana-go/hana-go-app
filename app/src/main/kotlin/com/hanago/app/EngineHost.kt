package com.hanago.app

/** 引擎启动阶段（给首启流程的门禁与进度胶囊用）。 */
enum class EnginePhase { IDLE, INSTALLING, STARTING, READY, ERROR }

/**
 * 引擎（PRoot + Hana server）的共享状态。
 * Service 负责起引擎并保活，Activity 只读这里的 port/logs/phase 来渲染界面。
 */
object EngineHost {

    @Volatile
    var port: Int? = null

    /** true 表示引擎已启动（或正在启动），避免重复拉起。 */
    @Volatile
    var running: Boolean = false

    @Volatile
    var lastError: String? = null

    @Volatile
    var phase: EnginePhase = EnginePhase.IDLE

    /** 首次解压的进度（0-100）；null 表示不确定/不在解压。 */
    @Volatile
    var installProgress: Int? = null

    /** 这次启动是不是一次全新安装（rootfs 原本不存在）。只在服务启动时判定一次。 */
    @Volatile
    var freshInstall: Boolean = false

    /**
     * 最近一次 proot 进程退出的时刻（ms，0 = 还没退过）。
     * 引擎更新要靠它确认旧引擎已经彻底停下（[running] 会是 onDestroy 里提前置 false，不可靠）。
     */
    @Volatile
    var exitedAt: Long = 0L

    /** 每次写日志自增；界面用它判断要不要刷新（环形缓冲满之后 size 会恒定）。 */
    @Volatile
    var logVersion: Long = 0
        private set

    private val logLines = ArrayDeque<String>()
    private val lock = Any()

    fun log(line: String) {
        synchronized(lock) {
            logLines.addLast(line)
            while (logLines.size > 120) logLines.removeFirst()
            logVersion++
        }
    }

    fun logs(): List<String> = synchronized(lock) { logLines.toList() }
}
