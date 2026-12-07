package id.mikroku.data

import id.mikroku.winbox.M2Codec
import id.mikroku.winbox.M2Row
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
 *
 * v1.6.5 (batch 2 — probe5/probe6 di 192.168.1.191, RouterOS v6):
 * - [13,1] user (0x01=nama, 0x02=group-id, 0x1f=last-login epoch,
 *   cocok persis m2ir v6; address tidak ada field-nya di WinBox)
 * - [13,2] user group (0x01=nama, 0x02=policy mask) + [13,3] katalog
 *   policy (0x02=nama singkat); aturan decode: bit k = policy id k —
 *   terverifikasi read/write/full cocok persis grup default RouterOS
 * - [20,3] firewall filter (0x27=chain, 0x28=action enum m2ir 11 nilai,
 *   0x0b=protocol; 0 baris di kedua router uji — peta dari m2ir)
 * - [20,35] address-list (0x03=alamat be32, 0xfe0010=nama list;
 *   0 baris di kedua router uji — peta dari m2ir)
 * - [14,1] DNS static (0x01=nama, 0x05=alamat be32, 0x04=TTL,
 *   0x02=tipe 1=A), [14,4] server DNS (0x01=be32, dugaan),
 *   [14,2] settings (0x03=allow-remote, 0x04=cache-size 2048,
 *   0x06=cache-max-ttl, 0x05=cache-used dugaan)
 * - [20,62] neighbors (0x01=IP be32, 0x02=MAC, 0x0b=identity,
 *   0x08=platform, 0x07=version, 0x0c=board, 0x0f=interface,
 *   0x0a=uptime dtk; 0x06 string tambahan artinya belum teridentifikasi)
 * - [16,2] bridge port (peta lengkap m2ir + konfirmasi probe6:
 *   f1=path-cost, f2=priority, f3=interface row-id, f4=bridge row-id,
 *   f19=pvid, f215=hw-offload, 0xfe0005=next-id BUKAN interface)
 * - [16,3] bridge host (f1=interface row-id, f2=MAC, f4=bridge row-id)
 *   + [20,52] cermin FDB (0x0c=MAC, 0x06=umur dtk, dicocokkan per MAC)
 * - [44,1] route (0x01=dst be32, 0x02=netmask, 0x04=gateway[],
 *   0x03=pref-src; 0x07/0x08 belum terpetakan sehingga distance kosong)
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

    /** NAT — filter kini terpetakan (lihat fetchFirewallFilter); mangle belum. */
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

    // ------------------------------------------------------------------ v1.6.5 batch 2

    private fun formatEpoch(sec: Long?): String {
        if (sec == null || sec <= 0) return ""
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(sec * 1000L))
        } catch (e: Exception) {
            ""
        }
    }

    /** Dekode policy mask grup user: bit k = policy id k (katalog [13,3]). */
    private fun decodePolicyMask(mask: Long?, namesById: Map<Long?, String>): String {
        if (mask == null) return ""
        val out = mutableListOf<String>()
        for (k in 1..18) {
            if (mask and (1L shl k) != 0L) {
                namesById[k.toLong()]?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
        }
        return out.joinToString(",")
    }

    suspend fun fetchUsers(client: WinboxClient): List<RouterUserEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val groupNames = try {
            client.getAll(13, 2).associate { it.long(M2Codec.STD_ID) to (it.str(0x000001) ?: "") }
        } catch (e: Exception) {
            emptyMap()
        }
        client.getAll(13, 1).map { r ->
            RouterUserEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000001) ?: "-",
                group = groupNames[r.long(0x000002)] ?: "",
                // WinBox tidak menyerahkan kolom address user.
                address = "",
                lastLoggedIn = formatEpoch(r.long(0x00001F)),
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchUserGroups(client: WinboxClient): List<UserGroupEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val policyNames = try {
            client.getAll(13, 3).associate { it.long(M2Codec.STD_ID) to (it.str(0x000002) ?: "") }
        } catch (e: Exception) {
            emptyMap()
        }
        client.getAll(13, 2).map { r ->
            UserGroupEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x000001) ?: "-",
                policy = decodePolicyMask(r.long(0x000002), policyNames)
            )
        }
    } }

    suspend fun fetchFirewallFilter(client: WinboxClient): List<FirewallRule> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 3).map { r ->
            val actionCode = r.long(0x000028)
            val action = when (actionCode) {
                0L -> "accept"
                1L -> "jump"
                2L -> "return"
                3L -> "log"
                4L -> "passthrough"
                5L -> "add-src-to-address-list"
                6L -> "add-dst-to-address-list"
                10L -> "drop"
                11L -> "reject"
                12L -> "tarpit"
                40L -> "fasttrack-connection"
                null -> ""
                else -> "kode $actionCode"
            }
            val protoCode = r.long(0x00000B)
            val protocol = when (protoCode) {
                1L -> "icmp"
                6L -> "tcp"
                17L -> "udp"
                null -> ""
                else -> "kode $protoCode"
            }
            val detail = buildList {
                r.str(0x000029)?.takeIf { it.isNotBlank() }?.let { add("jump-target=$it") }
                r.str(0x00005B)?.takeIf { it.isNotBlank() }?.let { add("address-list=$it") }
            }
            FirewallRule(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                chain = r.str(0x000027) ?: "",
                action = action,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                invalid = r.bool(M2Codec.STD_INVALID) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: "",
                bytes = 0L,
                packets = 0L,
                detailLines = detail,
                protocol = protocol
            )
        }
    } }

    suspend fun fetchAddressList(client: WinboxClient): List<AddressListEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 35).map { r ->
            AddressListEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                list = r.str(M2Codec.STD_NAME) ?: "",
                address = be32Ip(r.long(0x000003)),
                comment = r.str(M2Codec.STD_COMMENT) ?: "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false
            )
        }
    } }

    suspend fun fetchDns(client: WinboxClient): DnsInfo = withContext(Dispatchers.IO) { synchronized(client) {
        val settings = try {
            client.get(14, 2)
        } catch (e: Exception) {
            null
        }
        val statics = try {
            client.getAll(14, 1)
        } catch (e: Exception) {
            emptyList()
        }
        val servers = try {
            // [14,4] = daftar server DNS (dugaan: 1 baris 192.168.1.1 di sampel).
            client.getAll(14, 4).mapNotNull { it.long(0x000001)?.let { v -> be32Ip(v) } }
        } catch (e: Exception) {
            emptyList()
        }
        val dynamicServers = try {
            // [14,2] 0x0b = array pesan bersarang, tiap baris 0x01 = alamat server.
            settings?.rows(0x00000B)?.mapNotNull { it.long(0x000001)?.let { v -> be32Ip(v) } } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val cacheCount = try {
            client.getCount(14, 3)?.toInt()
        } catch (e: Exception) {
            0
        }
        DnsInfo(
            servers = servers.joinToString(", "),
            dynamicServers = dynamicServers.joinToString(", "),
            allowRemoteRequests = settings?.bool(0x000003) ?: false,
            // 0x05 = cache-used (dugaan, u8): 17 KiB di sampel; belum terverifikasi.
            cacheUsed = settings?.long(0x000005)?.toString() ?: "",
            cacheSize = settings?.long(0x000004)?.toString() ?: "",
            cacheEntries = cacheCount ?: 0,
            staticEntries = statics.map { r ->
                DnsStaticEntry(
                    id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                    name = r.str(0x000001) ?: "-",
                    address = be32Ip(r.long(0x000005)),
                    ttl = r.long(0x000004)?.let { formatUptime(it) } ?: "",
                    disabled = r.bool(0x000003) ?: false,
                    comment = ""
                )
            }
        )
    } }

    suspend fun fetchNeighbors(client: WinboxClient): List<NeighborEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 62).map { r ->
            val platform = r.str(0x000008) ?: ""
            val extra = r.str(0x000006) ?: ""
            val detail = listOf(platform, extra).filter { it.isNotBlank() }.joinToString(" • ")
            NeighborEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                interfaceName = r.str(0x00000F) ?: "",
                address = be32Ip(r.long(0x000001)),
                macAddress = macStr(r.bytes(0x000002)),
                identity = r.str(0x00000B) ?: "",
                version = r.str(0x000007) ?: "",
                board = r.str(0x00000C) ?: "",
                uptime = r.long(0x00000A)?.let { formatUptime(it) } ?: "",
                detail = detail
            )
        }
    } }

    /**
     * Bridge [20,0] tipe 12 (v1.7.0 — tab Bridge jadi bisa baca lewat
     * WinBox; protocol-mode tidak terpetakan di [20,0], tampil kosong).
     */
    suspend fun fetchBridges(client: WinboxClient): List<BridgeEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(20, 0).filter { r ->
            r.long(0x010001) == 12L || r.str(0x01001E) == "bridge"
        }.map { r ->
            BridgeEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                name = r.str(0x010006) ?: "-",
                protocolMode = "",
                macAddress = macStr(r.bytes(0x0003E9) ?: r.bytes(0x000404)),
                running = r.bool(0x01000E) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchBridgePorts(client: WinboxClient): List<BridgePortEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val names = ifaceNameMap(client)
        client.getAll(16, 2).map { r ->
            val pathCost = r.long(0x000001)
            val priority = r.long(0x000002)
            val detail = buildList {
                pathCost?.let { add("biaya $it") }
                priority?.let { add("prioritas $it") }
                if (r.bool(0x0000D7) == true) add("hw-offload")
            }.joinToString(" • ")
            BridgePortEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                interfaceName = names[r.long(0x000003)] ?: "",
                bridge = names[r.long(0x000004)] ?: "",
                pvid = r.long(0x000013)?.toString() ?: "",
                status = if (r.bool(M2Codec.STD_INVALID) == true) "inactive" else "",
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: "",
                detail = detail
            )
        }
    } }

    suspend fun fetchBridgeHosts(client: WinboxClient): List<BridgeHostEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        val names = ifaceNameMap(client)
        // Umur entri dari cermin FDB [20,52], dicocokkan per MAC.
        val ageByMac = try {
            client.getAll(20, 52).associate { macStr(it.bytes(0x00000C)) to it.long(0x000006) }
        } catch (e: Exception) {
            emptyMap()
        }
        client.getAll(16, 3).map { r ->
            val mac = macStr(r.bytes(0x000002))
            BridgeHostEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                macAddress = mac,
                interfaceName = names[r.long(0x000001)] ?: "",
                bridge = names[r.long(0x000004)] ?: "",
                age = ageByMac[mac]?.let { formatUptime(it) } ?: "",
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }

    suspend fun fetchRoutes(client: WinboxClient): List<RouteEntry> = withContext(Dispatchers.IO) { synchronized(client) {
        client.getAll(44, 1).map { r ->
            val gateway = r.longs(0x000004)?.joinToString(",") { be32Ip(it) } ?: ""
            val prefSrc = r.long(0x000003)?.let { be32Ip(it) } ?: ""
            RouteEntry(
                id = (r.long(M2Codec.STD_ID) ?: 0L).toString(),
                dstAddress = "${be32Ip(r.long(0x000001))}/${prefixLen(r.long(0x000002))}",
                gateway = if (prefSrc.isNotBlank() && gateway.isNotBlank()) {
                    "$gateway • pref-src $prefSrc"
                } else {
                    gateway.ifBlank { prefSrc }
                },
                // Field distance belum terpetakan (0x07/0x08) — kosong jujur.
                distance = "",
                // Dugaan: 0x0e=true di kedua baris sampel (default + connected).
                active = r.bool(0x00000E) ?: false,
                dynamic = r.bool(M2Codec.STD_DYNAMIC) ?: false,
                disabled = r.bool(M2Codec.STD_DISABLED) ?: false,
                comment = r.str(M2Codec.STD_COMMENT) ?: ""
            )
        }
    } }
}
