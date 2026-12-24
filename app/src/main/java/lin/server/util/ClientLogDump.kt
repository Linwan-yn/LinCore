package lin.server.util

/**
 * 1.1.9.3-fix11（取证）：把客户端侧的 logcat 摘录进服务端日志。
 *
 * 为什么需要它：AutoJS6 的 `onServiceConnected` / `invalid binder` / bind 失败的
 * stacktrace 全部只打在客户端 logcat 上（`WrappedShizuku` tag），LinCore 的文件日志
 * 里一条都看不到。此前每一轮排查都卡在「服务端广播了、客户端到底收没收到」这个
 * 二选一上，只能靠推断。
 *
 * 服务端进程以 shell/root 身份运行，本身具备 READ_LOGS，直接 `logcat -d` 取最近若干行
 * 按 tag 过滤写进 Lin_server_runtime.log，客户端证据就和服务端日志在同一时间轴上。
 */
object ClientLogDump {

    private val LOGGER = Logger("ClientLogDump")

    /** 同一时刻多个触发点（广播后、看门狗）不要重复抓，避免日志互相挤占。 */
    @Volatile
    private var lastDumpAt = 0L

    fun dump(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastDumpAt < 10_000L) return
        lastDumpAt = now

        Thread {
            runCatching {
                val process = Runtime.getRuntime().exec(
                    arrayOf(
                        "sh", "-c",
                        // -d 走一次快照，-t 限行数，-s 只留关心的 tag。
                        // AndroidRuntime:E 用来抓客户端未捕获异常（比如 AIDL 抛回的
                        // SecurityException 被应用自己吞掉前的那条）。
                        "logcat -d -v time -t 400 -s " +
                            "WrappedShizuku:V Shizuku:V ShizukuProvider:V " +
                            "AndroidRuntime:E System.err:V"
                    )
                )
                val text = process.inputStream.bufferedReader().use { it.readText() }
                val errText = process.errorStream.bufferedReader().use { it.readText() }
                val exit = runCatching { process.waitFor() }.getOrDefault(-1)
                if (text.isBlank()) {
                    // 1.1.9.3-fix12：区分「真的没有日志」和「logcat 读不了」。
                    // 上一轮只打「无匹配行」，无法判断是权限问题还是客户端确实一条没打。
                    LOGGER.i(
                        "=== 客户端 logcat 摘录（%s）：无匹配行，exit=%d, stderr=%s ===",
                        reason, exit, errText.take(400)
                    )
                } else {
                    LOGGER.i(
                        "=== 客户端 logcat 摘录（%s）开始（exit=%d）===\n%s\n=== 客户端 logcat 摘录结束 ===",
                        reason, exit, text
                    )
                }
            }.onFailure {
                LOGGER.w(it, "抓取客户端 logcat 失败: %s", reason)
            }
        }.apply {
            isDaemon = true
            name = "LinClientLogDump"
        }.start()
    }
}
