package com.ax6.luyouqi.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ax6.luyouqi.ConnectionUi
import com.ax6.luyouqi.collect.Conntrack
import com.ax6.luyouqi.domain.ConnEntry
import com.ax6.luyouqi.domain.Device
import com.ax6.luyouqi.fmt.Fmt
import com.ax6.luyouqi.ui.theme.Ax6Dimens
import com.ax6.luyouqi.ui.theme.Ax6Tokens

/** 明细最多渲染这么多条（按当前排序），再多就只给汇总，避免每 3 秒重建上千行。 */
private const val DETAIL_LIMIT = 120

/** 单台设备的详情页放宽到 300 条；再多要改 LazyColumn，暂不做。 */
private const val HOST_DETAIL_LIMIT = 300
private const val HOST_LIMIT = 40

/** 排序：0 = 累计流量（默认），1 = 最近增长。按主机列表固定按流量。 */
private const val SORT_BYTES = 0
private const val SORT_GROWTH = 1

/** 「按主机」点开某台设备后的选择：地址集合在打开那一刻快照，设备掉线也不至于空页。 */
private data class HostSel(
    val key: String,
    val name: String,
    val ip: String,
    val ips: Set<String>,
)

/** 归一化地址：小写、去 zone（`%eth0`）、去方括号，便于和设备快照里的地址对齐。 */
private fun normIp(raw: String): String =
    raw.trim().lowercase().substringBefore('%').trimStart('[').trimEnd(']')

/** 按当前排序排一遍：流量降序，或最近增长降序（同刻再按流量）。 */
private fun sortedBy(entries: List<ConnEntry>, mode: Int, activity: Map<String, Long>): List<ConnEntry> =
    if (mode == SORT_GROWTH) {
        entries.sortedWith(
            compareByDescending<ConnEntry> { activity[Conntrack.key(it)] ?: 0L }
                .thenByDescending { it.bytes },
        )
    } else {
        entries.sortedByDescending { it.bytes }
    }

/** 相对时间：只按刷新的拍粒度更新，够用。 */
private fun ago(now: Long, at: Long): String {
    val d = (now - at).coerceAtLeast(0)
    return when {
        d < 2_000L -> "刚刚"
        d < 60_000L -> "${d / 1000}s 前"
        d < 3_600_000L -> "${d / 60_000}m 前"
        else -> "${d / 3_600_000}h 前"
    }
}

/**
 * 「实时连接」页：连接跟踪表的明细 + 按内网主机汇总。
 *
 * 数据口径固定写在页脚：`bytes` 是上下行之和、且是连接生命周期累计，
 * 不是当前速率；TIME_WAIT 与回环已被剔除，所以这里的总数小于首页的连接数。
 */
@Composable
fun ConnectionsPage(
    view: ConnectionUi,
    devices: List<Device>,
    lanPrefixes: List<String>,
    routerIps: List<String> = emptyList(),
    onTogglePause: () -> Unit = {},
    onBack: () -> Unit,
) {
    var tab by remember { mutableStateOf(0) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var openHost by remember { mutableStateOf<HostSel?>(null) }
    var sort by remember { mutableStateOf(SORT_BYTES) }

    // 地址 → MAC、MAC → 名字：让同一台设备的 IPv4 与所有 IPv6 并成一行，并能查到备注名
    val owner = remember(devices) {
        val map = LinkedHashMap<String, String>()
        fun put(ip: String, mac: String) {
            val addr = normIp(ip)
            if (addr.isNotEmpty() && mac.isNotBlank()) map.putIfAbsent(addr, mac.lowercase())
        }
        // 在线设备的地址优先，离线设备只作兜底，避免旧地址张冠李戴
        devices.filter { it.online }.forEach { d ->
            (listOf(d.ip, d.ipv6) + d.ipv6List).forEach { put(it, d.mac) }
        }
        devices.forEach { d -> (listOf(d.ip, d.ipv6) + d.ipv6List).forEach { put(it, d.mac) } }
        map
    }
    val names = remember(devices) {
        val map = LinkedHashMap<String, String>()
        devices.filter { it.online }.forEach { d ->
            (listOf(d.ip, d.ipv6) + d.ipv6List).forEach { addr ->
                val ip = normIp(addr)
                if (ip.isNotEmpty()) map[ip] = d.displayName
            }
        }
        devices.forEach { d ->
            (listOf(d.ip, d.ipv6) + d.ipv6List).forEach { addr ->
                val ip = normIp(addr)
                if (ip.isNotEmpty()) map.putIfAbsent(ip, d.displayName)
            }
        }
        map
    }
    val macNames = remember(devices) {
        devices.associate { it.mac.lowercase() to it.displayName }
    }
    val routerSet = remember(routerIps) { routerIps.map { normIp(it) }.filter { it.isNotEmpty() }.toSet() }

    // 地址 → 显示名：设备名 > 「路由器」 > 原始地址
    val label: (String) -> String = remember(names, macNames, owner, routerSet) {
        { ip: String ->
            val addr = normIp(ip)
            names[addr]
                ?: macNames[owner[addr].orEmpty()]
                ?: if (addr in routerSet) "路由器" else ip
        }
    }

    // 明细与设备详情跟随排序；「按主机」固定按汇总流量
    val entries = remember(view.entries, sort, view.activity) {
        sortedBy(view.entries, sort, view.activity)
    }
    val hosts = remember(view.entries, lanPrefixes, owner) {
        Conntrack.aggregate(view.entries, lanPrefixes, owner)
    }
    val protoCounts = remember(view.entries) {
        var tcp = 0
        var udp = 0
        var other = 0
        view.entries.forEach {
            when (it.proto.lowercase()) {
                "tcp" -> tcp++
                "udp" -> udp++
                else -> other++
            }
        }
        Triple(tcp, udp, other)
    }

    val sel = openHost
    if (sel != null) {
        // 系统返回键先关详情页，不能直接跳回设置页
        BackHandler { openHost = null }
        HostConnectionsPage(
            sel = sel,
            view = view,
            entries = entries,
            prefixes = lanPrefixes,
            label = label,
            expanded = expanded,
            sort = sort,
            onSort = { sort = it },
            onToggle = { key -> expanded = if (key in expanded) expanded - key else expanded + key },
            onTogglePause = onTogglePause,
            onBack = { openHost = null },
        )
        return
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "←",
                color = Ax6Tokens.Text,
                fontSize = 18.sp,
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text("实时连接", color = Ax6Tokens.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text("路由器连接跟踪表", color = Ax6Tokens.Muted, fontSize = 10.sp)
            }
        }

        Spacer(Modifier.height(Ax6Dimens.CardGap))

        CardBox {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row {
                    SegPill("明细", tab == 0) { tab = 0 }
                    Spacer(Modifier.width(6.dp))
                    SegPill("按主机", tab == 1) { tab = 1 }
                }
                RefreshLabel(view, onTogglePause)
            }
            Spacer(Modifier.height(8.dp))
            SortRow(sort, onSort = { sort = it })
            Spacer(Modifier.height(6.dp))
            Text(
                if (view.error != null) view.error
                else "共 ${view.entries.size} 条 · TCP ${protoCounts.first} · UDP ${protoCounts.second}" +
                    " · 其它 ${protoCounts.third}",
                color = if (view.error != null) Ax6Tokens.Warn else Ax6Tokens.Muted,
                fontSize = 10.sp,
            )
        }

        Spacer(Modifier.height(8.dp))

        CardBox {
            when {
                view.entries.isEmpty() && view.error == null -> {
                    Text(
                        if (view.updatedAt == 0L) "正在读取连接表…" else "当前没有可显示的活动连接",
                        color = Ax6Tokens.Muted,
                        fontSize = 11.sp,
                    )
                }
                tab == 0 -> {
                    entries.take(DETAIL_LIMIT).forEachIndexed { index, entry ->
                        if (index > 0) Divider()
                        val key = Conntrack.key(entry)
                        DetailRow(
                            entry = entry,
                            prefixes = lanPrefixes,
                            label = label,
                            sort = sort,
                            growAt = view.activity[key],
                            now = view.updatedAt,
                            expanded = key in expanded,
                            onToggle = {
                                expanded = if (key in expanded) expanded - key else expanded + key
                            },
                        )
                    }
                    if (entries.size > DETAIL_LIMIT) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "仅显示${if (sort == SORT_GROWTH) "最近增长" else "流量"}前 $DETAIL_LIMIT 条，共 ${entries.size} 条",
                            color = Ax6Tokens.Dim,
                            fontSize = 10.sp,
                        )
                    }
                }
                else -> {
                    hosts.take(HOST_LIMIT).forEachIndexed { index, host ->
                        if (index > 0) Divider()
                        val name = macNames[host.key] ?: label(host.ip)
                        HostRow(
                            name = name,
                            ip = host.ip,
                            v6Count = host.ips.count { it.contains(':') },
                            conns = host.conns,
                            peers = host.peers,
                            bytes = host.bytes,
                            onClick = {
                                openHost = HostSel(
                                    key = host.key,
                                    name = name,
                                    ip = host.ip,
                                    ips = host.ips.toSet(),
                                )
                            },
                        )
                    }
                    if (hosts.size > HOST_LIMIT) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "仅显示流量前 $HOST_LIMIT 台，共 ${hosts.size} 台",
                            color = Ax6Tokens.Dim,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "流量为上下行合计、连接生命周期累计，不是当前速率；已剔除 TIME_WAIT 与回环地址，" +
                "因此总数小于首页的连接数。",
            color = Ax6Tokens.Dim,
            fontSize = 10.sp,
            lineHeight = 15.sp,
        )
    }
}

/** 「每 3 秒 / 暂停中」，点击切换暂停；暂停后不再向路由器取数，数据留在界面上。 */
@Composable
private fun RefreshLabel(view: ConnectionUi, onTogglePause: () -> Unit) {
    Text(
        when {
            view.paused -> "暂停中"
            view.loading -> "刷新中…"
            else -> "每 ${view.intervalMs / 1000} 秒"
        },
        color = if (view.paused) Ax6Tokens.Warn else Ax6Tokens.Dim,
        fontSize = 10.sp,
        modifier = Modifier
            .clickable(onClick = onTogglePause)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

/** 排序切换：累计流量（默认）/ 最近增长，标签放在选项之后。只排本地数据，不发请求。 */
@Composable
private fun SortRow(sort: Int, onSort: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SortPill("累计流量", sort == SORT_BYTES) { onSort(SORT_BYTES) }
        Spacer(Modifier.width(6.dp))
        SortPill("最近增长", sort == SORT_GROWTH) { onSort(SORT_GROWTH) }
        Spacer(Modifier.width(6.dp))
        Text("排序", color = Ax6Tokens.Dim, fontSize = 9.sp)
    }
}

@Composable
private fun SortPill(text: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) Ax6Tokens.Accent else Ax6Tokens.Muted,
        fontSize = 10.sp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .background(
                if (active) Ax6Tokens.AccentSoft else Color.Transparent,
                RoundedCornerShape(50),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

/** 某台设备的连接明细：本地过滤，不额外请求；返回回「按主机」。 */
@Composable
private fun HostConnectionsPage(
    sel: HostSel,
    view: ConnectionUi,
    entries: List<ConnEntry>,
    prefixes: List<String>,
    label: (String) -> String,
    expanded: Set<String>,
    sort: Int,
    onSort: (Int) -> Unit,
    onToggle: (String) -> Unit,
    onTogglePause: () -> Unit,
    onBack: () -> Unit,
) {
    val mine = remember(entries, sel.ips, sort, view.activity) {
        sortedBy(Conntrack.ofHost(entries, sel.ips), sort, view.activity)
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "←",
                color = Ax6Tokens.Text,
                fontSize = 18.sp,
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    sel.name,
                    color = Ax6Tokens.Text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${sel.ip} · 该设备连接明细",
                    color = Ax6Tokens.Muted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            RefreshLabel(view, onTogglePause)
        }

        Spacer(Modifier.height(Ax6Dimens.CardGap))

        CardBox {
            SortRow(sort, onSort)
            Spacer(Modifier.height(6.dp))
            Text(
                if (view.error != null) view.error
                else "共 ${mine.size} 条连接 · ${sel.ips.size} 个地址",
                color = if (view.error != null) Ax6Tokens.Warn else Ax6Tokens.Muted,
                fontSize = 10.sp,
            )
            Spacer(Modifier.height(4.dp))
            if (mine.isEmpty() && view.error == null) {
                Text("这台设备当前没有活动连接", color = Ax6Tokens.Muted, fontSize = 11.sp)
            }
            mine.take(HOST_DETAIL_LIMIT).forEachIndexed { index, entry ->
                if (index > 0) Divider()
                val key = Conntrack.key(entry)
                DetailRow(
                    entry = entry,
                    prefixes = prefixes,
                    label = label,
                    sort = sort,
                    growAt = view.activity[key],
                    now = view.updatedAt,
                    expanded = key in expanded,
                    onToggle = { onToggle(key) },
                )
            }
            if (mine.size > HOST_DETAIL_LIMIT) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "仅显示${if (sort == SORT_GROWTH) "最近增长" else "流量"}前 $HOST_DETAIL_LIMIT 条，共 ${mine.size} 条",
                    color = Ax6Tokens.Dim,
                    fontSize = 10.sp,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "流量为上下行合计、连接生命周期累计；内网互访的连接在两台设备下都会出现。",
            color = Ax6Tokens.Dim,
            fontSize = 10.sp,
            lineHeight = 15.sp,
        )
    }
}

@Composable
private fun SegPill(text: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) Ax6Tokens.Accent else Ax6Tokens.Muted,
        fontSize = 11.sp,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .background(
                if (active) Ax6Tokens.AccentSoft else Color.Transparent,
                RoundedCornerShape(50),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun Divider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ax6Tokens.Line))
}

@Composable
private fun DetailRow(
    entry: ConnEntry,
    prefixes: List<String>,
    label: (String) -> String,
    sort: Int,
    growAt: Long?,
    now: Long,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val pair = Conntrack.split(entry, prefixes)
    val local = pair?.first ?: ""
    val remote = pair?.second ?: entry.dst
    // 端口按"对端"取：对端是 dst 就用 dport，否则用 sport
    val remotePort = if (remote == entry.dst) entry.dport else entry.sport
    val localLabel = label(local.ifBlank { entry.src })
    val remoteLabel = label(remote)
    val clip = LocalClipboardManager.current
    val context = LocalContext.current

    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Text(
                    "$localLabel → $remoteLabel${remotePort?.let { ":$it" } ?: ""}",
                    color = Ax6Tokens.Text,
                    fontSize = 11.sp,
                    // 长 IPv6 一行放不下就换行，最多三行，不再截成省略号
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    // 按最近增长排时把依据写出来，否则看不出为什么这行在上面
                    "${entry.proto.uppercase()} · ${entry.family} · " + when {
                        sort == SORT_GROWTH && growAt != null && growAt > 0 ->
                            "增长 ${ago(if (now > 0) now else System.currentTimeMillis(), growAt)}"
                        else -> "超时 ${entry.timeout}s"
                    },
                    color = Ax6Tokens.Muted,
                    fontSize = 9.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                Fmt.bytes(entry.bytes),
                color = Ax6Tokens.Text,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(4.dp))
            val localFull = "${entry.src}${entry.sport?.let { ":$it" } ?: ""}"
            val remoteFull = "${entry.dst}${entry.dport?.let { ":$it" } ?: ""}"
            Column(Modifier.fillMaxWidth().padding(start = 8.dp)) {
                FullAddr("本机", localFull)
                FullAddr("对端", remoteFull)
                Text(
                    "包数 ${entry.packets} · 合计 ${Fmt.bytes(entry.bytes)}",
                    color = Ax6Tokens.Dim,
                    fontSize = 9.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "复制地址",
                    color = Ax6Tokens.Accent,
                    fontSize = 10.sp,
                    modifier = Modifier.clickable {
                        clip.setText(AnnotatedString("$localFull → $remoteFull"))
                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }
    }
}

@Composable
private fun FullAddr(title: String, addr: String) {
    Row(Modifier.fillMaxWidth()) {
        Text("$title ", color = Ax6Tokens.Dim, fontSize = 9.sp)
        Text(
            addr,
            color = Ax6Tokens.Muted,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun HostRow(
    name: String,
    ip: String,
    v6Count: Int,
    conns: Int,
    peers: Int,
    bytes: Long,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                name,
                color = Ax6Tokens.Text,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (name == ip) {
                    if (v6Count > 0) "$v6Count 个 IPv6" else "无 IPv6"
                } else {
                    "$ip · " + if (v6Count > 0) "$v6Count 个 IPv6" else "无 IPv6"
                },
                color = Ax6Tokens.Muted,
                fontSize = 9.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "$conns 条连接 · $peers 个对端",
                color = Ax6Tokens.Muted,
                fontSize = 9.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            Fmt.bytes(bytes),
            color = Ax6Tokens.Text,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Spacer(Modifier.width(4.dp))
        Text("›", color = Ax6Tokens.Dim, fontSize = 12.sp)
    }
}
