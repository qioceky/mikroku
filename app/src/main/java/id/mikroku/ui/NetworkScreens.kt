package id.mikroku.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.api.ApiException
import id.mikroku.api.MikrotikClient
import id.mikroku.data.CrudRepo
import id.mikroku.data.DhcpLeaseEntry
import id.mikroku.data.DnsInfo
import id.mikroku.data.FirewallRule
import id.mikroku.data.IpAddressEntry
import id.mikroku.data.NetworkRepo
import id.mikroku.data.SessionManager
import id.mikroku.data.SystemRepo
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private data class MenuItem(val key: String, val icon: String, val title: String, val sub: String)

/** Menu fitur dikelompokkan per kategori; ikon Font Awesome. */
private val menuCategories: List<Pair<String, List<MenuItem>>> = listOf(
    "Jaringan" to listOf(
        MenuItem("ip", Fa.GLOBE, "Alamat IP", "IP yang terpasang di tiap interface"),
        MenuItem("dhcp", Fa.SERVER, "Server DHCP", "Server DHCP + pool alamat"),
        MenuItem("lease", Fa.TICKET, "Lease DHCP", "Perangkat yang sedang dapat alamat"),
        MenuItem("dhcp-network", Fa.NETWORK_WIRED, "Network DHCP", "Gateway + DNS yang dibagikan ke klien DHCP"),
        MenuItem("dhcp-client", Fa.CLOUD_DOWN, "DHCP Client", "IP dari ISP, gateway, dan statusnya"),
        MenuItem("pool", Fa.DATABASE, "IP Pool", "Kumpulan alamat untuk DHCP/hotspot/PPP"),
        MenuItem("dns", Fa.BOOK, "DNS", "Server DNS, entri statis, dan cache"),
        MenuItem("route", Fa.ROUTE, "Routing", "Tabel rute router"),
        MenuItem("arp", Fa.ARROWS_LR, "Tabel ARP", "Pasangan IP ↔ MAC di jaringan lokal"),
        MenuItem("neighbor", Fa.EYE, "Neighbors", "Perangkat MikroTik lain yang terdeteksi"),
        MenuItem("wireless", Fa.TOWER, "Wireless", "SSID, mode, dan perangkat terhubung"),
        MenuItem("bridge", Fa.SITEMAP, "Bridge", "Bridge dan port-portnya"),
        MenuItem("vlan", Fa.TAGS, "VLAN", "Interface VLAN 802.1Q"),
        MenuItem("koneksi", Fa.DIAGRAM, "Koneksi Aktif", "Koneksi yang sedang lewat router")
    ),
    "Keamanan" to listOf(
        MenuItem("firewall", Fa.SHIELD, "Firewall", "Filter + NAT — lihat + ubah"),
        MenuItem("portforward", Fa.RIGHT_LEFT, "Port Forwarding", "Teruskan port publik ke perangkat LAN (pandu)"),
        MenuItem("addrlist", Fa.ADDRESS_BOOK, "Address List", "Daftar alamat untuk firewall"),
        MenuItem("service", Fa.BELL, "IP Service", "Service router: api, winbox, www, ssh"),
        MenuItem("serviceport", Fa.ETHERNET, "Service Port", "Pembantu NAT per protokol: ftp, sip, pptp, dll"),
        MenuItem("sus", Fa.BUG, "SUS — Cek Kompromi", "Pindai indikasi router terkompromi (heuristik)")
    ),
    "Layanan" to listOf(
        MenuItem("hotspot", Fa.WIFI, "Hotspot", "Server, user, voucher, dan sesi aktif"),
        MenuItem("kidcontrol", Fa.CHILD, "Kid Control", "Jadwal internet anak, jeda, batas kecepatan"),
        MenuItem("pppoe", Fa.PLUG, "PPPoE / PPP", "Secret PPP + sesi aktif"),
        MenuItem("queue", Fa.LIST_OL, "Queue", "Simple queue + queue tree"),
        MenuItem("queuetype", Fa.LAYER_GROUP, "Tipe Antrean", "Jenis antrean: sfq, pcq, pfifo, red")
    ),
    "Sistem & Alat" to listOf(
        MenuItem("sistem", Fa.GEAR, "Sistem", "Identitas, file, backup, log, user, grup, paket, scheduler, script"),
        MenuItem("logging", Fa.FILE_LINES, "Aturan Logging", "Action + rule pencatatan log (isi log: Sistem → Log)"),
        MenuItem("tools", Fa.WRENCH, "Alat", "Ping, traceroute, bandwidth test, WoL"),
        MenuItem("konsol", Fa.TERMINAL, "Konsol API", "Jalankan perintah API mentah"),
        MenuItem("terminal", Fa.TERMINAL, "Terminal", "CLI RouterOS asli lewat WinBox"),
        MenuItem("quickset", Fa.BOLT, "QuickSet", "Penyiapan cepat AP rumahan: WiFi, DHCP, NAT")
    )
)

@Composable
private fun MenuCard(item: MenuItem, modifier: Modifier = Modifier, onOpen: (String) -> Unit) {
    NeoCard(modifier, onClick = { onOpen(item.key) }) {
        FaIcon(item.icon, size = 21.sp)
        Spacer(Modifier.height(5.dp))
        Text(item.title, fontWeight = FontWeight.Black, fontSize = 15.sp)
        Spacer(Modifier.height(2.dp))
        Text(item.sub, color = Muted, fontSize = 11.sp)
    }
}

/** Menu fitur jaringan (tab Menu di layar router) — berkelompok + pencarian. */
/**
 * Bilah pencarian tab Menu — dirender oleh RouterDetailScreen di AREA
 * HEADER yang diam (satu paket dengan header router), bukan di dalam
 * daftar yang bisa di-scroll, supaya posisinya tidak pernah berpindah.
 */
@Composable
fun MenuSearchBar(query: String, onQuery: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().background(Paper)) {
        androidx.compose.material3.OutlinedTextField(
            query, onQuery,
            Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Cari fitur…") },
            placeholder = { Text("mis. voucher, backup, firewall") },
            shape = RoundedCornerShape(12.dp),
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Ink,
                unfocusedBorderColor = Ink.copy(alpha = 0.4f),
                focusedContainerColor = CardFill,
                unfocusedContainerColor = CardFill,
                cursorColor = Ink
            )
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(2.5.dp).background(Ink))
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
fun NetworkMenuGrid(query: String, onOpen: (String) -> Unit) {
    val searching = query.isNotBlank()
    val flat = menuCategories.flatMap { it.second }
    val shown = if (!searching) emptyList() else flat.filter {
        it.title.contains(query, ignoreCase = true) || it.sub.contains(query, ignoreCase = true)
    }
    Column(Modifier.fillMaxSize()) {
        if (searching) {
            if (shown.isEmpty()) {
                Text("Tidak ada fitur yang cocok dengan \"$query\".", color = Muted)
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 100.dp)
                ) {
                    items(shown.chunked(2)) { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (item in pair) MenuCard(item, Modifier.weight(1f), onOpen)
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 100.dp)
            ) {
                for ((category, catItems) in menuCategories) {
                    item(key = "cat-$category") {
                        Text(
                            category.uppercase(),
                            fontWeight = FontWeight.Black, fontSize = 12.sp, color = Muted,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                    items(catItems.chunked(2), key = { "row-" + it.first().key }) { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (item in pair) MenuCard(item, Modifier.weight(1f), onOpen)
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

/** Pengarah sub-layar jaringan berdasarkan kunci section. */
@Composable
fun NetworkSectionScreen(section: String, manager: SessionManager, onBack: () -> Unit) {
    when (section) {
        "ip" -> IpAddressScreen(manager, onBack)
        "dhcp" -> DhcpServerScreen(manager, onBack)
        "lease" -> DhcpLeaseScreen(manager, onBack)
        "dhcp-network" -> DhcpNetworkScreen(manager, onBack)
        "serviceport" -> ServicePortScreen(manager, onBack)
        "queuetype" -> QueueTypeScreen(manager, onBack)
        "logging" -> LoggingScreen(manager, onBack)
        "route" -> RouteScreen(manager, onBack)
        "arp" -> ArpScreen(manager, onBack)
        "firewall" -> FirewallScreen(manager, onBack)
        "portforward" -> PortForwardScreen(manager, onBack)
        "addrlist" -> AddressListScreen(manager, onBack)
        "koneksi" -> ConnectionsScreen(manager, onBack)
        "hotspot" -> HotspotScreen(manager, onBack)
        "kidcontrol" -> KidControlScreen(manager, onBack)
        "pppoe" -> PppScreen(manager, onBack)
        "queue" -> QueueScreen(manager, onBack)
        "tools" -> ToolsScreen(manager, onBack)
        "sistem" -> SystemScreen(manager, onBack)
        "wireless" -> WirelessScreen(manager, onBack)
        "bridge" -> BridgeScreen(manager, onBack)
        "vlan" -> VlanScreen(manager, onBack)
        "dns" -> DnsScreen(manager, onBack)
        "pool" -> PoolScreen(manager, onBack)
        "dhcp-client" -> DhcpClientScreen(manager, onBack)
        "service" -> ServiceScreen(manager, onBack)
        "sus" -> SusScreen(manager, onBack)
        "neighbor" -> NeighborScreen(manager, onBack)
        "konsol" -> ConsoleScreen(manager, onBack)
        "terminal" -> TerminalScreen(manager, onBack)
        "quickset" -> QuickSetScreen(manager, onBack)
        else -> IpAddressScreen(manager, onBack)
    }
}

@Composable
fun SectionHeader(title: String, onBack: () -> Unit, onRefresh: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        NeoIconButton(Fa.ARROW_LEFT) { onBack() }
        Text(
            title, fontWeight = FontWeight.Black, fontSize = 17.sp,
            modifier = Modifier.weight(1f).padding(start = 10.dp)
        )
        NeoIconButton(Fa.ROTATE_RIGHT) { onRefresh() }
    }
}

/**
 * Kerangka layar daftar: polling berkala + muat ulang manual + status error.
 * Data terakhir tetap tampil bila refresh gagal.
 */
@Composable
private fun <T> PollingSection(
    title: String,
    manager: SessionManager,
    onBack: () -> Unit,
    intervalMs: Long = 10_000,
    fetch: suspend (MikrotikClient) -> List<T>,
    emptyText: String,
    itemKey: (T) -> String,
    fetchWinbox: (suspend (id.mikroku.winbox.WinboxClient) -> List<T>)? = null,
    itemContent: @Composable (T) -> Unit
) {
    var rows by remember { mutableStateOf<List<T>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(manager, tick) {
        while (isActive) {
            try {
                rows = if (manager.isWinbox && fetchWinbox != null) {
                    manager.runWinbox { fetchWinbox(it) }
                } else {
                    manager.run { fetch(it) }
                }
                error = null
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(intervalMs)
        }
    }

    Column {
        SectionHeader(title, onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        error?.let {
            Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        val list = rows
        when {
            list == null -> Text(
                if (error != null) "Gagal memuat data." else "Memuat…",
                fontWeight = FontWeight.Bold
            )
            list.isEmpty() -> Text(emptyText, color = Muted)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(list, key = { itemKey(it) }) { entry -> itemContent(entry) }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
fun StateTags(vararg tags: Pair<String, Boolean>) {
    val shown = tags.filter { it.second }.map { it.first }
    if (shown.isNotEmpty()) {
        Text(shown.joinToString(" • "), color = Muted, fontSize = 11.sp)
    }
}

private fun ipAddressForm(existing: IpAddressEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Alamat IP" else "Tambah Alamat IP",
        isEdit = edit,
        fields = listOf(
            CrudField("address", "Alamat IP + prefix", existing?.address ?: "",
                hint = "mis. 192.168.88.1/24", required = true),
            CrudField("interface", "Interface", existing?.iface ?: "",
                hint = "mis. ether2, bridge1, wlan1", required = true),
            CrudField("comment", "Komentar", existing?.comment ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/address", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/address", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateIpAddress(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addIpAddress(wb, v)
        }
    )
}

@Composable
private fun IpAddressScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Alamat IP", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Alamat IP", fill = CardFill) { form = ipAddressForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "ip", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchIpAddresses(it) },
            emptyText = "Belum ada alamat IP.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchIpAddresses(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(!e.disabled && !e.invalid, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.address, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        Text(
                            "di ${e.iface}${if (e.network.isNotBlank()) " • network ${e.network}" else ""}",
                            color = Muted, fontSize = 12.sp
                        )
                        StateTags("nonaktif" to e.disabled, "dinamis" to e.dynamic, "invalid" to e.invalid)
                        if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                    }
                }
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/address", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 20, 1, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = ipAddressForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/address", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 20, 1, e.id, "alamat IP") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}

private fun dhcpServerForm(existing: id.mikroku.data.DhcpServerEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Server DHCP" else "Tambah Server DHCP",
        isEdit = edit,
        fields = listOf(
            CrudField("name", "Nama Server", existing?.name ?: "", required = true),
            CrudField("interface", "Interface", existing?.iface ?: "", required = true,
                hint = "mis. bridge1, ether2"),
            CrudField("address-pool", "Address Pool", existing?.addressPool ?: "",
                hint = "kosong = pool bawaan"),
            CrudField("lease-time", "Lease Time", existing?.leaseTime ?: "",
                hint = "mis. 1d, 10m — kosong = bawaan router")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/ip/dhcp-server", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/dhcp-server", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateDhcpServer(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addDhcpServer(wb, v)
        }
    )
}

@Composable
private fun DhcpServerScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Server DHCP", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Server DHCP", fill = CardFill) { form = dhcpServerForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "dhcp-srv", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchDhcpServers(it) },
            emptyText = "Belum ada server DHCP.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchDhcpServers(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(!e.disabled && !e.invalid, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.name, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        val meta = buildString {
                            append("di ${e.iface}")
                            if (e.addressPool.isNotBlank()) append(" • pool ${e.addressPool}")
                            if (e.leaseTime.isNotBlank()) append(" • sewa ${e.leaseTime}")
                        }
                        Text(meta, color = Muted, fontSize = 12.sp)
                        StateTags("nonaktif" to e.disabled, "dinamis" to e.dynamic, "invalid" to e.invalid)
                    }
                }
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/dhcp-server", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 23, 0, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = dhcpServerForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/dhcp-server", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 23, 0, e.id, "server DHCP") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}


private fun dhcpNetworkForm(existing: id.mikroku.data.DhcpNetworkEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Network DHCP" else "Tambah Network DHCP",
        isEdit = edit,
        fields = listOf(
            CrudField("address", "Network", existing?.address ?: "", required = true,
                hint = "mis. 192.168.88.0/24"),
            CrudField("gateway", "Gateway", existing?.gateway ?: "",
                hint = "pisah koma bila lebih dari satu"),
            CrudField("dns-server", "DNS Server", existing?.dnsServer ?: "",
                hint = "pisah koma bila lebih dari satu"),
            CrudField("domain", "Domain", existing?.domain ?: ""),
            CrudField("comment", "Komentar", existing?.comment ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/dhcp-server/network", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/dhcp-server/network", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateDhcpNetwork(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addDhcpNetwork(wb, v)
        }
    )
}

@Composable
private fun DhcpNetworkScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Network DHCP", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Network DHCP", fill = CardFill) { form = dhcpNetworkForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "dhcp-net", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchDhcpNetworks(it) },
            emptyText = "Belum ada network DHCP.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchDhcpNetworks(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(!e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.address, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        if (e.gateway.isNotBlank()) Text("gateway ${e.gateway}", color = Muted, fontSize = 12.sp)
                        if (e.dnsServer.isNotBlank()) Text("DNS ${e.dnsServer}", color = Muted, fontSize = 12.sp)
                        if (e.domain.isNotBlank()) Text("domain ${e.domain}", color = Muted, fontSize = 11.sp)
                        StateTags("nonaktif" to e.disabled, "dinamis" to e.dynamic)
                        if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                    }
                }
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/dhcp-server/network", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 23, 2, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = dhcpNetworkForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/dhcp-server/network", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 23, 2, e.id, "network DHCP") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}


private fun queueTypeForm(existing: id.mikroku.data.QueueTypeEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Tipe Antrean" else "Tambah Tipe Antrean",
        isEdit = edit,
        fields = listOf(
            CrudField("name", "Nama Tipe", existing?.name ?: "", required = true),
            CrudField("kind", "Kind", existing?.kind?.substringBefore(" ") ?: "",
                hint = "lewat WinBox baru pfifo yang terpetakan",
                options = listOf("pfifo"))
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/queue/type", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/queue/type", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateQueueType(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addQueueType(wb, v)
        }
    )
}

@Composable
private fun QueueTypeScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Tipe Antrean", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Tipe Antrean", fill = CardFill) { form = queueTypeForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "qtype", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchQueueTypes(it) },
            emptyText = "Belum ada tipe antrean.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchQueueTypes(it) }
        ) { e, onChanged ->
            NeoCard {
                Column {
                    Text(e.name, fontWeight = FontWeight.Black, fontSize = 15.sp)
                    if (e.kind.isNotBlank()) Text("kind: ${e.kind}", color = Muted, fontSize = 12.sp)
                    if (e.detail.isNotBlank()) Text(e.detail, color = Muted, fontSize = 11.sp)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("Ubah") { form = queueTypeForm(e) }
                    ConfirmActionButton("Hapus", run = {
                        manager.runWrite(
                            api = { CrudRepo.remove(it, "/queue/type", e.id) },
                            winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 20, 10, e.id, "tipe antrean") }
                        )
                    }, onDone = onChanged)
                }
            }
        }
    }
}


private fun servicePortForm(existing: id.mikroku.data.ServicePortEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Service Port" else "Tambah Service Port",
        isEdit = edit,
        fields = listOf(
            CrudField("name", "Nama Service", existing?.name ?: "", required = true),
            CrudField("ports", "Daftar Port", existing?.ports ?: "",
                hint = "mis. 21 atau 8000-9000, pisah koma")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/ip/firewall/service-port", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/firewall/service-port", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateServicePort(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addServicePort(wb, v)
        }
    )
}

@Composable
private fun ServicePortScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Service Port", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Service Port", fill = CardFill) { form = servicePortForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "svcport", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchServicePorts(it) },
            emptyText = "Tidak ada service port.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchServicePorts(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(!e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.name, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        if (e.ports.isNotBlank()) Text("port: ${e.ports}", color = Muted, fontSize = 12.sp)
                        if (e.detail.isNotBlank()) Text(e.detail, color = Muted, fontSize = 11.sp)
                        StateTags("nonaktif" to e.disabled)
                    }
                }
                Spacer(Modifier.height(8.dp))
                ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                    manager.runWrite(
                        api = { CrudRepo.set(it, "/ip/firewall/service-port", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                        winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 20, 33, e.id, !e.disabled) }
                    )
                }, onDone = onChanged)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallButton("Ubah") { form = servicePortForm(e) }
                    ConfirmActionButton("Hapus", run = {
                        manager.runWrite(
                            api = { CrudRepo.remove(it, "/ip/firewall/service-port", e.id) },
                            winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 20, 33, e.id, "service port") }
                        )
                    }, onDone = onChanged)
                }
            }
        }
    }
}


private fun loggingActionForm(existing: id.mikroku.data.LoggingActionEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Logging Action" else "Tambah Logging Action",
        isEdit = edit,
        fields = listOf(
            CrudField("name", "Nama Action", existing?.name ?: "", required = true),
            CrudField("target", "Target", existing?.target ?: "",
                hint = "lewat WinBox baru memory yang terpetakan",
                options = listOf("memory"))
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/system/logging/action", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/system/logging/action", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateLoggingAction(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addLoggingAction(wb, v)
        }
    )
}

private fun loggingRuleForm(existing: id.mikroku.data.LoggingRuleEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Logging Rule" else "Tambah Logging Rule",
        isEdit = edit,
        fields = listOf(
            CrudField("topics", "Topics", existing?.topics ?: "", required = true,
                hint = "pisah koma, mis. info, firewall"),
            CrudField("action", "Action", existing?.action ?: "", required = true,
                hint = "nama logging action, mis. memory"),
            CrudField("prefix", "Prefix", existing?.prefix ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/system/logging", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/system/logging", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateLoggingRule(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addLoggingRule(wb, v)
        }
    )
}

@Composable
private fun LoggingScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var tab by remember { mutableStateOf("action") }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Aturan Logging", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        KindChips(
            options = listOf("action" to "Action", "rule" to "Rule"),
            selected = tab,
            onSelect = { tab = it }
        )
        Spacer(Modifier.height(10.dp))
        if (tab == "action") {
            NeoButton("+ Tambah Action", fill = CardFill) { form = loggingActionForm(null) }
            Spacer(Modifier.height(10.dp))
            PollingCards(
                manager = manager, resetKey = "logaction", tick = tick, onChanged = { tick++ },
                fetch = { SystemRepo.fetchLoggingActions(it) },
                emptyText = "Belum ada logging action.",
                itemKey = { it.id },
                fetchWinbox = { id.mikroku.data.WinboxRepos.fetchLoggingActions(it) }
            ) { e, onChanged ->
                NeoCard {
                    Column {
                        Text(e.name, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        if (e.target.isNotBlank()) Text("target: ${e.target}", color = Muted, fontSize = 12.sp)
                        if (e.detail.isNotBlank()) Text(e.detail, color = Muted, fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = loggingActionForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/system/logging/action", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 3, 1, e.id, "logging action") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        } else {
            NeoButton("+ Tambah Rule", fill = CardFill) { form = loggingRuleForm(null) }
            Spacer(Modifier.height(10.dp))
            PollingCards(
                manager = manager, resetKey = "logrule", tick = tick, onChanged = { tick++ },
                fetch = { SystemRepo.fetchLoggingRules(it) },
                emptyText = "Belum ada logging rule.",
                itemKey = { it.id },
                fetchWinbox = { id.mikroku.data.WinboxRepos.fetchLoggingRules(it) }
            ) { e, onChanged ->
                NeoCard {
                    Row {
                        StatusDot(!e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                        Column {
                            Text(
                                e.topics.ifBlank { "-" },
                                fontWeight = FontWeight.Black, fontSize = 15.sp
                            )
                            if (e.action.isNotBlank()) Text("→ ${e.action}", color = Muted, fontSize = 12.sp)
                            if (e.prefix.isNotBlank()) Text("prefix: ${e.prefix}", color = Muted, fontSize = 11.sp)
                            StateTags("nonaktif" to e.disabled)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/system/logging", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 3, 2, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = loggingRuleForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/system/logging", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 3, 2, e.id, "logging rule") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}


private fun dhcpLeaseForm(existing: id.mikroku.data.DhcpLeaseEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Lease DHCP" else "Tambah Lease DHCP",
        isEdit = edit,
        fields = listOf(
            CrudField("address", "Alamat IP", existing?.address ?: "", required = true),
            CrudField("mac-address", "MAC Address", existing?.macAddress ?: "", required = true,
                hint = "mis. AA:BB:CC:DD:EE:FF"),
            CrudField("host-name", "Nama Host", existing?.hostName ?: ""),
            CrudField("comment", "Komentar", existing?.comment ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/dhcp-server/lease", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/dhcp-server/lease", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateDhcpLease(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addDhcpLease(wb, v)
        }
    )
}

@Composable
private fun DhcpLeaseScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Lease DHCP", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Lease DHCP", fill = CardFill) { form = dhcpLeaseForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "lease", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchDhcpLeases(it) },
            emptyText = "Tidak ada lease aktif.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchDhcpLeases(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(e.status == "bound" && !e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(
                            e.hostName.ifBlank { e.address },
                            fontWeight = FontWeight.Black, fontSize = 15.sp
                        )
                        Text(e.address, color = Muted, fontSize = 12.sp)
                        if (e.macAddress.isNotBlank()) Text(e.macAddress, color = Muted, fontSize = 12.sp)
                        val meta = buildString {
                            if (e.status.isNotBlank()) append(e.status)
                            if (e.expiresAfter.isNotBlank()) append(" • sisa ${e.expiresAfter}")
                            if (e.server.isNotBlank()) append(" • server ${e.server}")
                        }
                        if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 11.sp)
                        StateTags("dinamis" to e.dynamic, "nonaktif" to e.disabled)
                        if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (!e.disabled) {
                    ConfirmActionButton("Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/dhcp-server/lease", e.id, mapOf("disabled" to "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 23, 1, e.id, true) }
                        )
                    }, onDone = onChanged)
                } else {
                    ConfirmActionButton("Aktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/dhcp-server/lease", e.id, mapOf("disabled" to "no")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 23, 1, e.id, false) }
                        )
                    }, onDone = onChanged)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (e.dynamic) {
                        ConfirmActionButton("Jadikan Statis", run = {
                            manager.runWrite(
                                api = { CrudRepo.makeLeaseStatic(it, e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.makeLeaseStatic(it, e.id) }
                            )
                        }, onDone = onChanged)
                    } else {
                        SmallButton("Ubah") { form = dhcpLeaseForm(e) }
                    }
                    ConfirmActionButton("Hapus", run = {
                        manager.runWrite(
                            api = { CrudRepo.remove(it, "/ip/dhcp-server/lease", e.id) },
                            winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 23, 1, e.id, "lease DHCP") }
                        )
                    }, onDone = onChanged)
                }
            }
        }
    }
}


private fun routeForm(existing: id.mikroku.data.RouteEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Rute" else "Tambah Rute Statis",
        isEdit = edit,
        fields = listOf(
            CrudField("dst-address", "Jaringan tujuan", existing?.dstAddress ?: "",
                hint = "mis. 0.0.0.0/0 atau 10.10.10.0/24", required = true),
            CrudField("gateway", "Gateway", existing?.gateway ?: "",
                hint = "IP gateway atau nama interface", required = true),
            CrudField("distance", "Distance", existing?.distance ?: "",
                hint = "kosong = 1"),
            CrudField("comment", "Komentar", existing?.comment ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/route", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/route", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateRoute(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addRoute(wb, v)
        }
    )
}

@Composable
private fun RouteScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Routing", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Rute", fill = CardFill) { form = routeForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "route", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchRoutes(it) },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchRoutes(it) },
            emptyText = "Belum ada rute.",
            itemKey = { it.id }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(e.active && !e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.dstAddress, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        if (e.gateway.isNotBlank()) {
                            Text("via ${e.gateway}", color = Muted, fontSize = 12.sp)
                        }
                        val meta = buildString {
                            if (e.distance.isNotBlank()) append("distance ${e.distance}")
                            if (e.active) append(" • aktif")
                        }
                        if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 11.sp)
                        StateTags("dinamis" to e.dynamic, "nonaktif" to e.disabled)
                        if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                    }
                }
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/route", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 44, 1, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = routeForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/route", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 44, 1, e.id, "rute") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}

private fun addressListForm(existing: id.mikroku.data.AddressListEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Address List" else "Tambah Address List",
        isEdit = edit,
        fields = listOf(
            CrudField("list", "Nama List", existing?.list ?: "",
                hint = "mis. blokir, lokal, vpn", required = true),
            CrudField("address", "Alamat IP / jaringan", existing?.address ?: "",
                hint = "mis. 192.168.88.10 atau 10.0.0.0/8", required = true),
            CrudField("comment", "Komentar", existing?.comment ?: "")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/firewall/address-list", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/firewall/address-list", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateAddressList(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addAddressList(wb, v)
        }
    )
}

@Composable
private fun AddressListScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Address List", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Entri", fill = CardFill) { form = addressListForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "addrlist", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchAddressList(it) },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchAddressList(it) },
            emptyText = "Belum ada entri address list.",
            itemKey = { it.id }
        ) { e, onChanged ->
            NeoCard {
                Text(e.address, fontWeight = FontWeight.Black, fontSize = 15.sp)
                Text("list: ${e.list}", color = Muted, fontSize = 12.sp)
                StateTags("nonaktif" to e.disabled, "dinamis" to e.dynamic)
                if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/firewall/address-list", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 20, 35, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = addressListForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/firewall/address-list", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 20, 35, e.id, "entri address-list") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionsScreen(manager: SessionManager, onBack: () -> Unit) {
    var rows by remember { mutableStateOf<List<id.mikroku.data.ConnectionEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var proto by remember { mutableStateOf("semua") }
    var cari by remember { mutableStateOf("") }

    LaunchedEffect(manager, tick) {
        while (isActive) {
            try {
                rows = if (manager.isWinbox) {
                    manager.runWinbox { id.mikroku.data.WinboxRepos.fetchConnections(it) }
                } else {
                    manager.run { NetworkRepo.fetchConnections(it) }
                }
                error = null
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(10_000)
        }
    }

    val all = rows
    val filtered = all?.filter { e ->
        (proto == "semua" || e.protocol.equals(proto, ignoreCase = true)) &&
            (cari.isBlank() || e.srcAddress.contains(cari, true) || e.dstAddress.contains(cari, true))
    }

    Column {
        SectionHeader("Koneksi Aktif", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        Text(
            "Koneksi yang sedang lewat router (maks 500 entri pertama).",
            color = Muted, fontSize = 12.sp
        )
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.OutlinedTextField(
            cari, { cari = it },
            Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Cari alamat IP…") }
        )
        Spacer(Modifier.height(8.dp))
        KindChips(
            listOf("semua" to "Semua", "tcp" to "TCP", "udp" to "UDP", "icmp" to "ICMP"),
            proto
        ) { proto = it }
        Spacer(Modifier.height(10.dp))
        error?.let {
            Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        when {
            all == null -> Text(
                if (error != null) "Gagal memuat data." else "Memuat…",
                fontWeight = FontWeight.Bold
            )
            filtered.isNullOrEmpty() -> Text("Tidak ada koneksi yang cocok.", color = Muted)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(filtered, key = { it.id }) { e ->
                    NeoCard {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                e.protocol.uppercase().ifBlank { "-" },
                                fontWeight = FontWeight.Black, fontSize = 13.sp
                            )
                            if (e.state.isNotBlank()) {
                                Text(e.state, color = Muted, fontSize = 11.sp)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("${e.srcAddress} → ${e.dstAddress}", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        val meta = buildString {
                            append("↓ ${formatBytes(e.origBytes)} • ↑ ${formatBytes(e.replBytes)}")
                            if (e.timeout.isNotBlank()) append(" • sisa ${e.timeout}")
                        }
                        Text(meta, color = Muted, fontSize = 11.sp)
                        Spacer(Modifier.height(8.dp))
                        ConfirmActionButton("Putus", run = {
                            manager.runNoRetry { CrudRepo.remove(it, "/ip/firewall/connection", e.id) }
                        }, onDone = { tick++ })
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

private fun arpForm(existing: id.mikroku.data.ArpEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah Entri ARP" else "Tambah Entri ARP",
        isEdit = edit,
        fields = listOf(
            CrudField("address", "Alamat IP", existing?.address ?: "", required = true),
            CrudField("mac-address", "MAC Address", existing?.macAddress ?: "", required = true,
                hint = "mis. AA:BB:CC:DD:EE:FF"),
            CrudField("interface", "Interface", existing?.iface ?: "", required = true,
                hint = "mis. ether2, bridge1"),
            CrudField("published", "Published", "",
                options = listOf("yes", "no")),
            CrudField("comment", "Komentar", "", skipBlankOnEdit = true)
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, "/ip/arp", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/arp", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateArp(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addArp(wb, v)
        }
    )
}

@Composable
private fun ArpScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }
    Column {
        SectionHeader("Tabel ARP", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Entri ARP", fill = CardFill) { form = arpForm(null) }
        Spacer(Modifier.height(10.dp))
        PollingCards(
            manager = manager, resetKey = "arp", tick = tick, onChanged = { tick++ },
            fetch = { NetworkRepo.fetchArp(it) },
            emptyText = "Belum ada entri ARP.",
            itemKey = { it.id },
            fetchWinbox = { id.mikroku.data.WinboxRepos.fetchArp(it) }
        ) { e, onChanged ->
            NeoCard {
                Row {
                    StatusDot(e.complete && !e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                    Column {
                        Text(e.address, fontWeight = FontWeight.Black, fontSize = 15.sp)
                        if (e.macAddress.isNotBlank()) Text(e.macAddress, color = Muted, fontSize = 12.sp)
                        if (e.iface.isNotBlank()) Text("di ${e.iface}", color = Muted, fontSize = 12.sp)
                        StateTags("dinamis" to e.dynamic, "nonaktif" to e.disabled, "tidak lengkap" to !e.complete)
                    }
                }
                if (!e.dynamic) {
                    Spacer(Modifier.height(8.dp))
                    ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                        manager.runWrite(
                            api = { CrudRepo.set(it, "/ip/arp", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                            winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 20, 8, e.id, !e.disabled) }
                        )
                    }, onDone = onChanged)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Ubah") { form = arpForm(e) }
                        ConfirmActionButton("Hapus", run = {
                            manager.runWrite(
                                api = { CrudRepo.remove(it, "/ip/arp", e.id) },
                                winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 20, 8, e.id, "entri ARP") }
                            )
                        }, onDone = onChanged)
                    }
                }
            }
        }
    }
}


@Composable
fun SmallButton(
    text: String,
    fill: Color = CardFill,
    textColor: Color = Ink,
    onClick: () -> Unit
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(fill)
            .border(2.dp, Ink, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text, fontWeight = FontWeight.Black, fontSize = 12.sp, color = textColor)
    }
}

private fun dnsStaticForm(existing: id.mikroku.data.DnsStaticEntry?): CrudFormSpec {
    val edit = existing != null
    return CrudFormSpec(
        title = if (edit) "Ubah DNS Statis" else "Tambah DNS Statis",
        isEdit = edit,
        fields = listOf(
            CrudField("name", "Nama Host", existing?.name ?: "", required = true,
                hint = "mis. server.lan"),
            CrudField("address", "Alamat IP", existing?.address ?: "", required = true),
            CrudField("ttl", "TTL", existing?.ttl ?: "",
                hint = "mis. 1d atau 86400 — kosong = bawaan router")
        ),
        submit = { client, v ->
            if (edit) {
                val attrs = v.filter { (_, value) -> value.isNotBlank() }
                CrudRepo.set(client, "/ip/dns/static", existing!!.id, attrs)
            } else {
                CrudRepo.add(client, "/ip/dns/static", v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateDnsStatic(wb, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addDnsStatic(wb, v)
        }
    )
}

private fun dnsSettingsForm(d: DnsInfo): CrudFormSpec {
    return CrudFormSpec(
        title = "Ubah Pengaturan DNS",
        isEdit = true,
        fields = listOf(
            CrudField("allow-remote-requests", "Terima Permintaan DNS", if (d.allowRemoteRequests) "yes" else "no",
                options = listOf("yes", "no")),
            CrudField("cache-size", "Ukuran Cache (KiB)", d.cacheSize,
                hint = "mis. 2048"),
            CrudField("cache-max-ttl", "TTL Maks Cache", "",
                hint = "mis. 1w atau 86400 — kosong = tidak diubah")
        ),
        submit = { client, v ->
            val attrs = mutableListOf<String>()
            v["allow-remote-requests"]?.takeIf { it.isNotBlank() }?.let {
                attrs += "=allow-remote-requests=$it"
            }
            v["cache-size"]?.takeIf { it.isNotBlank() }?.let {
                attrs += "=cache-size=$it"
            }
            v["cache-max-ttl"]?.takeIf { it.isNotBlank() }?.let {
                attrs += "=cache-max-ttl=$it"
            }
            if (attrs.isNotEmpty()) client.runCommand("/ip/dns/set", *attrs.toTypedArray())
        },
        submitWinbox = { wb, v ->
            id.mikroku.data.WinboxWrite.updateDnsSettings(wb, v)
        }
    )
}

@Composable
private fun DnsScreen(manager: SessionManager, onBack: () -> Unit) {
    var info by remember { mutableStateOf<DnsInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }

    LaunchedEffect(manager, tick) {
        while (isActive) {
            try {
                info = if (manager.isWinbox) {
                    manager.runWinbox { id.mikroku.data.WinboxRepos.fetchDns(it) }
                } else {
                    manager.run { NetworkRepo.fetchDns(it) }
                }
                error = null
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(30_000)
        }
    }

    Column {
        SectionHeader("DNS", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        error?.let {
            Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        val d = info
        when {
            d == null -> Text(
                if (error != null) "Gagal memuat data." else "Memuat…",
                fontWeight = FontWeight.Bold
            )
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    NeoCard {
                        Text("PENGATURAN DNS", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                        Spacer(Modifier.height(4.dp))
                        if (d.servers.isNotBlank()) {
                            Text("Server: ${d.servers}", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        if (d.dynamicServers.isNotBlank()) {
                            Text("Server dinamis: ${d.dynamicServers}", color = Muted, fontSize = 12.sp)
                        }
                        if (d.servers.isBlank() && d.dynamicServers.isBlank()) {
                            Text("Tidak ada server DNS terpasang.", color = Muted, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Terima request DNS dari jaringan: ${if (d.allowRemoteRequests) "ya" else "tidak"}",
                            color = Muted, fontSize = 12.sp
                        )
                        if (d.cacheSize.isNotBlank()) {
                            Text(
                                "Cache terpakai: ${d.cacheUsed} / ${d.cacheSize} KiB • ${d.cacheEntries} entri",
                                color = Muted, fontSize = 12.sp
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        SmallButton("Ubah Pengaturan") { form = dnsSettingsForm(d) }
                    }
                }
                item {
                    Text("DNS Statis (${d.staticEntries.size})", fontWeight = FontWeight.Black, fontSize = 14.sp)
                }
                item {
                    NeoButton("+ Tambah Entri Statis", fill = CardFill) { form = dnsStaticForm(null) }
                }
                if (d.staticEntries.isEmpty()) {
                    item { Text("Belum ada entri DNS statis.", color = Muted) }
                } else {
                    items(d.staticEntries, key = { it.id }) { e ->
                        NeoCard {
                            Row {
                                StatusDot(!e.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                                Column {
                                    Text(e.name, fontWeight = FontWeight.Black, fontSize = 14.sp)
                                    if (e.address.isNotBlank()) {
                                        Text(e.address, color = Muted, fontSize = 12.sp)
                                    }
                                    val meta = buildString {
                                        if (e.ttl.isNotBlank()) append("TTL ${e.ttl}")
                                        if (e.disabled) append(" • nonaktif")
                                    }
                                    if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 11.sp)
                                    if (e.comment.isNotBlank()) Text(e.comment, color = Muted, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            ConfirmActionButton(if (e.disabled) "Aktifkan" else "Nonaktifkan", run = {
                                manager.runWrite(
                                    api = { CrudRepo.set(it, "/ip/dns/static", e.id, mapOf("disabled" to if (e.disabled) "no" else "yes")) },
                                    winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 14, 1, e.id, !e.disabled, disabledKey = 0x000003) }
                                )
                            }, onDone = { tick++ })
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallButton("Ubah") { form = dnsStaticForm(e) }
                                ConfirmActionButton("Hapus", run = {
                                    manager.runWrite(
                                        api = { CrudRepo.remove(it, "/ip/dns/static", e.id) },
                                        winbox = { id.mikroku.data.WinboxWrite.removeEntry(it, 14, 1, e.id, "entri DNS statis") }
                                    )
                                }, onDone = { tick++ })
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

private fun firewallForm(kind: String, existing: FirewallRule?): CrudFormSpec {
    val edit = existing != null
    val chains = when (kind) {
        "nat" -> listOf("srcnat", "dstnat")
        "mangle" -> listOf("prerouting", "input", "forward", "output", "postrouting")
        else -> listOf("input", "forward", "output")
    }
    val actions = when (kind) {
        "nat" -> listOf("masquerade", "src-nat", "dst-nat", "redirect", "netmap", "accept")
        "mangle" -> listOf("mark-connection", "mark-packet", "mark-routing", "change-mss", "accept", "log")
        else -> listOf("accept", "drop", "reject", "tarpit", "log", "jump")
    }
    val fields = mutableListOf(
        CrudField("chain", "Chain", existing?.chain ?: chains.first(), required = true, options = chains),
        CrudField("action", "Action", existing?.action ?: actions.first(), required = true, options = actions),
        CrudField("src-address", "Src. Address", existing?.srcAddress ?: "", hint = "kosong = semua"),
        CrudField("dst-address", "Dst. Address", existing?.dstAddress ?: "", hint = "kosong = semua"),
        CrudField("protocol", "Protokol", existing?.protocol ?: "", options = listOf("tcp", "udp", "icmp")),
        CrudField("dst-port", "Dst. Port", existing?.dstPort ?: "", hint = "mis. 80, 443, 8000-9000"),
        CrudField("in-interface", "In. Interface", existing?.inInterface ?: ""),
        CrudField("out-interface", "Out. Interface", existing?.outInterface ?: "")
    )
    if (kind == "nat") {
        fields += CrudField("to-addresses", "To Addresses", existing?.toAddresses ?: "")
        fields += CrudField("to-ports", "To Ports", existing?.toPorts ?: "")
    }
    if (kind == "mangle") {
        fields += CrudField("new-connection-mark", "New Conn. Mark", existing?.newConnectionMark ?: "")
        fields += CrudField("new-packet-mark", "New Packet Mark", existing?.newPacketMark ?: "")
        fields += CrudField("new-routing-mark", "New Routing Mark", existing?.newRoutingMark ?: "")
    }
    fields += CrudField("comment", "Komentar", existing?.comment ?: "")
    val path = "/ip/firewall/$kind"
    val kindLabel = kind.replaceFirstChar { it.uppercase() }
    return CrudFormSpec(
        title = if (edit) "Ubah Rule $kindLabel" else "Tambah Rule $kindLabel",
        isEdit = edit,
        fields = fields,
        submit = { client, v ->
            if (edit) {
                // Saat edit, kolom kosong (selain komentar) tidak dikirim:
                // mencegah trap dari properti enum yang tidak bisa dikosongkan.
                val attrs = v.filter { (k, value) -> value.isNotBlank() || k == "comment" }
                CrudRepo.set(client, path, existing!!.id, attrs)
            } else {
                CrudRepo.add(client, path, v.filterValues { it.isNotBlank() })
            }
        },
        submitWinbox = { wb, v ->
            if (edit) id.mikroku.data.WinboxWrite.updateFirewallRule(wb, kind, existing!!.id, v)
            else id.mikroku.data.WinboxWrite.addFirewallRule(wb, kind, v)
        }
    )
}

@Composable
private fun FirewallScreen(manager: SessionManager, onBack: () -> Unit) {
    var kind by remember { mutableStateOf("filter") }
    var rules by remember { mutableStateOf<List<FirewallRule>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var confirmId by remember { mutableStateOf<String?>(null) }
    var actionMsg by remember { mutableStateOf<String?>(null) }
    var form by remember { mutableStateOf<CrudFormSpec?>(null) }
    val scope = rememberCoroutineScope()

    val f = form
    if (f != null) {
        CrudFormScreen(f, manager, onDone = { form = null; tick++ }, onCancel = { form = null })
        return
    }

    LaunchedEffect(manager, kind, tick) {
        while (isActive) {
            try {
                rules = if (manager.isWinbox) {
                    when (kind) {
                        "nat" -> manager.runWinbox { id.mikroku.data.WinboxRepos.fetchFirewallNat(it) }
                        "filter" -> manager.runWinbox { id.mikroku.data.WinboxRepos.fetchFirewallFilter(it) }
                        else -> throw ApiException(
                            "Firewall $kind belum tersedia lewat WinBox — " +
                                "baru NAT dan Filter yang terpetakan. Pakai metode API/API-SSL untuk $kind."
                        )
                    }
                } else {
                    manager.run { NetworkRepo.fetchFirewall(it, kind) }
                }
                error = null
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(10_000)
        }
    }

    Column {
        SectionHeader("Firewall", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((k, label) in listOf("filter" to "Filter", "nat" to "NAT", "mangle" to "Mangle")) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (kind == k) MikroYellow else CardFill)
                        .border(2.dp, Ink, RoundedCornerShape(8.dp))
                        .clickable {
                            kind = k
                            rules = null
                            confirmId = null
                            actionMsg = null
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, fontWeight = FontWeight.Black, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        NeoButton("+ Tambah Rule", fill = CardFill) { form = firewallForm(kind, null) }
        Spacer(Modifier.height(10.dp))
        actionMsg?.let {
            Text(it, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        error?.let {
            Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
        }
        val list = rules
        when {
            list == null -> Text(
                if (error != null) "Gagal memuat data." else "Memuat…",
                fontWeight = FontWeight.Bold
            )
            list.isEmpty() -> Text("Belum ada rule $kind.", color = Muted)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(list, key = { it.id.ifBlank { it.hashCode().toString() } }) { rule ->
                    NeoCard {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(Modifier.weight(1f)) {
                                StatusDot(
                                    !rule.disabled && !rule.invalid,
                                    Modifier.padding(top = 4.dp, end = 7.dp)
                                )
                                Column {
                                    Text(
                                        "${rule.chain} • ${rule.action}",
                                        fontWeight = FontWeight.Black, fontSize = 14.sp
                                    )
                                    rule.detailLines.forEach {
                                        Text(it, color = Muted, fontSize = 12.sp)
                                    }
                                    if (rule.comment.isNotBlank()) {
                                        Text(rule.comment, color = Muted, fontSize = 11.sp)
                                    }
                                    Text(
                                        "${formatBytes(rule.bytes)} • ${rule.packets} paket",
                                        color = Muted, fontSize = 11.sp
                                    )
                                    StateTags(
                                        "nonaktif" to rule.disabled,
                                        "dinamis" to rule.dynamic,
                                        "invalid" to rule.invalid
                                    )
                                }
                            }
                            if (!rule.dynamic && rule.id.isNotBlank() && confirmId != rule.id) {
                                SmallButton(if (rule.disabled) "Aktifkan" else "Nonaktifkan") {
                                    confirmId = rule.id
                                    actionMsg = null
                                }
                            }
                        }
                        if (confirmId == rule.id) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Yakin ${if (rule.disabled) "aktifkan" else "nonaktifkan"} rule ini?",
                                fontWeight = FontWeight.Bold, fontSize = 12.sp
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallButton("Batal") { confirmId = null }
                                SmallButton(
                                    "Ya, ${if (rule.disabled) "Aktifkan" else "Nonaktifkan"}",
                                    fill = MikroRed, textColor = Color.White
                                ) {
                                    scope.launch {
                                        try {
                                            manager.runWrite(
                                                api = { NetworkRepo.setFirewallDisabled(it, kind, rule.id, !rule.disabled) },
                                                winbox = { id.mikroku.data.WinboxWrite.setDisabled(it, 20, if (kind == "nat") 5 else 3, rule.id, !rule.disabled) }
                                            )
                                            actionMsg =
                                                "Rule ${rule.chain}/${rule.action} ${if (rule.disabled) "diaktifkan" else "dinonaktifkan"}."
                                            tick++
                                        } catch (e: Exception) {
                                            actionMsg = friendlyError(e)
                                        }
                                        confirmId = null
                                    }
                                }
                            }
                        }
                        if (!rule.dynamic && rule.id.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallButton("Ubah") { form = firewallForm(kind, rule) }
                                ConfirmActionButton("Hapus", run = {
                                    manager.runWrite(
                                        api = { CrudRepo.remove(it, "/ip/firewall/$kind", rule.id) },
                                        winbox = {
                                            val handler = when (kind) {
                                                "nat" -> 5
                                                "filter" -> 3
                                                else -> throw ApiException("Firewall $kind belum tersedia lewat WinBox")
                                            }
                                            id.mikroku.data.WinboxWrite.removeEntry(it, 20, handler, rule.id, "rule firewall")
                                        }
                                    )
                                }, onDone = { tick++ })
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

// ---------------- Port Forwarding (wizard) ----------------

@Composable
private fun PfField(
    value: String,
    onValue: (String) -> Unit,
    label: String,
    hint: String = "",
    numeric: Boolean = false
) {
    Column {
        androidx.compose.material3.OutlinedTextField(
            value, onValue,
            Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(label) },
            placeholder = if (hint.isNotBlank()) ({ Text(hint) }) else null,
            shape = RoundedCornerShape(12.dp),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = if (numeric) androidx.compose.ui.text.input.KeyboardType.Number
                else androidx.compose.ui.text.input.KeyboardType.Text
            ),
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Ink,
                unfocusedBorderColor = Ink.copy(alpha = 0.4f),
                focusedContainerColor = CardFill,
                unfocusedContainerColor = CardFill,
                cursorColor = Ink
            )
        )
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Wizard Port Forwarding: formulir sederhana yang menulis rule dst-nat
 * biasa (komentar berawalan MikroKu-PF) + daftar rule hasil wizard dengan
 * hapus/nonaktifkan. Rule NAT manual user tidak ditampilkan di sini.
 */
@Composable
fun PortForwardScreen(manager: SessionManager, onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    var rows by remember { mutableStateOf<List<FirewallRule>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var ifaces by remember { mutableStateOf<List<String>>(emptyList()) }

    var protocol by remember { mutableStateOf("tcp") }
    var inIface by remember { mutableStateOf("") }
    var dstAddress by remember { mutableStateOf("") }
    var dstPort by remember { mutableStateOf("") }
    var toAddress by remember { mutableStateOf("") }
    var toPort by remember { mutableStateOf("") }
    var toPortEdited by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(manager, tick) {
        try { ifaces = manager.run { NetworkRepo.fetchInterfaceNames(it) } } catch (e: Exception) { }
        while (isActive) {
            try {
                rows = manager.run { NetworkRepo.fetchPortForwards(it) }
                loadError = null
            } catch (e: Exception) {
                loadError = friendlyError(e)
            }
            delay(10_000)
        }
    }

    Column {
        SectionHeader("Port Forwarding", onBack) { tick++ }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(
                "Teruskan port dari sisi publik router ke satu perangkat di LAN " +
                    "(mis. port 8080 publik → web server 192.168.88.10 port 80). " +
                    "Pandu ini menulis rule dst-nat biasa di Firewall → NAT dengan " +
                    "komentar penanda MikroKu-PF; rule NAT manualmu tidak tampil di sini.",
                color = Muted, fontSize = 12.sp
            )
            Spacer(Modifier.height(10.dp))
            Text("Protokol", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            KindChips(
                listOf("tcp" to "TCP", "udp" to "UDP", "both" to "Keduanya"),
                protocol
            ) { protocol = it }
            Spacer(Modifier.height(8.dp))
            Text("Interface Masuk (publik)", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            KindChips(
                listOf("" to "Semua") + ifaces.map { it to it },
                inIface
            ) { inIface = it }
            Spacer(Modifier.height(8.dp))
            PfField(dstAddress, { dstAddress = it }, "Alamat Tujuan Publik (opsional)", "kosong = IP publik router")
            PfField(dstPort, {
                dstPort = it
                if (!toPortEdited) toPort = it
            }, "Port Publik", "mis. 8080", numeric = true)
            PfField(toAddress, { toAddress = it }, "IP Perangkat LAN", "mis. 192.168.88.10")
            PfField(toPort, {
                toPort = it
                toPortEdited = true
            }, "Port Perangkat", "mis. 80", numeric = true)
            PfField(note, { note = it }, "Catatan (opsional)", "mis. CCTV gudang")
            NeoButton(
                if (busy) "Menulis Rule…" else "Tambah Port Forwarding",
                fill = CardFill, enabled = !busy
            ) {
                val dp = dstPort.trim().toIntOrNull()
                val tp = toPort.trim().toIntOrNull()
                when {
                    dp == null || dp !in 1..65535 ->
                        msg = "Port Publik harus angka 1–65535."
                    tp == null || tp !in 1..65535 ->
                        msg = "Port Perangkat harus angka 1–65535."
                    toAddress.isBlank() ->
                        msg = "IP Perangkat LAN wajib diisi."
                    else -> {
                        busy = true
                        msg = null
                        scope.launch {
                            try {
                                val n = manager.runNoRetry {
                                    NetworkRepo.addPortForward(
                                        it, protocol, inIface, dstAddress.trim(),
                                        dp.toString(), toAddress.trim(), tp.toString(),
                                        note.trim()
                                    )
                                }
                                msg = "$n rule port forwarding ditambahkan (lihat Firewall → NAT). " +
                                    "Pastikan perangkat tujuan memang mendengarkan di port itu."
                                tick++
                            } catch (e: Exception) {
                                msg = friendlyError(e)
                            }
                            busy = false
                        }
                    }
                }
            }
            msg?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            Spacer(Modifier.height(18.dp))
            Text("SUDAH DIBUAT PANDU INI", fontWeight = FontWeight.Black, fontSize = 12.sp, color = Muted)
            Spacer(Modifier.height(8.dp))
            loadError?.let {
                Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
            }
            val list = rows
            when {
                list == null -> Text("Memuat…", fontWeight = FontWeight.Bold)
                list.isEmpty() -> Text(
                    "Belum ada port forwarding dari pandu ini.",
                    color = Muted, fontSize = 12.sp
                )
                else -> for (e in list) {
                    NeoCard(Modifier.fillMaxWidth()) {
                        Text(
                            "${e.protocol.uppercase()} ${e.dstAddress.ifBlank { "*" }}:${e.dstPort} → " +
                                "${e.toAddresses}:${e.toPorts}",
                            fontWeight = FontWeight.Black, fontSize = 14.sp
                        )
                        val meta = buildString {
                            if (e.inInterface.isNotBlank()) append("masuk: ${e.inInterface} • ")
                            append(e.comment)
                        }
                        Text(meta, color = Muted, fontSize = 11.sp)
                        StateTags("nonaktif" to e.disabled)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallButton(if (e.disabled) "Aktifkan" else "Nonaktifkan") {
                                scope.launch {
                                    try {
                                        manager.run {
                                            NetworkRepo.setFirewallDisabled(it, "nat", e.id, !e.disabled)
                                        }
                                        tick++
                                    } catch (err: Exception) {
                                        msg = friendlyError(err)
                                    }
                                }
                            }
                            ConfirmActionButton("Hapus", run = {
                                manager.runNoRetry { CrudRepo.remove(it, "/ip/firewall/nat", e.id) }
                            }, onDone = { tick++ })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
