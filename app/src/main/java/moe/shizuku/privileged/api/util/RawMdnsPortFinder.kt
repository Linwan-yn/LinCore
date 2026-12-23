package moe.shizuku.privileged.api.util

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import moe.shizuku.privileged.api.core.DiagnosticLog
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException

/**
 * 1.1.1 v5.2：MulticastSocket 直听 mDNS 通道（配对端口 + 连接端口双发现）。
 *
 * 修复根因（用户 Termux python-zeroconf 实测：同一环境 _adb-tls-pairing /
 * _adb-tls-connect 都能 mDNS 发现——组播没被 VPN 掐死，是 App 侧问题）：
 *  1) **MulticastLock**：Android 对 WiFi 接口组播接收做过滤，不持
 *     WifiManager.MulticastLock 就收不到 mDNS 组播响应（adbd 响应走
 *     WiFi 接口）——这是 App mDNS 一直"超时"的真正原因，此前误判为
 *     "VPN 掐组播"而弃用 mDNS 去搞盲扫，越走越偏；
 *  2) **双服务发现**：同时查询 _adb-tls-pairing（配对端口）与
 *     _adb-tls-connect（连接端口）——连接端口官方系同样靠 mDNS 获取，
 *     此前 App 只查配对服务、连接端口靠系统属性/盲扫（二次跑偏）。
 *
 * 本类直接：
 *  1) 加入 mDNS 组播组 224.0.0.251:5353（持 MulticastLock）；
 *  2) 周期交替发送两个 PTR 查询（配对 + 连接）；
 *  3) 解析响应 DNS 报文中的 SRV 记录，按服务名区分回调类型。
 *
 * auto_pair.py 持续监听版：查询不设上限、配对端口命中后不退出——配对弹窗
 * 重开端口轮换时靠 lastPairPort 变化检测重新回调；持续运行直到 stop()。
 * onTimeout 参数保留仅作调用方兼容，不再主动触发。
 */
class RawMdnsPortFinder(
    private val context: Context,
    private val onFound: (host: String, port: Int, isPairing: Boolean, serviceName: String) -> Unit,
    private val onTimeout: (() -> Unit)? = null
) {

    @Volatile
    private var running = false
    /** 累计收到的 mDNS 报文数：供上层判定通道是否真的通（0 = 组播根本没进来）。 */
    @Volatile
    var receivedCount: Int = 0
        private set
    /** 命中 _adb-tls-connect SRV 的次数（launch119）：通道健康度判据。
     *  旧判据看 receivedCount——只要收到过任何 mDNS 报文（别的设备、别的服务）就不算哑，
     *  于是「收得到组播、但永远解析不出 adb 服务」的哑通道永远不会被重建。 */
    @Volatile
    var connectSrvHits: Int = 0
        private set
    /** 已发现配对端口（MulticastSocket 无 lost 事件，仅作状态记录） */
    @Volatile
    private var pairingFound = false
    /** 最近一次回调的配对端口：端口变化（弹窗关闭重开）时重新回调 */
    @Volatile
    private var lastPairPort = 0
    private var thread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        if (running) return
        running = true
        // v5.2：Android WiFi 组播过滤——不持锁收不到组播响应（Termux 的
        // python-zeroconf 能收是因为 Termux 应用持有锁/网络栈差异）
        var lockOk = false
        runCatching {
            val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifiManager.createMulticastLock("lin-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            lockOk = true
        }
        DiagnosticLog.append("[mDNS诊断] Raw MulticastLock 获取=${lockOk}")
        thread = Thread(::runLoop, "raw-mdns-finder").apply { isDaemon = true; start() }
        DiagnosticLog.append("[mDNS诊断] Raw 监听线程已启动")
    }

    private fun runLoop() {
        var socket: MulticastSocket? = null
        try {
            val group = InetAddress.getByName(MDNS_GROUP)
            socket = try {
                MulticastSocket(MDNS_PORT).apply { reuseAddress = true }
            } catch (_: Exception) {
                // 5353 被系统 mDNS 占用时用随机端口（加入组后仍可收组播）
                MulticastSocket(0).apply { reuseAddress = true }
            }
            // 【根因·launch48】组播回环必须显式开启。
            // Java/Android 的 MulticastSocket 构造时默认禁用 IP_MULTICAST_LOOP（JDK 安全默认），
            // 而本机的 mDNS 应答方是系统 mdnsd（与我们的 socket 在同一台机上）：
            // 回环关闭时，我们发出的 PTR 查询进不了本机 mdnsd，它的应答也回不到我们的 socket
            // —— 表现为 Raw 通道「永远零收包」，重建多少次都无效。
            // Termux 的 python-zeroconf 能收到，差异就在这一位。
            val loopOk = runCatching { socket.loopbackMode = false }.isSuccess
            DiagnosticLog.append("[mDNS诊断] Raw 组播回环开启=$loopOk")
            // 接口枚举 + 出接口选择，带就绪重试。
            // 【根因·首次搜不到】系统配对弹窗刚打开时，WiFi 往往还在从移动数据切回局域网
            // （现场特征：状态栏 5G 与 WiFi 图标同时亮）。此刻若枚举不到带 IPv4 的 wlan 接口，
            // 下面的 joinGroup 只能落到默认路由（rmnet）上，socket 从此收不到 WiFi 侧 mdnsd
            // 的应答——通道永久哑掉，且 while 循环里不会再 join 第二次。
            // 用户「取消弹窗再打开」之所以能好，是因为第二次时网络已切完。这里我们自己等。
            var ifaces: List<java.net.NetworkInterface> = emptyList()
            var sendIface: java.net.NetworkInterface? = null
            var ifaceAttempt = 0
            while (running) {
                ifaces = runCatching {
                    java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                        ?.filter { it.isUp && !it.isLoopback } ?: emptyList()
                }.getOrDefault(emptyList())
                // v5.4（用户 15:30 实测端口不显示）：joinGroup(null) 只绑默认路由接口
                // （VPN 常开时 = 虚拟接口，收不到 WiFi 接口的 mDNS 组播）——对齐
                // Termux python-zeroconf 的 InterfaceChoice.All，枚举本机所有非回环
                // 接口逐一 joinGroup，WiFi 接口的组播响应才能进 socket。
                sendIface = ifaces
                    .filter { ni ->
                        ni.inetAddresses.toList().any { it is java.net.Inet4Address && !it.isLoopbackAddress }
                    }
                    .minByOrNull { ni ->
                        when {
                            ni.name.startsWith("wlan") -> 0
                            ni.name.startsWith("ap") -> 1
                            ni.name.startsWith("rmnet") || ni.name.startsWith("ccmni") ||
                                ni.name.startsWith("pdp") -> 9
                            ni.name.startsWith("tun") || ni.name.startsWith("ppp") -> 8
                            else -> 5
                        }
                    }
                // 只有把组播发到 rmnet 上才算「没就绪」；已经拿到 wlan/ap 就没必要再等。
                val onCellularOnly = sendIface == null ||
                    sendIface!!.name.let { n ->
                        n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp")
                    }
                if (!onCellularOnly || ifaceAttempt >= IFACE_READY_RETRY) break
                ifaceAttempt++
                DiagnosticLog.append(
                    "[mDNS诊断] Raw 无可用局域网接口，${400 * ifaceAttempt}ms 后重试（第 $ifaceAttempt 次）"
                )
                runCatching { Thread.sleep(400L * ifaceAttempt) }
            }
            DiagnosticLog.append("[mDNS诊断] Raw 可加入组播接口数=${ifaces.size} ${ifaces.joinToString { it.name }}")
            // 【根因·launch48】指定组播发送出接口。
            // WiFi 无外网（家用/办公内网常见）时 Android 会把默认路由切到移动数据，
            // 此时 socket.send 走 rmnet/ccmni 网卡，组播查询到不了 WiFi 侧的 mdnsd，
            // 只剩「WiFi 图标和 5G 图标同时亮」这一种现场，却永远收不到应答。
            if (sendIface != null) {
                val ifOk = runCatching { socket.networkInterface = sendIface }.isSuccess
                DiagnosticLog.append("[mDNS诊断] Raw 发送出接口=${sendIface!!.name} 设置=$ifOk")
            } else {
                DiagnosticLog.append("[mDNS诊断] Raw 无可用 IPv4 接口，沿用默认路由发送")
            }
            if (ifaces.isEmpty()) {
                socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null)
            } else {
                ifaces.forEach { iface ->
                    runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), iface) }
                }
                // 兜底默认接口（含 VPN 接口，双网卡都收）
                runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null) }
            }
            socket.soTimeout = RECEIVE_TIMEOUT_MILLIS
            DiagnosticLog.append("[mDNS诊断] Raw 组播加入完成，开始周期查询")

            val pairingQuery = buildPtrQuery("_adb-tls-pairing")
            val connectQuery = buildPtrQuery("_adb-tls-connect")
            var queryCount = 0
            var rxCount = 0
            var hexDumpCount = 0
            val buf = ByteArray(4096)

            // auto_pair.py 同款：持续查询直到 stop()，不设上限。
            // 配对端口已找到后仍继续发配对查询——MulticastSocket 无 lost 事件，
            // 弹窗重开端口轮换时靠 lastPairPort != 新端口 检测并重新回调。
            while (running) {
                queryCount++
                Log.v(TAG, "发送 mDNS 查询 (第 $queryCount 次)")
                if (queryCount <= 3) {
                    DiagnosticLog.append("[mDNS诊断] Raw 第 $queryCount 次 PTR 查询已发送")
                }
                runCatching { socket.send(DatagramPacket(pairingQuery, pairingQuery.size, group, MDNS_PORT)) }
                runCatching { socket.send(DatagramPacket(connectQuery, connectQuery.size, group, MDNS_PORT)) }
                // 收到响应或超时（超时则重发查询）
                while (running) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val foundList = parseSrvPort(packet.data, packet.length)
                        rxCount++
                        receivedCount = rxCount
                        if (rxCount <= 3) {
                            DiagnosticLog.append("[mDNS诊断] Raw 收到报文 len=${packet.length} 命中SRV=${foundList.isNotEmpty()}")
                        }
                        // 取证：较大报文未解析出 SRV 时，dump 前段 hex，供下一轮核对 DNS-SD 解析是否漏记录。
                        if (foundList.isEmpty() && packet.length > 100 && hexDumpCount < HEX_DUMP_LIMIT) {
                            hexDumpCount++
                            val hex = packet.data.copyOfRange(0, minOf(HEX_DUMP_BYTES, packet.length))
                                .joinToString("") { "%02x".format(it) }
                            DiagnosticLog.append("[mDNS诊断] Raw 未命中大报文 len=${packet.length} hex=$hex")
                        }
                        // 四-b：同一报文可能同时含配对 + 连接 SRV，逐个回调，不漏后一个
                        for (found in foundList) {
                            val port = found.first
                            val isPair = found.second
                            val srvName = found.third
                            // 组播报文发送方真实局域网 IP（本机 adbd 响应），回环时退 127.0.0.1
                            val host = packet.address?.hostAddress ?: "127.0.0.1"
                            if (isPair) {
                                // 配对端口：端口变化才回调（弹窗重开端口轮换可再发现）
                                if (port != lastPairPort) {
                                    lastPairPort = port
                                    pairingFound = true
                                    Log.i(TAG, "MulticastSocket 发现配对端口 $host:$port ($srvName)")
                                    onFound(host, port, true, srvName)
                                }
                            } else {
                                connectSrvHits = connectSrvHits + 1
                                Log.i(TAG, "MulticastSocket 发现连接端口 $host:$port ($srvName)")
                                onFound(host, port, false, srvName)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        break // 超时 → 重发查询
                    }
                }
                // 启动后前几轮用短间隔尽快赶上配对弹窗首次公告；之后回到常规 2s 轮询。
                val sleepMs = if (queryCount <= QUICK_ROUNDS) QUICK_INTERVAL_MILLIS else QUERY_INTERVAL_MILLIS.toLong()
                Thread.sleep(sleepMs)
            }
        } catch (e: InterruptedException) {
            // 主动 stop() 会中断收发线程，这是正常退出路径。
            // 旧实现把它记成「Raw 监听异常」，每次重建通道都刷一条，看起来像故障，
            // 也会掩盖真正的组播错误（#277）。
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            DiagnosticLog.append("[mDNS诊断] Raw 监听异常: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "MulticastSocket 监听异常", e)
        } finally {
            runCatching { socket?.leaveGroup(InetAddress.getByName(MDNS_GROUP)) }
            runCatching { socket?.close() }
            releaseLock()
            running = false
        }
    }

    private fun releaseLock() {
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        releaseLock()
    }

    /** 构建 mDNS PTR 查询：header + QNAME(<service>._tcp.local) + QTYPE=PTR(12) + QCLASS=IN(1) */
    private fun buildPtrQuery(serviceName: String): ByteArray {
        val out = ByteArrayOutputStream()
        val id = (System.currentTimeMillis() and 0xFFFF).toInt()
        out.write((id shr 8) and 0xFF); out.write(id and 0xFF)
        // flags=0x0000（标准查询）
        out.write(0); out.write(0)
        // QDCOUNT=1, AN/NS/AR=0
        out.write(0); out.write(1)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        // QNAME: <service>._tcp.local
        writeLabel(out, serviceName)
        writeLabel(out, "_tcp")
        writeLabel(out, "local")
        out.write(0)
        // QTYPE=PTR(12), QCLASS=IN(1)
        out.write(0); out.write(12)
        out.write(0); out.write(1)
        return out.toByteArray()
    }

    private fun writeLabel(out: ByteArrayOutputStream, label: String) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        out.write(bytes.size)
        out.write(bytes)
    }

    /**
     * 解析 DNS-SD 响应：找 SRV(Type=33) 记录，返回 (端口, 是否配对服务)。
     * 记录名含 _adb-tls-pairing → 配对；含 _adb-tls-connect → 连接。
     */
    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun parseSrvPort(data: ByteArray, length: Int): List<Triple<Int, Boolean, String>> {
        if (length < 12) return emptyList()
        var pos = 12
        val qd = u16(data, 4)
        // D12：DNS-SD 典型响应 PTR 在 Answer，SRV/TXT/A 在 Additional(AR)；
        // 旧实现只遍历 ANCOUNT，AR 里的 SRV 永远读不到（收到报文但命中 SRV=false）。
        // 这里按 AN + NS + AR 全段遍历。
        val answers = u16(data, 6) + u16(data, 8) + u16(data, 10)
        if (answers == 0) return emptyList()
        // 跳过 question 区
        repeat(qd.coerceAtMost(4)) {
            pos = skipName(data, pos) ?: return emptyList()
            pos += 4 // QTYPE + QCLASS
        }
        // 四-b：遍历收集全部命中的 SRV。配对/连接服务可能合并到同一个响应报文，
        // 命中第一个就 return 会漏掉后一个；这里不提前返回，全部收集后逐个回调。
        val results = mutableListOf<Triple<Int, Boolean, String>>()
        repeat(answers.coerceAtMost(96)) {
            val nameInfo = readName(data, pos) ?: return results
            pos = nameInfo.first
            if (pos + 10 > length) return results
            val type = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2
            pos += 2 // class
            pos += 4 // ttl
            val rdlen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF); pos += 2
            if (pos + rdlen > length) return results
            val name = nameInfo.second
            if (type == 33 && rdlen >= 6 &&
                (name.contains("_adb-tls-pairing") || name.contains("_adb-tls-connect"))
            ) {
                // SRV RDATA: priority(2) weight(2) port(2) target
                val port = ((data[pos + 4].toInt() and 0xFF) shl 8) or (data[pos + 5].toInt() and 0xFF)
                if (port in 1..65535) {
                    results.add(Triple(port, name.contains("_adb-tls-pairing"), name))
                }
            }
            pos += rdlen
        }
        return results
    }

    /** 跳过（不展开）一个压缩名，返回结束位置（含指针/终止符）。 */
    private fun skipName(data: ByteArray, start: Int): Int? {
        var pos = start
        var guard = 0
        while (pos < data.size && guard++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if (len and 0xC0 == 0xC0) return pos + 2
            pos += 1 + len
        }
        return null
    }

    /** 展开压缩名，返回 (结束位置, 完整名字)。支持嵌套压缩指针（最多跳 MAX_NAME_HOPS 次）。 */
    private fun readName(data: ByteArray, start: Int): Pair<Int, String>? {
        var pos = start
        var end = -1
        var hops = 0
        val labels = ArrayList<String>(4)
        var guard = 0
        while (pos < data.size && guard++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                if (hops == 0) end = pos + 1
                break
            }
            if (len and 0xC0 == 0xC0) {
                if (pos + 1 >= data.size) return null
                val off = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                // end 必须**逐段推进**，不能只在第一次赋值：
                //   `if (end == -1) end = pos + 1 + len`
                // 只设一次会让 end 永远停在第一个 label 之后，调用方把 type/class/rdlen
                // 全读错位（实测 _adb-tls-connect 报文 end 返回 41 而真值 81，把
                // 0x001c 读成 0x045f 之类的垃圾），SRV 永远解析不出来。
                // 指针即原始流的名字结尾，所以在 hops==0 时无条件覆盖 end；
                // 一旦跳到别处展开（hops>0），那边的 label 不得再改 end。
                if (hops == 0) end = pos + 2
                if (hops++ >= MAX_NAME_HOPS || off >= data.size) break
                pos = off
                continue
            }
            if (pos + 1 + len > data.size) return null
            if (hops == 0) end = pos + 1 + len
            labels.add(String(data, pos + 1, len, Charsets.US_ASCII))
            pos += 1 + len
        }
        if (end < 0) return null
        return end to labels.joinToString(".")
    }

    companion object {
        const val TAG = "RawMdnsPortFinder"
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val RECEIVE_TIMEOUT_MILLIS = 2000
        const val QUERY_INTERVAL_MILLIS = 2000
        /** 启动后前几轮快速查询：配对弹窗是瞬时公告窗口，短间隔尽快赶上首次广播。 */
        const val QUICK_ROUNDS = 3
        const val QUICK_INTERVAL_MILLIS = 600L
        /** 启动时局域网接口未就绪的最大重试轮数（400ms 递增退避，总约 8.4s）。 */
        const val IFACE_READY_RETRY = 6
        /** 未命中大报文 hex dump 取证上限（次数字节）。 */
        const val HEX_DUMP_LIMIT = 3
        /** 单条 hex dump 的字节数。真实局域网 SRV 响应可到 295 字节，160 会截掉 SRV 段。 */
        const val HEX_DUMP_BYTES = 320
        /** DNS 压缩名最多连续跳转次数（防环）。Android mdnsresponder 的 SRV owner 需要 2 跳。 */
        const val MAX_NAME_HOPS = 4
    }
}
