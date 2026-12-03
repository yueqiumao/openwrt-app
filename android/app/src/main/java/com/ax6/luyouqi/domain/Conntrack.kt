package com.ax6.luyouqi.domain

/**
 * conntrack 一条连接（`luci.getConntrackList` 的输出条目）。
 *
 * 注意 `bytes` / `packets` 是服务端把 original 与 reply 两个方向**相加**后的值，
 * 拿不到单独的上下行，所以界面只能写"合计"。
 */
data class ConnEntry(
    val family: String = "",
    val proto: String = "",
    val src: String = "",
    val dst: String = "",
    val sport: Int? = null,
    val dport: Int? = null,
    val bytes: Long = 0,
    val packets: Long = 0,
    /** 剩余超时秒数；越小说明这条连接越快被回收。 */
    val timeout: Int = 0,
)

/**
 * 按内网主机汇总后的一行。
 *
 * [key] 是合并键：能对上设备时是 MAC（同一台设备的 IPv4 与所有 IPv6 并成一行），
 * 对不上时等于地址本身。[ips] 是这台主机在本次快照里出现过的全部地址，
 * [ip] 取其中的主地址（IPv4 优先）。
 */
data class ConnHost(
    val ip: String,
    val conns: Int,
    val bytes: Long,
    val peers: Int,
    val ips: List<String> = listOf(ip),
    val key: String = ip,
)
