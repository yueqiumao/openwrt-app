package com.ax6.luyouqi.collect

import com.ax6.luyouqi.domain.ConnEntry
import com.ax6.luyouqi.domain.ConnHost
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * conntrack 明细的解析与聚合（纯函数，便于单测）。
 *
 * 数据来自 `luci.getConntrackList`：路由器侧已经剔除 TIME_WAIT，但**不滤回环**，
 * 所以这里补一层过滤；按主机汇总时用 LAN 前缀判断哪一端是内网设备。
 */
object Conntrack {

    /** 拿不到路由器的 LAN 前缀时的兜底：私网 IPv4 + ULA/链路本地 IPv6。 */
    private val FALLBACK_PREFIXES = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "fc00::/7",
        "fe80::/10",
    )

    fun parse(raw: JsonElement?): List<ConnEntry> {
        val arr = when (raw) {
            is JsonArray -> raw
            is JsonObject -> raw["result"] as? JsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { element -> (element as? JsonObject)?.let { entry(it) } }
            .filterNot { isLoopback(it.src) || isLoopback(it.dst) }
    }

    private fun entry(raw: JsonObject): ConnEntry? {
        val src = raw.text("src")
        val dst = raw.text("dst")
        if (src.isEmpty() || dst.isEmpty()) return null
        return ConnEntry(
            family = raw.text("layer3"),
            proto = raw.text("layer4").ifEmpty { "?" },
            src = src,
            dst = dst,
            sport = raw.text("sport").toIntOrNull(),
            dport = raw.text("dport").toIntOrNull(),
            bytes = raw.text("bytes").toLongOrNull() ?: 0,
            packets = raw.text("packets").toLongOrNull() ?: 0,
            timeout = raw.text("timeout").toIntOrNull() ?: 0,
        )
    }

    private fun JsonObject.text(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    fun isLoopback(ip: String): Boolean =
        ip == "::1" || ip == "127.0.0.1" || ip.startsWith("127.")

    /** 这条连接的内网端与对端；两端都不在内网（纯转发/外网）时返回 null。 */
    fun split(entry: ConnEntry, prefixes: List<String>): Pair<String, String>? {
        val srcLan = inLan(entry.src, prefixes)
        val dstLan = inLan(entry.dst, prefixes)
        return when {
            srcLan && !dstLan -> entry.src to entry.dst
            dstLan && !srcLan -> entry.dst to entry.src
            srcLan && dstLan -> entry.src to entry.dst
            else -> null
        }
    }

    /**
     * 按内网主机汇总：连接数、合计流量（上下行之和）、对端个数。
     *
     * [owner] 是「地址 → 设备键（MAC）」的反查表：同一台设备的 IPv4 与所有 IPv6
     * 会并成一行；表里查不到的地址原样当一台主机。只做精确地址匹配——
     * 绝不能按 /64 前缀合并，一个 /64 下所有设备共用前缀，合并会张冠李戴。
     */
    fun aggregate(
        entries: List<ConnEntry>,
        prefixes: List<String>,
        owner: Map<String, String> = emptyMap(),
    ): List<ConnHost> {
        class Acc {
            var conns = 0
            var bytes = 0L
            val peers = LinkedHashSet<String>()
            val ips = LinkedHashSet<String>()
        }

        val acc = LinkedHashMap<String, Acc>()
        fun keyOf(ip: String) = owner[ip]?.takeIf { it.isNotBlank() } ?: ip
        fun add(host: String, peer: String, bytes: Long) {
            val a = acc.getOrPut(keyOf(host)) { Acc() }
            a.conns += 1
            a.bytes += bytes
            a.peers += peer
            a.ips += host
        }
        entries.forEach { entry ->
            val pair = split(entry, prefixes) ?: return@forEach
            add(pair.first, pair.second, entry.bytes)
            // 内网互访：两端都是内网主机，各记一次
            if (inLan(entry.src, prefixes) && inLan(entry.dst, prefixes)) {
                add(entry.dst, entry.src, entry.bytes)
            }
        }
        return acc.map { (key, a) ->
            val ips = a.ips.toList()
            // 主地址取 IPv4，没有 v4 才用第一条 v6
            val primary = ips.firstOrNull { it.isNotEmpty() && !it.contains(':') } ?: ips.firstOrNull() ?: key
            ConnHost(
                ip = primary,
                conns = a.conns,
                bytes = a.bytes,
                peers = a.peers.size,
                ips = ips,
                key = key,
            )
        }.sortedByDescending { it.bytes }
    }

    /**
     * 刷新节奏：条目少时 3 秒（接近实时），越多越慢，避免和首页 3 秒采样抢会话。
     * 实测 200 条约 220–300 ms/次；按线性外推，800 条约 0.8 秒、1500 条约 1.6 秒，
     * 再往上路由器单核被吃得太狠，所以三档定在 800 / 1500。
     */
    fun refreshIntervalMs(entries: Int): Long = when {
        entries <= 800 -> 3_000L
        entries <= 1_500 -> 5_000L
        else -> 8_000L
    }

    /** 五元组键：差分快照、展开状态、排序共用这一个定义，避免几处拼串不一致。 */
    fun key(e: ConnEntry): String =
        "${e.proto}|${e.src}|${e.sport ?: ""}|${e.dst}|${e.dport ?: ""}"

    /** 某台主机（可含多个 v4/v6 地址）的明细：任意一端落在这些地址里的连接，按流量降序。 */
    fun ofHost(entries: List<ConnEntry>, ips: Set<String>): List<ConnEntry> =
        entries.filter { it.src in ips || it.dst in ips }.sortedByDescending { it.bytes }

    fun inLan(ip: String, prefixes: List<String>): Boolean {
        val list = prefixes.ifEmpty { FALLBACK_PREFIXES }
        return list.any { inPrefix(ip, it) }
    }

    /** 纯数值 IP 的前缀匹配，IPv4/IPv6 通用；解析失败按不匹配处理。 */
    fun inPrefix(ip: String, prefix: String): Boolean {
        val net = prefix.substringBefore('/')
        val bits = prefix.substringAfter('/', "").toIntOrNull() ?: return false
        if (ip.isEmpty() || net.isEmpty()) return false
        val a = runCatching { java.net.InetAddress.getByName(ip).address }.getOrNull() ?: return false
        val b = runCatching { java.net.InetAddress.getByName(net).address }.getOrNull() ?: return false
        if (a.size != b.size || bits > a.size * 8) return false
        var left = bits
        var i = 0
        while (left >= 8) {
            if (a[i] != b[i]) return false
            i++
            left -= 8
        }
        if (left > 0) {
            val mask = (0xFF shl (8 - left)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
        }
        return true
    }
}
