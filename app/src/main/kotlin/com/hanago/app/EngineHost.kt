package com.hanago.app

/**
 * 引擎（PRoot + Hana server）的共享状态。
 * Service 负责起引擎并保活，Activity 只读这里的 port/logs 来渲染界面。
 */
object EngineHost {

    @Volatile
    var port: Int? = null

    /** true 表示引擎已启动（或正在启动），避免重复拉起。 */
    @Volatile
    var running: Boolean = false

    @Volatile
    var lastError: String? = null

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
