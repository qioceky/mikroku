package id.mikroku.data

import id.mikroku.api.ApiException
import id.mikroku.api.ApiTrapException
import id.mikroku.api.MikrotikClient
import id.mikroku.winbox.WinboxClient
import id.mikroku.winbox.WinboxTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class DashboardData(
    val identity: String,
    val boardName: String,
    val version: String,
    val cpuLoad: Int?,
    val freeMemory: Long?,
    val totalMemory: Long?,
    val uptime: String,
    val clockTime: String,
    val clockDate: String,
    val temperature: String?,
    val voltage: String?,
    val hotspotActive: Int? = null,
    val leaseCount: Int? = null,
    /** Status Internet Detect per interface (nama → internet/wan/lan/no-link). Kosong = fitur tidak aktif. */
    val internetStates: List<Pair<String, String>> = emptyList()
)

data class InterfaceData(
    val name: String,
    val type: String,
    val running: Boolean,
    val disabled: Boolean,
    val rxBytes: Long,
    val txBytes: Long,
    val ipAddresses: List<String>,
    val comment: String
)

/**
 * Hasil koneksi: tepat satu backend terisi — [client] untuk API/API-SSL,
 * [winbox] untuk WinBox — plus sidik jari sertifikat (mode API-SSL) dan
 * sidik jari VPS yang baru dipelajari (mode Remote via SSH). Bila koneksi
 * berjalan lewat terowongan SSH, [tunnel] ikut ditutup bersama sesi.
 */
class RouterSession(
    val client: MikrotikClient?,
    val winbox: WinboxClient?,
    val certFingerprint: String?,
    val sshTunnelFingerprint: String? = null,
    private val tunnel: SshTunnelHandle? = null
) : AutoCloseable {
    override fun close() {
        client?.close()
        winbox?.close()
        tunnel?.close()
    }
}

object MonitorRepo {

    /**
     * Sesi Terminal WinBox: koneksi 8291 tersendiri (termasuk
     * terowongan SSH tersendiri bila profil Remote via SSH) agar
     * output terminal asinkron tidak bercampur sesi data.
     */
    class TerminalSession(
        val terminal: WinboxTerminal,
        val sshTunnelFingerprint: String? = null,
        private val tunnel: SshTunnelHandle? = null
    ) : AutoCloseable {
        override fun close() {
            terminal.close()
            tunnel?.close()
        }
    }

    suspend fun openTerminalSession(
        profile: RouterProfile,
        cols: Int,
        rows: Int
    ): TerminalSession = withContext(Dispatchers.IO) {
        if (profile.connMethod != ConnMethod.WINBOX) {
            throw ApiException(
                "Terminal hanya tersedia lewat metode WinBox — profil ini memakai " +
                    "API/API-SSL, gunakan Konsol API untuk perintah mentah."
            )
        }
        val tunnel = if (profile.viaSshTunnel) SshTunnel.open(profile) else null
        val connectHost = if (tunnel != null) "127.0.0.1" else profile.host
        val connectPort = tunnel?.localPort ?: profile.port
        try {
            val wc = WinboxClient.connect(connectHost, connectPort)
            val terminal = WinboxTerminal(wc, profile.password)
            try {
                wc.login(profile.username, profile.password)
                terminal.open(cols, rows)
            } catch (e: Exception) {
                terminal.close()
                throw e
            }
            TerminalSession(terminal, tunnel?.learnedFingerprint, tunnel)
        } catch (e: Exception) {
            tunnel?.close()
            if (tunnel != null) throw stagedTunnelError(profile, e)
            throw e
        }
    }

    suspend fun openSession(profile: RouterProfile): RouterSession = withContext(Dispatchers.IO) {
        // Remote via SSH: buka terowongan ke VPS dulu, lalu sambung ke
        // 127.0.0.1:<port lokal> yang diteruskan ke router dari sisi VPS.
        val tunnel = if (profile.viaSshTunnel) SshTunnel.open(profile) else null
        val connectHost = if (tunnel != null) "127.0.0.1" else profile.host
        val connectPort = tunnel?.localPort ?: profile.port
        try {
            if (profile.connMethod == ConnMethod.WINBOX) {
                val wc = WinboxClient.connect(connectHost, connectPort)
                try {
                    wc.login(profile.username, profile.password)
                } catch (e: Exception) {
                    wc.close()
                    throw e
                }
                return@withContext RouterSession(
                    null, wc, null, tunnel?.learnedFingerprint, tunnel
                )
            }
            val client = MikrotikClient.connect(
                host = connectHost,
                port = connectPort,
                useSsl = profile.useSsl,
                expectedFingerprint = profile.certFingerprint
            )
            try {
                client.login(profile.username, profile.password)
            } catch (e: Exception) {
                client.close()
                throw e
            }
            RouterSession(
                client, null, client.serverCertFingerprint,
                tunnel?.learnedFingerprint, tunnel
            )
        } catch (e: Exception) {
            tunnel?.close()
            if (tunnel != null) throw stagedTunnelError(profile, e)
            throw e
        }
    }

    /**
     * Bedakan tahap kegagalan Remote via SSH: SSH ke VPS sudah berhasil,
     * yang gagal adalah jangkauan VPS ke router. Penolakan login sah dan
     * sidik jari berubah pesannya tidak diganti.
     */
    private fun stagedTunnelError(profile: RouterProfile, e: Exception): Exception {
        val msg = e.message ?: ""
        if (e is ApiTrapException ||
            msg.contains("Sidik jari", ignoreCase = true) ||
            msg.contains("user/password router salah", ignoreCase = true) ||
            msg.contains("periksa user/password", ignoreCase = true)
        ) return e
        return ApiException(
            "SSH ke VPS berhasil, tapi router ${profile.host.trim()}:${profile.port} " +
                "tidak menjawab dari sisi VPS — cek tunnel router ke VPS dan IP " +
                "tunnel-nya. (Pesan asli: $msg)"
        )
    }

    suspend fun fetchDashboard(client: MikrotikClient): DashboardData = withContext(Dispatchers.IO) { synchronized(client) {
        val resource = client.run("/system/resource/print").firstOrNull() ?: emptyMap()
        val identity = client.run("/system/identity/print").firstOrNull() ?: emptyMap()
        val clock = client.run("/system/clock/print").firstOrNull() ?: emptyMap()
        val health = try {
            client.run("/system/health/print").firstOrNull() ?: emptyMap()
        } catch (e: Exception) {
            emptyMap() // tidak semua board punya sensor health
        }
        val hotspotActive = try {
            client.run("/ip/hotspot/active/print").size
        } catch (e: Exception) {
            null // hotspot belum tentu terpasang
        }
        val leaseCount = try {
            client.run("/ip/dhcp-server/lease/print").size
        } catch (e: Exception) {
            null
        }
        DashboardData(
            identity = identity["name"] ?: "-",
            boardName = resource["board-name"] ?: "-",
            version = resource["version"] ?: "-",
            cpuLoad = resource["cpu-load"]?.toIntOrNull(),
            freeMemory = resource["free-memory"]?.toLongOrNull(),
            totalMemory = resource["total-memory"]?.toLongOrNull(),
            uptime = resource["uptime"] ?: "-",
            clockTime = clock["time"] ?: "-",
            clockDate = clock["date"] ?: "-",
            temperature = health["temperature"],
            voltage = health["voltage"],
            hotspotActive = hotspotActive,
            leaseCount = leaseCount,
            internetStates = try {
                client.run("/interface/detect-internet/state/print")
                    .mapNotNull { r ->
                        val n = r["name"] ?: return@mapNotNull null
                        val s = r["state"] ?: return@mapNotNull null
                        n to s
                    }
            } catch (e: Exception) {
                emptyList() // detect-internet tidak aktif / tidak tersedia
            }
        )
    } }

    suspend fun fetchInterfaces(client: MikrotikClient): List<InterfaceData> = withContext(Dispatchers.IO) { synchronized(client) {
        val ifaces = client.run("/interface/print")
        val addrs = try {
            client.run("/ip/address/print")
        } catch (e: Exception) {
            emptyList()
        }
        val byInterface = addrs.groupBy { it["interface"] ?: "" }
        ifaces.map { f ->
            val name = f["name"] ?: "?"
            InterfaceData(
                name = name,
                type = f["type"] ?: "",
                running = f["running"] == "true",
                disabled = f["disabled"] == "true",
                rxBytes = f["rx-byte"]?.toLongOrNull() ?: 0L,
                txBytes = f["tx-byte"]?.toLongOrNull() ?: 0L,
                ipAddresses = byInterface[name]?.mapNotNull { it["address"] } ?: emptyList(),
                comment = f["comment"] ?: ""
            )
        }
    } }

    suspend fun reboot(client: MikrotikClient) = withContext(Dispatchers.IO) {
        synchronized(client) { client.runCommand("/system/reboot") }
    }

    /**
     * Tes sambung + login; mengembalikan sidik jari yang baru dipelajari
     * (sertifikat API-SSL, kunci host VPS) agar pemanggil bisa menyimpannya.
     */
    suspend fun testConnection(profile: RouterProfile): Pair<String?, String?> =
        withContext(Dispatchers.IO) {
            openSession(profile).use { it.certFingerprint to it.sshTunnelFingerprint }
        }
}
