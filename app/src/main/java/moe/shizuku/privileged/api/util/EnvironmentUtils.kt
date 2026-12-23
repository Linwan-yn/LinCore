package moe.shizuku.privileged.api.util

/**
 * Environment helpers — migrated from LinCore `EnvironmentUtils`.
 */
object EnvironmentUtils {

    /**
     * Read the ADB over TCP port configured via system properties
     * (service.adb.tcp.port / persist.adb.tcp.port). Returns -1 when not set.
     *
     * 1.1.1：新增无线调试连接端口读取——无线调试（Android 11+）把随机端口写入
     * `service.adb.wifi.tcp.port` 系统属性；部分 ROM 该属性缺失时再兜底读
     * `Settings.Global.adb_wifi_port`。这样连接端口无需 mDNS（NsdManager）即可获取，
     * 配对/启动流程不再触发 ACCESS_LOCAL_NETWORK 权限请求（本地网络保护）。
     */
    fun getAdbTcpPort(): Int {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val get = clazz.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)

            // 顺序有讲究：无线调试端口（TLS）必须排第一。
            // 系统「开发者选项 → 无线调试 → IP 地址和端口」显示的就是 service.adb.tls.port，
            // 而旧链只查 service.adb.tcp.port / persist.adb.tcp.port /
            // service.adb.wifi.tcp.port / persist.adb.wifi.tcp.port —— 前两个是 USB over TCP
            // 模式的属性，后两个是部分 ROM 自造的，没有一个是标准无线调试端口。
            // 在新系统（HyperOS 3 / Android 16，如 Redmi Turbo 4）上这条链全落空，
            // 表现为「检测 ADB 端口 → 未发现无线调试端口」，而系统里端口明明存在。
            val candidates = arrayOf(
                "service.adb.tls.port",
                "service.adb.wifi.tcp.port",
                "persist.adb.wifi.tcp.port",
                "service.adb.tcp.port",
                "persist.adb.tcp.port"
            )
            for (key in candidates) {
                // 0 = 显式关闭（usb: 后残留），视为未设置继续兜底
                val p = get.invoke(null, key, -1) as Int
                if (p in 1..65535) return p
            }

            // Settings.Global.adb_wifi_port：Android 11+ 无线调试端口的权威来源，应用可直读
            val fromSettings = try {
                val app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null) as? android.content.Context
                if (app != null) {
                    android.provider.Settings.Global.getInt(
                        app.contentResolver, "adb_wifi_port", -1
                    )
                } else -1
            } catch (_: Throwable) {
                -1
            }
            if (fromSettings in 1..65535) return fromSettings

            // 最后兜底：dumpsys adb。新系统上端口可能既不进属性也不进 Settings，
            // 但 dumpsys 一定会打出来。app 身份大概率被 SELinux 拒绝，读不到就返回 -1，
            // 不影响前面几条正常路径。
            readPortFromDumpsys()
        } catch (_: Throwable) {
            -1
        }
    }

    /** dumpsys 兜底的进程超时：app 身份大概率被 SELinux 拒绝、本来就读不到，
     *  但 fork 一次 sh 仍要几百毫秒，卡死不退出时还会拖住整轮端口检测。 */
    private const val DUMPSYS_TIMEOUT_MS = 600L

    private fun readPortFromDumpsys(): Int {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder("sh", "-c", "dumpsys adb 2>/dev/null")
                .redirectErrorStream(true)
                .start()
            // 先等进程退出再读：超时直接放弃并 kill，避免 readText 无限期阻塞。
            // dumpsys adb 输出只有几百字节，不会撑满管道缓冲，退出后读不会卡。
            if (!proc.waitFor(DUMPSYS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                return -1
            }
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            Regex(
                "(?i)(?:adb_?wifi_?port|mAdbWifiPort|tls[_ ]?(?:server[_ ]?)?port)\\D{0,12}(\\d{2,5})"
            ).find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: -1
        } catch (_: Throwable) {
            -1
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    /**
     * 端口兜底：本机监听端口枚举 + TLS 服务识别，返回**候选列表**（按端口号降序）。
     *
     * 为什么需要它：HyperOS 3 / Android 16 这类系统把三条读取路全封死——
     * `service.adb.tls.port` 属 adb_prop 标签，untrusted_app 无读权限；
     * `Settings.Global.adb_wifi_port` 不在应用可读白名单；`dumpsys adb` 要 DUMP 权限。
     * 若再叠加本地网络保护（LNP）未授予或路由器组播过滤，mDNS 也拿不到端口，
     * 端口检测就必然失败——而系统「无线调试」页明明显示着 IP:端口。
     *
     * 回环 / 内核表都不受 LNP 与权限限制，是唯一不依赖系统广播的来源。
     * 顺序：先读 `/proc/net/tcp{,6}` 的 LISTEN 表（精准、零副作用），读不到再扫端口。
     */
    fun scanAdbPortCandidates(maxCandidates: Int = 8): List<Int> {
        // 第一优先：内核 LISTEN 表，精准且零副作用。
        var hits = probeTlsCandidates(readListenPortsFromProc())
        // 内核表被隐藏（或只暴露了部分协议族）时，退回全端口扫描。
        if (hits.isEmpty()) {
            hits = probeTlsCandidates(probeOpenPorts())
        }
        return hits.sortedDescending().take(maxCandidates)
    }

    /** 对给定端口集合并发做 TLS 试探，返回命中的端口（无序）。 */
    private fun probeTlsCandidates(ports: List<Int>): List<Int> {
        if (ports.isEmpty()) return emptyList()
        // 并发试探**全部**候选：只取端口号前 N 个会让命中与否随每轮的随机端口漂移，
        // 这正是「有时能有时不能」的来源。
        val hits = java.util.Collections.synchronizedList(ArrayList<Int>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
        val latch = java.util.concurrent.CountDownLatch(ports.size)
        try {
            for (p in ports) {
                runCatching {
                    pool.execute {
                        try {
                            if (looksLikeTls(p, 250)) hits.add(p)
                        } finally {
                            latch.countDown()
                        }
                    }
                }.onFailure { latch.countDown() }
            }
            latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        return synchronized(hits) { ArrayList(hits) }
    }

    /**
     * 从内核表读 LISTEN 端口：`/proc/net/tcp` 第 4 列 st=0A 即 LISTEN，
     * 第 2 列 `local_address` 形如 `00000000:1F90` / `0100007F:1F90`。
     * 部分 ROM 对 untrusted_app 隐藏该文件（读到空或抛异常），此时返回空列表由扫描兜底。
     */
    private fun readListenPortsFromProc(): List<Int> {
        val ports = ArrayList<Int>()
        for (path in arrayOf("/proc/net/tcp", "/proc/net/tcp6")) {
            runCatching {
                java.io.File(path).bufferedReader().useLines { lines ->
                    lines.drop(1).forEach { line ->
                        val cols = line.trim().split(Regex("\\s+"))
                        if (cols.size > 3 && cols[3] == "0A") {
                            cols[1].substringAfterLast(':').toIntOrNull(16)?.let {
                                if (it in 1..65535) ports.add(it)
                            }
                        }
                    }
                }
            }
        }
        return ports.distinct()
    }

    /** 全端口段回环扫描（1024–65535），覆盖 ROM 改动过的 ephemeral 范围。 */
    private fun probeOpenPorts(budgetMillis: Long = 8_000L): List<Int> {
        val open = java.util.Collections.synchronizedList(ArrayList<Int>())
        val deadline = System.currentTimeMillis() + budgetMillis
        val workers = 256
        val threads = ArrayList<Thread>(workers)
        for (i in 0 until workers) {
            val t = Thread {
                var p = 1024 + i
                while (p <= 65535) {
                    if (System.currentTimeMillis() > deadline) return@Thread
                    try {
                        java.net.Socket().use {
                            it.connect(java.net.InetSocketAddress("127.0.0.1", p), 10)
                        }
                        open.add(p)
                    } catch (_: Throwable) {
                        // 未监听 / 被丢弃，继续
                    }
                    p += workers
                }
            }
            t.isDaemon = true
            t.priority = Thread.MIN_PRIORITY
            threads.add(t)
            t.start()
        }
        for (t in threads) runCatching { t.join(budgetMillis + 800) }
        return synchronized(open) { ArrayList(open) }
    }

    /**
     * TLS 服务识别：发一个 TLS 1.3 ClientHello，看服务端回什么。
     *
     * 两个必须踩准的点：
     * 1) **adbd 只支持 TLS 1.3**（Android 11+ 的 adbd 明确只协商 1.3）。早先发的是
     *    TLS 1.2 ClientHello（无 supported_versions 扩展），adbd 会直接回
     *    protocol_version alert 而不发 ServerHello，于是被误判成「不是 TLS 服务」——
     *    扫描兜底从来没命中过，全靠 mDNS 偶然成功，这才是「时好时坏」的真源头。
     *    现在带上 supported_versions=0x0304、supported_groups、signature_algorithms。
     * 2) 判定同时接受 **0x15（alert）**：alert 同样是「这是个 TLS 服务、只是不接受我这次
     *    参数」的证据。只认 0x16 会把只回了 alert 的服务全漏掉。
     */
    private fun looksLikeTls(port: Int, timeoutMs: Int = 400): Boolean {
        return try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress("127.0.0.1", port), timeoutMs)
                s.soTimeout = timeoutMs
                val hello = byteArrayOf(
                    // record: handshake, version TLS1.0(legacy), length 0x004C
                    0x16, 0x03, 0x01, 0x00, 0x4C,
                    // handshake: ClientHello, length 0x000048
                    0x01, 0x00, 0x00, 0x48,
                    // legacy_version TLS1.2
                    0x03, 0x03,
                    // random (32)
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    // session_id len = 0
                    0x00,
                    // cipher_suites: TLS_AES_128_GCM_SHA256 / AES_256 / CHACHA20
                    0x00, 0x06, 0x13, 0x01, 0x13, 0x02, 0x13, 0x03,
                    // compression: null only
                    0x01, 0x00,
                    // extensions length 0x0019
                    0x00, 0x19,
                    // supported_versions: [TLS1.3]
                    0x00, 0x2B, 0x00, 0x03, 0x02, 0x03, 0x04,
                    // supported_groups: [x25519]
                    0x00, 0x0A, 0x00, 0x04, 0x00, 0x02, 0x00, 0x1D,
                    // signature_algorithms: [ecdsa_secp256r1_sha256, rsa_pss_rsae_sha256]
                    0x00, 0x0D, 0x00, 0x06, 0x00, 0x04, 0x04, 0x03, 0x08, 0x04
                )
                s.getOutputStream().write(hello)
                s.getOutputStream().flush()
                val buf = ByteArray(5)
                var read = 0
                while (read < 5) {
                    val n = s.getInputStream().read(buf, read, 5 - read)
                    if (n <= 0) break
                    read += n
                }
                read == 5 && buf[1] == 0x03.toByte() &&
                    (buf[0] == 0x16.toByte() || buf[0] == 0x15.toByte())
            }
        } catch (_: Throwable) {
            false
        }
    }
}
