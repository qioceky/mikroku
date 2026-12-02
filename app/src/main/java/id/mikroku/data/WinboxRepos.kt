package id.mikroku.data

import id.mikroku.winbox.M2Codec
import id.mikroku.winbox.M2Row
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pemetaan dataset M2 (WinBox) ke data class yang sama dengan jalur API,
 * agar UI tidak berubah. Pemetaan field terverifikasi di hardware nyata
 * (OmniTIK 5 ac, RouterOS 6.47.10 — lihat TAHAP1-HASIL.md):
 * - [24,2] system resource, [24,1] identity (field 12 = nama)
 * - [20,0] interface (+ grup status filter=7 untuk counter
 *   0x0100fc=rx-byte, 0x0100fd=tx-byte)
 * - [20,1] IP address (be32; interface = row-id)
 * - [23,1] DHCP lease (hanya hitungan untuk dashboard)
 *
 * v1.6.1 (fetch semua dataset 2026-12-01 + dump mentah raw2):
 * - [20,8] ARP (0x01=alamat be32, 0x02=MAC, 0x03=interface row-id)
 * - [20,5] NAT (0x27=chain, 0x28=action; 21=masquerade terbukti dari
 *   rule "NAT Internet" — kode lain belum terpetakan, dikosongkan)
 * - [20,32] connection tracking (0x01=proto, 0x07/0x09=src, 0x08/0x0a=dst,
 *   0x20=orig-bytes, 0x24=repl-bytes; 0x17 timeout-vs-state belum pasti
 *   sehingga state/timeout dikosongkan)
 * - [23,0] DHCP server (0x09=nama, 0x07=interface row-id, 0x05=lease-time dtk)
 * - [23,1] DHCP lease (0x65=alamat be32, 0x64/0x70=MAC, 0x73=host-name)
 * - [20,0] wireless dari baris wlan (0x0007d3=SSID, 0x000c8c=frekuensi,
 *   0x000c8b=channel "5745/20/ac")
 * - [88,1] registration-table (0x01=MAC, 0x02=interface row-id)
 * - [88,14] security-profiles (0x02=nama, 0x15=kunci WPA2 polos)
 *
 * v1.6.4 (batch 1 layar baru dari handler terpetakan):
 * - [23,2] DHCP network (0x01=network be32, 0x03=gateway[], 0x04=dns[])
 * - [20,10] queue type (0x16=nama, 0x15=kind code — arti kode belum
 *   terpetakan, ditampilkan sebagai angka)
 * - [20,33] service-port (0x01=nama, 0x02=ports[]; sip: 0x03=direct-media,
 *   0x04=timeout dtk)
 * - [3,1] logging action (0x01=nama, 0x03/0x05=baris, 0x08=port remote,
 *   0x10=file disk)
 * - [3,2] logging rule (0x01=topics, 0x04=action — dicoba sebagai row-id
 *   ke [3,1], bila tidak cocok ditampilkan sebagai kode)
 */
object WinboxRepos {

    private fun be32Ip(v: Long?): String {
        if (v == null) return "?"
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
        return b.joinToString(".") { (it.toInt() and 0xFF).toString() }
    }

    private fun prefixLen(netmask: Long?): Int {
        if (netmask == null) return 32
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(netmask.toInt()).array()
        return b.sumOf { Integer.bitCount(it.toInt() and 0xFF) }
    }

    private fun macStr(v: ByteArray?): String {
        if (v == null || v.size != 6) return ""
        return v.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Peta row-id interface -> nama, untuk dataset yang merujuk interface. */
    private fun ifaceNameMap(client: WinboxClient): Map<Long?, String> =
        client.getAll(20, 0).associate { it.long(M2Codec.STD_ID) to (it.str(0x010006) ?: "") }

    private fun formatUptime(totalSec: Long): String {
        if (totalSec < 0) return "-"
        val w = totalSec / 604800
        val d = (totalSec % 604800) / 86400
        val h = (totalSec % 86400) / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        val parts = mutableListOf<String>()
        if (w > 0) parts.add("${w}w")
        if (d > 0) parts.add("${d}d")
        if (h > 0) parts.add("${h}h")
        if (m > 0) parts.add("${m}m")
        parts.add("${s}s")
        return parts.joinToString("")
    }

    suspend fun fetchDashboard(client: WinboxClient): DashboardData = withContext(Dispatchers.IO) { synchronized(client) {
        val res = client.get(24, 2)
        val identity = try {
            client.get(24, 1).str(0x00000C)
        } catch (e: Exception) {
            null
        }
        val leaseCount = try {
            client.getCount(23, 1)?.toInt()
        } catch (e: Exception) {
            null // DHCP server belum tentu ada
        }
        DashboardData(
            identity = identity ?: "-",
            boardName = res.str(0x00002C) ?: "-",
            version = res.str(0x000016) ?: "-",
            cpuLoad = res.int(0x000009) ?: res.longs(0x000022)?.firstOrNull()?.toInt(),
            freeMemory = res.long(0x000029),
            totalMemory = res.long(0x000028),
            uptime = res.long(0x000001)?.let { formatUptime(it) } ?: "-",
            clockTime = "-",
            clockDate = "-",
            temperature = null,
            voltage = null,
            hotspotActive = null,
            leaseCount = leaseCount,
            internetStates = emptyList()
        )
    } }

    suspend fun fetchInterfaces(client: WinboxClient): List<InterfaceData> = withContext(Dispatchers.IO) { synchronized(client) {
        val ifaces = client.getAll(20, 0, filter = 7)
        val addrs = try {
            client.getAll(20, 1)
        } catch (e: Exception) {
            emptyList()
        }
        val byRowId = addrs.groupBy { it.long(0x00000A) }
        ifaces.map { r ->
            val rowId = r.long(M2Codec.STD_ID)
            InterfaceData(
                name = r.str(0x010006) ?: "?",
                type = r.str(0x01001E) ?: "",
                running = r.bool(0x01000E) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                rxBytes = r.long(0x0100FC) ?: 0L,
                txBytes = r.long(0x0100FD) ?: 0L,
                ipAddresses = byRowId[rowId]?.map {
                    "${be32Ip(it.long(0x000001))}/${prefixLen(it.long(0x000003))}"
                } ?: emptyList(),
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchIpAddresses(client: WinboxClient): List<IpAddressEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val ifaces = client.getAll(20, 0)
        val nameById = ifaces.associate { it.long(M2Codec.STD_ID) to (it.str(0x010006) ?: "") }
        client.getAll(20, 1).map { r ->
            IpAddressEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                address = "${be32Ip(r.long(0x000001))}/${prefixLen(r.long(0x000003))}",
                network = be32Ip(r.long(0x000002)),
                iface = nameById[r.long(0x00000A)] ?: "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                invalid = r.bool(M2Codec.STD_INVALID) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchArp(client: WinboxClient): List<ArpEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val names = ifaceNameMap(client)
        client.getAll(20, 8).map { r ->
            ArpEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                address = be32Ip(r.long(0x000001)),
                macAddress = macStr(r.bytes(0x000002)),
                iface = names[r.long(0x000003)] ?: "",
                complete = true,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false
            )
        }
    } }

    suspend fun fetchDhcpServers(client: WinboxClient): List<DhcpServerEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val names = ifaceNameMap(client)
        client.getAll(23, 0).map { r ->
            DhcpServerEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000009) ?: "-",
                iface = names[r.long(0x000007)] ?: "",
                addressPool = "",
                leaseTime = r.long(0x000005)?.let { formatUptime(it) } ?: "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                invalid = r.bool(M2Codec.STD_INVALID) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false
            )
        }
    } }

    suspend fun fetchDhcpLeases(client: WinboxClient): List<DhcpLeaseEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(23, 1).map { r ->
            DhcpLeaseEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                address = be32Ip(r.long(0x000065)),
                macAddress = macStr(r.bytes(0x000064) ?: r.bytes(0x000070)),
                hostName = r.str(0x000073) ?: "",
                server = "",
                status = "",
                expiresAfter = "",
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchConnections(client: WinboxClient): List<ConnectionEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 32).take(500).map { r ->
            ConnectionEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                protocol = when (r.long(0x000001)) {
                    1L -> "icmp"
                    6L -> "tcp"
                    17L -> "udp"
                    else -> r.long(0x000001)?.toString() ?: ""
                },
                srcAddress = "${be32Ip(r.long(0x000007))}:${r.long(0x000009) ?: 0}",
                dstAddress = "${be32Ip(r.long(0x000008))}:${r.long(0x00000A) ?: 0}",
                state = "",
                timeout = "",
                origBytes = r.long(0x000020) ?: 0L,
                replBytes = r.long(0x000024) ?: 0L
            )
        }
    } }

    /** NAT saja — handler filter/mangle belum terpetakan di M2. */
    suspend fun fetchFirewallNat(client: WinboxClient): List<FirewallRule> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 5).map { r ->
            FirewallRule(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                chain = r.str(0x000027) ?: "",
                action = when (r.long(0x000028)) {
                    21L -> "masquerade"
                    else -> ""
                },
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                invalid = r.bool(M2Codec.STD_INVALID) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: "",
                bytes = 0L,
                packets = 0L,
                detailLines = emptyList()
            )
        }
    } }

    suspend fun fetchWireless(client: WinboxClient): List<WirelessEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 0).filter { r ->
            r.long(0x010001) == 35L || r.str(0x01001E) == "wlan"
        }.map { r ->
            val freq = r.long(0x000C8C)
            val channel = r.str(0x000C8B)?.split("/")
            WirelessEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x010006) ?: "-",
                ssid = r.str(0x0007D3) ?: "",
                mode = "",
                band = when {
                    freq == null -> ""
                    freq >= 4900 -> "5GHz"
                    freq >= 2300 -> "2.4GHz"
                    else -> ""
                },
                frequency = freq?.toString() ?: "",
                channelWidth = channel?.getOrNull(1) ?: "",
                running = r.bool(0x01000E) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchWirelessClients(client: WinboxClient): List<WirelessClientEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val names = ifaceNameMap(client)
        client.getAll(88, 1).map { r ->
            WirelessClientEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                macAddress = macStr(r.bytes(0x000001)).ifBlank { "-" },
                interfaceName = names[r.long(0x000002)] ?: "",
                signalStrength = "",
                txRate = "",
                rxRate = "",
                uptime = "",
                lastIp = ""
            )
        }
    } }

    suspend fun fetchSecurityProfiles(client: WinboxClient): List<SecurityProfileEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(88, 14).map { r ->
            val name = r.str(0x000002) ?: "-"
            SecurityProfileEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = name,
                mode = "",
                authTypes = "",
                wpa2Key = r.str(0x000015) ?: "",
                isDefault = name == "default",
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchDhcpNetworks(client: WinboxClient): List<DhcpNetworkEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(23, 2).map { r ->
            DhcpNetworkEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                address = be32Ip(r.long(0x000001)),
                gateway = r.longs(0x000003)?.joinToString(",") { be32Ip(it) } ?: "",
                dnsServer = r.longs(0x000004)?.joinToString(",") { be32Ip(it) } ?: "",
                domain = "",
                comment = r.str(M2Codec.STD_COMMENT) ?: "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false
            )
        }
    } }

    suspend fun fetchQueueTypes(client: WinboxClient): List<QueueTypeEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 10).map { r ->
            QueueTypeEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000016) ?: "-",
                // Arti kind code belum terpetakan dari data lapangan;
                // tampilkan angka apa adanya.
                kind = r.long(0x000015)?.let { "kode $it" } ?: "",
                detail = ""
            )
        }
    } }

    suspend fun fetchServicePorts(client: WinboxClient): List<ServicePortEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 33).map { r ->
            val detail = buildList {
                r.bool(0x000003)?.let { add("sip-direct-media=$it") }
                r.long(0x000004)?.let { add("sip-timeout=${it}s") }
            }.joinToString(" • ")
            ServicePortEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000001) ?: "-",
                ports = r.longs(0x000002)?.joinToString(",") ?: "",
                detail = detail,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false
            )
        }
    } }

    suspend fun fetchLoggingActions(client: WinboxClient): List<LoggingActionEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(3, 1).map { r ->
            val detail = buildList {
                (r.long(0x000003) ?: r.long(0x000005))?.let { add("baris=$it") }
                r.long(0x000008)?.let { add("port-remote=$it") }
                // Catatan lapangan menulis "f16" tanpa hex eksplisit;
                // coba 0x10 lalu 0x16 — yang berisi path menang.
                (r.str(0x000010) ?: r.str(0x000016))?.takeIf { it.isNotBlank() }
                    ?.let { add("file=$it") }
            }.joinToString(" • ")
            LoggingActionEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000001) ?: "-",
                target = "",
                detail = detail
            )
        }
    } }

    suspend fun fetchLoggingRules(client: WinboxClient): List<LoggingRuleEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val actionNames = try {
            client.getAll(3, 1).associate { it.long(M2Codec.STD_ID) to (it.str(0x000001) ?: "") }
        } catch (e: Exception) {
            emptyMap()
        }
        client.getAll(3, 2).map { r ->
            val topics = r.strs(0x000001)?.joinToString(",")
                ?: r.longs(0x000001)?.joinToString(",")
                ?: ""
            val actionCode = r.long(0x000004)
            LoggingRuleEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                topics = topics,
                action = actionNames[actionCode]?.takeIf { it.isNotBlank() }
                    ?: actionCode?.let { "kode $it" } ?: "",
                prefix = "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false
            )
        }
    } }
}
