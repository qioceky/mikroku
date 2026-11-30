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
}
