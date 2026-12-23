package moe.shizuku.privileged.api.util

import android.content.Context
import android.net.wifi.WifiManager
import moe.shizuku.privileged.api.core.DiagnosticLog
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * 一次性 mDNS 探测（launch119）。
 *
 * 与 [RawMdnsPortFinder] 的区别是生命周期：
 *  - 后者是进程级常驻监听，靠快照复用；通道一旦哑掉（组播锁丢失、接口切换、截获失败），
 *    快照会永远停在旧值或 0，后续重试只是读同一个死值，「怎么点都没反应」。
 *  - 本对象每次调用都新建 socket、新发 PTR 查询、拿到即返回、超时即放弃，不共享任何状态。
 *    等价于 `adb mdns services` 的单次查询语义：不存在被上一次失败卡住的可能。
 *
 * 发现层只负责「广播里说端口是多少」，不做 TCP 可达性预检——adbd 刚启动、瞬时拒绝连接
 * 的场景下预检会把有效端口误丢。可用性统一交给 AdbWirelessHelper.hasAdbPermission 判定。
 */
object MdnsOneShot {

    /** DNS 压缩名最多连续跳转次数（防环）。Android mdnsresponder 的 SRV owner 需要 2 跳。 */
    private const val MAX_NAME_HOPS = 4

    data class Endpoint(val host: String, val port: Int)

    private const val MDNS_GROUP = "224.0.0.251"
    private const val MDNS_PORT = 5353
    private const val QUERY_INTERVAL_MS = 500L

    /** 探测连接端口（_adb-tls-connect）。无线调试开启期间常驻广播。 */
    fun probeConnect(context: Context, timeoutMs: Long = 1600L): Endpoint? =
        probe(context, "_adb-tls-connect", wantPairing = false, timeoutMs = timeoutMs)

    /** 探测配对端口（_adb-tls-pairing）。只在「使用配对码配对设备」弹窗打开期间存在。 */
    fun probePairing(context: Context, timeoutMs: Long = 2500L): Endpoint? =
        probe(context, "_adb-tls-pairing", wantPairing = true, timeoutMs = timeoutMs)

    private fun probe(
        context: Context,
        service: String,
        wantPairing: Boolean,
        timeoutMs: Long
    ): Endpoint? {
        var lock: WifiManager.MulticastLock? = null
        var socket: MulticastSocket? = null
        val startedAt = System.currentTimeMillis()
        return try {
            // 不持 MulticastLock 收不到 WiFi 接口上的组播响应，这是本机 mDNS 一直超时的根因。
            runCatching {
                val wm = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as WifiManager
                lock = wm.createMulticastLock("lin-mdns-probe").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            val group = InetAddress.getByName(MDNS_GROUP)
            socket = try {
                MulticastSocket(MDNS_PORT).apply { reuseAddress = true }
            } catch (_: Exception) {
                // 5353 被系统 mdnsd 或常驻实例占用时退回随机端口，加入组后仍能收组播
                MulticastSocket(0).apply { reuseAddress = true }
            }
            // 本机应答方是系统 mdnsd，与 socket 同机：回环关闭时查询进不了 mdnsd，
            // 应答也回不来，表现为永远零收包。
            runCatching { socket.loopbackMode = false }

            val ifaces = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.filter { ni ->
                        ni.isUp && !ni.isLoopback &&
                            ni.inetAddresses.toList()
                                .any { it is Inet4Address && !it.isLoopbackAddress }
                    } ?: emptyList()
            }.getOrDefault(emptyList())

            // 出接口优先 wlan：WiFi 无外网时默认路由会被切到移动数据，查询走错网卡就到不了 mdnsd。
            val sendIface = ifaces.minByOrNull { ni ->
                when {
                    ni.name.startsWith("wlan") -> 0
                    ni.name.startsWith("ap") -> 1
                    ni.name.startsWith("tun") || ni.name.startsWith("ppp") -> 8
                    ni.name.startsWith("rmnet") || ni.name.startsWith("ccmni") ||
                        ni.name.startsWith("pdp") -> 9
                    else -> 5
                }
            }
            if (sendIface != null) runCatching { socket.networkInterface = sendIface }

            if (ifaces.isEmpty()) {
                runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null) }
            } else {
                ifaces.forEach { i ->
                    runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), i) }
                }
                runCatching { socket.joinGroup(InetSocketAddress(group, MDNS_PORT), null) }
            }

            val query = buildPtrQuery(service)
            val deadline = startedAt + timeoutMs
            val buf = ByteArray(4096)
            var hit: Endpoint? = null

            while (hit == null && System.currentTimeMillis() < deadline) {
                runCatching {
                    socket.send(DatagramPacket(query, query.size, group, MDNS_PORT))
                }
                val roundEnd = minOf(deadline, System.currentTimeMillis() + QUERY_INTERVAL_MS)
                while (hit == null && System.currentTimeMillis() < roundEnd) {
                    val waitMs = (roundEnd - System.currentTimeMillis()).toInt()
                    if (waitMs <= 0) break
                    socket.soTimeout = waitMs.coerceAtLeast(120)
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val port = parseSrvPort(packet.data, packet.length, wantPairing)
                        if (port != null) {
                            hit = Endpoint(
                                packet.address?.hostAddress ?: "127.0.0.1",
                                port
                            )
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }

            val elapsed = System.currentTimeMillis() - startedAt
            if (hit != null) {
                DiagnosticLog.append(
                    "[mDNS探测] $service 命中 ${hit!!.host}:${hit!!.port} 用时=${elapsed}ms"
                )
            } else {
                DiagnosticLog.append("[mDNS探测] $service 未命中 用时=${elapsed}ms")
            }
            hit
        } catch (e: Throwable) {
            DiagnosticLog.append(
                "[mDNS探测] $service 异常 ${e.javaClass.simpleName}: ${e.message}"
            )
            null
        } finally {
            runCatching { socket?.close() }
            runCatching { lock?.release() }
            lock = null
        }
    }

    /** PTR 查询：header + QNAME(<service>._tcp.local) + QTYPE=PTR(12) + QCLASS=IN(1) */
    private fun buildPtrQuery(serviceName: String): ByteArray {
        val out = ByteArrayOutputStream()
        val id = (System.currentTimeMillis() and 0xFFFF).toInt()
        out.write((id shr 8) and 0xFF); out.write(id and 0xFF)
        out.write(0); out.write(0)
        out.write(0); out.write(1)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        out.write(0); out.write(0)
        writeLabel(out, serviceName)
        writeLabel(out, "_tcp")
        writeLabel(out, "local")
        out.write(0)
        out.write(0); out.write(12)
        out.write(0); out.write(1)
        return out.toByteArray()
    }

    private fun writeLabel(out: ByteArrayOutputStream, label: String) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        out.write(bytes.size)
        out.write(bytes)
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    /**
     * 在 DNS-SD 响应里找目标服务的 SRV 端口。
     * DNS-SD 典型响应 PTR 在 Answer 段，SRV/TXT/A 在 Additional 段，三段都要遍历。
     */
    private fun parseSrvPort(data: ByteArray, length: Int, wantPairing: Boolean): Int? {
        if (length < 12) return null
        var pos = 12
        val qd = u16(data, 4)
        val answers = u16(data, 6) + u16(data, 8) + u16(data, 10)
        if (answers == 0) return null
        repeat(qd.coerceAtMost(4)) {
            pos = skipName(data, pos) ?: return null
            pos += 4
        }
        val target = if (wantPairing) "_adb-tls-pairing" else "_adb-tls-connect"
        repeat(answers.coerceAtMost(96)) {
            val nameInfo = readName(data, pos) ?: return null
            pos = nameInfo.first
            if (pos + 10 > length) return null
            val type = u16(data, pos); pos += 2
            pos += 2
            pos += 4
            val rdlen = u16(data, pos); pos += 2
            if (pos + rdlen > length) return null
            if (type == 33 && rdlen >= 6 && nameInfo.second.contains(target)) {
                val port = u16(data, pos + 4)
                if (port in 1..65535) return port
            }
            pos += rdlen
        }
        return null
    }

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
                // 与 RawMdnsPortFinder 同款修正：end 要逐段推进，且指针处无条件覆盖。
                // 原来只允许跳一次 + end 只设一次，两个 bug 叠加，SRV 永远解析不出来。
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
}
