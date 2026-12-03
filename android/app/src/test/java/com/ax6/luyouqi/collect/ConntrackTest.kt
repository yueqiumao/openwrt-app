package com.ax6.luyouqi.collect

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** conntrack 明细的解析/归属/刷新节奏，口径按实测路由器返回写死。 */
class ConntrackTest {

    private val prefixes = listOf("192.168.99.1/24", "2408:8220:701a:a4b2::/64")

    private val raw = Json.parseToJsonElement(
        """
        {"result":[
          {"bytes":302,"packets":2,"layer3":"ipv4","layer4":"udp","timeout":33,
           "src":"192.168.99.109","dst":"192.168.99.11","sport":56542,"dport":53,"mark":"0"},
          {"bytes":5832,"packets":52,"layer3":"ipv4","layer4":"udp","timeout":35,
           "src":"127.0.0.1","dst":"127.0.0.1","sport":59768,"dport":53},
          {"bytes":70852,"packets":113,"layer3":"ipv6","layer4":"tcp","timeout":7434,
           "src":"2408:8220:701a:a4b2:f150:c848:18f0:14eb","dst":"2408:8720:1:c01:8000::188",
           "sport":57318,"dport":443},
          {"bytes":60,"packets":1,"layer3":"ipv4","layer4":"icmp","timeout":12,
           "src":"192.168.1.13","dst":"223.5.5.5"}
        ]}
        """.trimIndent(),
    )

    @Test
    fun parseKeepsFieldsAndDropsLoopback() {
        val list = Conntrack.parse(raw)
        // 回环那条被剔除，剩 3 条
        assertEquals(3, list.size)
        val first = list.first()
        assertEquals("192.168.99.109", first.src)
        assertEquals(53, first.dport)
        assertEquals(302L, first.bytes)
        assertEquals("udp", first.proto)
        // ICMP 没有端口，按 null 处理，不能当成 0
        assertNull(list.last().sport)
        assertNull(list.last().dport)
    }

    @Test
    fun splitPicksLanSide() {
        val list = Conntrack.parse(raw)
        val v4 = list.first { it.src == "192.168.99.109" }
        assertEquals("192.168.99.109" to "192.168.99.11", Conntrack.split(v4, prefixes))
        // 两端都不在 LAN（192.168.1.13 不在 192.168.99.1/24 里）：不归属任何主机
        val outside = list.first { it.src == "192.168.1.13" }
        assertNull(Conntrack.split(outside, prefixes))
    }

    @Test
    fun aggregateGroupsByHostIncludingIpv6() {
        val list = Conntrack.parse(raw)
        val hosts = Conntrack.aggregate(list, prefixes)
        val v4 = hosts.first { it.ip == "192.168.99.109" }
        assertEquals(1, v4.conns)
        assertEquals(302L, v4.bytes)
        assertEquals(1, v4.peers)
        // IPv6 也要归到内网主机（同 /64），这是最容易漏的一类
        val v6 = hosts.first { it.ip.startsWith("2408:8220:701a:a4b2") }
        assertEquals(1, v6.conns)
        assertEquals(70852L, v6.bytes)
        // 按流量降序
        assertEquals(v6.ip, hosts.first().ip)
    }

    @Test
    fun lanDetectionFallsBackToPrivateRanges() {
        assertTrue(Conntrack.inLan("192.168.1.13", emptyList()))
        assertTrue(Conntrack.inLan("10.1.2.3", emptyList()))
        assertTrue(Conntrack.inLan("fe80::1", emptyList()))
        assertTrue(!Conntrack.inLan("223.5.5.5", emptyList()))
    }

    @Test
    fun aggregateMergesV4AndV6OfSameDevice() {
        val list = Conntrack.parse(raw)
        // 同一台设备：v4 192.168.99.109 与 v6 ...:f150:c848:18f0:14eb 都归到这台
        val owner = mapOf(
            "192.168.99.109" to "aa:bb:cc:dd:ee:ff",
            "2408:8220:701a:a4b2:f150:c848:18f0:14eb" to "aa:bb:cc:dd:ee:ff",
        )
        val hosts = Conntrack.aggregate(list, prefixes, owner)
        val merged = hosts.first { it.key == "aa:bb:cc:dd:ee:ff" }
        assertEquals(2, merged.conns)
        assertEquals(302L + 70852L, merged.bytes)
        assertEquals(2, merged.ips.size)
        // 主地址优先取 IPv4
        assertEquals("192.168.99.109", merged.ip)
    }

    @Test
    fun aggregateFallsBackToAddressWhenOwnerUnknown() {
        val list = Conntrack.parse(raw)
        val hosts = Conntrack.aggregate(list, prefixes, emptyMap())
        val v6 = hosts.first { it.key.startsWith("2408:8220:701a:a4b2") }
        assertEquals(listOf(v6.ip), v6.ips)
    }

    @Test
    fun ofHostKeepsConnectionsTouchingAnyOfItsAddresses() {
        val list = Conntrack.parse(raw)
        val mine = Conntrack.ofHost(
            list,
            setOf("192.168.99.109", "2408:8220:701a:a4b2:f150:c848:18f0:14eb"),
        )
        // v4 到路由器 + v6 到公网，两条都属于这台设备
        assertEquals(2, mine.size)
        // 按流量降序：v6 那条 70852 在前
        assertEquals("2408:8220:701a:a4b2:f150:c848:18f0:14eb", mine.first().src)
        // 不相干的连接不能混进来
        assertTrue(mine.none { it.src == "192.168.1.13" })
    }

    @Test
    fun refreshIntervalGrowsWithEntryCount() {
        assertEquals(3_000L, Conntrack.refreshIntervalMs(0))
        assertEquals(3_000L, Conntrack.refreshIntervalMs(800))
        assertEquals(5_000L, Conntrack.refreshIntervalMs(801))
        assertEquals(5_000L, Conntrack.refreshIntervalMs(1_500))
        assertEquals(8_000L, Conntrack.refreshIntervalMs(1_501))
    }
}
