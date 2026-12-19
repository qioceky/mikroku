package id.mikroku.data

import id.mikroku.api.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.PublicKey
import java.security.Security
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * Pandu Remote VPS: memasang server L2TP/IPsec di VPS milik pengguna
 * lewat SSH, supaya MikroTik RouterOS v6 (yang tidak punya WireGuard
 * bawaan) bisa menelepon keluar ke VPS dan terjangkau dari mana saja
 * tanpa membuka port WinBox ke internet.
 *
 * Alur: MikroKu SSH ke VPS (TOFU sidik jari sama seperti terowongan
 * Remote via SSH), mengunggah script instalasi terbundel
 * (assets/remote-vps/install-l2tp-vps.sh), menjalankannya, lalu membaca
 * file kredensial yang digenerate script di VPS
 * (/root/mikrotik-vpn-credentials.txt, mode 600). Kredensial tidak
 * pernah dicetak script dan tidak pernah masuk log aplikasi.
 *
 * Sesudah terpasang, router mendapat IP tunnel tetap 10.10.10.2 dan
 * MikroKu menjangkaunya lewat Remote via SSH yang sudah ada.
 */
object RemoteVpsRepo {

    /** IP tunnel tetap router sebagaimana terlihat dari VPS. */
    const val ROUTER_TUNNEL_IP = "10.10.10.2"

    /** Nama interface l2tp-client yang dibuat di router. */
    const val L2TP_NAME = "l2tp-vps"

    private const val SCRIPT_REMOTE_PATH = "/tmp/mikroku-install-l2tp-vps.sh"
    private const val UNINSTALL_REMOTE_PATH = "/tmp/mikroku-uninstall-l2tp-vps.sh"
    private const val CRED_REMOTE_PATH = "/root/mikrotik-vpn-credentials.txt"

    /** Alamat VPS hanya boleh IP/hostname — ikut masuk perintah shell. */
    private val HOST_PATTERN = Regex("^[A-Za-z0-9._-]+$")

    init {
        // Sama seperti SshTunnel/SftpRepo: sshj di Android perlu
        // BouncyCastle lengkap.
        try {
            if (Security.getProvider("BC")?.javaClass != BouncyCastleProvider::class.java) {
                Security.removeProvider("BC")
                Security.insertProviderAt(BouncyCastleProvider(), 1)
            }
        } catch (e: Exception) {
            // Abaikan — koneksi tetap dicoba dengan provider yang ada.
        }
    }

    /** Kredensial VPN yang digenerate script di VPS. */
    data class VpsCredentials(
        val ipsecPsk: String,
        val vpnUser: String,
        val vpnPassword: String,
        val vpsIp: String,
        val routerTunnelIp: String
    ) {
        /**
         * Perintah MikroTik siap-tempel (dari template mikrotik-client.rsc).
         * Mengandung password + PSK — tampilkan tersamar, jangan dilog.
         */
        fun mikrotikCommand(vpsHost: String): String =
            "/interface l2tp-client add name=$L2TP_NAME connect-to=$vpsHost " +
                "user=$vpnUser password=\"$vpnPassword\" use-ipsec=yes " +
                "ipsec-secret=\"$ipsecPsk\" add-default-route=no allow=mschap2 disabled=no\n\n" +
                "# Opsional, perketat: hanya terima trafik manajemen dari terowongan VPS.\n" +
                "# Periksa urutan rule input yang ada dulu; letakkan sebelum rule drop input.\n" +
                "/ip firewall filter add chain=input in-interface=$L2TP_NAME " +
                "src-address=10.10.10.1 protocol=tcp dst-port=8291,22,80 " +
                "action=accept comment=\"remote via VPS\""

        /** Versi tersamar untuk tampilan (password/PSK tidak terbaca). */
        fun mikrotikCommandMasked(vpsHost: String): String =
            mikrotikCommand(vpsHost)
                .replace(vpnPassword, "••••••••")
                .replace(ipsecPsk, "••••••••")
    }

    /** Hasil pemasangan: kredensial + sidik jari VPS yang baru dipelajari. */
    data class InstallResult(
        val credentials: VpsCredentials,
        val learnedFingerprint: String?
    )

    /** Hasil uninstall: folder backup config di VPS + sidik jari baru. */
    data class UninstallResult(
        val backupDir: String?,
        val learnedFingerprint: String?
    )

    /** Penanda yang diparse dari output script uninstall. */
    data class UninstallMarkers(val ok: Boolean, val backupDir: String?)

    /** Parse penanda script uninstall dari baris-baris outputnya. */
    fun parseUninstallMarkers(lines: List<String>): UninstallMarkers {
        var ok = false
        var backupDir: String? = null
        for (line in lines) {
            val t = line.trim()
            if (t == "UNINSTALL_OK") ok = true
            if (t.startsWith("BACKUP_DIR=")) {
                backupDir = t.substringAfter('=').trim().ifEmpty { null }
            }
        }
        return UninstallMarkers(ok, backupDir)
    }

    /** Status layanan remote di VPS; null = tidak bisa dipastikan. */
    data class VpsStatus(
        val l2tpActive: Boolean?,
        val ipsecActive: Boolean?,
        val routerReachable: Boolean?,
        val credentials: VpsCredentials?,
        val learnedFingerprint: String?
    )

    /**
     * Pasang server L2TP/IPsec di VPS. [scriptBytes] adalah isi script
     * terbundel. [onLine] menerima baris output script apa adanya untuk
     * progres (script tidak pernah mencetak kredensial). Memanggil dari
     * Dispatchers.IO; [onLine] dipanggil dari thread IO.
     */
    suspend fun install(
        host: String,
        port: Int,
        username: String,
        password: String,
        expectedFingerprint: String?,
        scriptBytes: ByteArray,
        onLine: (String) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        val cleanHost = validateHost(host)
        val (ssh, learned) = connect(cleanHost, port, username, password, expectedFingerprint)
        try {
            // Script menulis /etc dan memasang paket — wajib root.
            val uid = exec(ssh, "id -u", 30).output.trim()
            if (uid != "0") {
                throw ApiException(
                    "Pemasangan butuh user root di VPS (user \"$username\" bukan root). " +
                        "Isi User SSH dengan root, lalu coba lagi."
                )
            }
            onLine("Mengunggah script pemasangan…")
            uploadScript(ssh, scriptBytes, SCRIPT_REMOTE_PATH)
            onLine("Menjalankan pemasangan di VPS (bisa beberapa menit)…")
            val tail = mutableListOf<String>()
            var sawOk = false
            val result = execStreaming(
                ssh,
                "VPS_IP=$cleanHost bash $SCRIPT_REMOTE_PATH 2>&1",
                timeoutMinutes = 15
            ) { line ->
                if (line.contains("INSTALL_OK")) sawOk = true
                tail.add(line)
                if (tail.size > 8) tail.removeAt(0)
                onLine(line)
            }
            if (!sawOk || (result.exitStatus != null && result.exitStatus != 0)) {
                throw ApiException(
                    "Pemasangan di VPS belum berhasil. Baris terakhir dari VPS:\n" +
                        tail.joinToString("\n").ifBlank { "(tidak ada output)" } +
                        "\nPeriksa VPS-nya (Ubuntu/Debian, akses root, internet untuk apt), lalu coba lagi — " +
                        "menjalankan ulang aman, kredensial lama dipakai ulang."
                )
            }
            val creds = readCredentials(ssh)
                ?: throw ApiException(
                    "Pemasangan selesai, tetapi file kredensial di VPS tidak terbaca. " +
                        "Coba tombol Cek Status, atau periksa file $CRED_REMOTE_PATH di VPS."
                )
            InstallResult(creds, learned)
        } finally {
            try { ssh.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Cek status layanan remote di VPS + keterjangkauan router dari VPS.
     * Sekalian membaca kredensial bila file-nya ada (mis. sesudah aplikasi
     * dipasang ulang), supaya perintah MikroTik bisa ditampilkan lagi
     * tanpa memasang ulang.
     */
    suspend fun checkStatus(
        host: String,
        port: Int,
        username: String,
        password: String,
        expectedFingerprint: String?
    ): VpsStatus = withContext(Dispatchers.IO) {
        val cleanHost = validateHost(host)
        val (ssh, learned) = connect(cleanHost, port, username, password, expectedFingerprint)
        try {
            val out = exec(
                ssh,
                "echo XL2TPD=\$(systemctl is-active xl2tpd 2>/dev/null); " +
                    "echo STRONGSWAN=\$(systemctl is-active strongswan-starter 2>/dev/null); " +
                    "ping -c 1 -W 2 $ROUTER_TUNNEL_IP >/dev/null 2>&1 && echo PING=ok || echo PING=gagal; " +
                    "test -r $CRED_REMOTE_PATH && echo CREDS=yes || echo CREDS=no",
                timeoutSeconds = 60
            ).output
            fun marker(name: String): String? =
                out.lineSequence().firstOrNull { it.startsWith("$name=") }
                    ?.substringAfter('=')?.trim()
            val creds = if (marker("CREDS") == "yes") readCredentials(ssh) else null
            VpsStatus(
                l2tpActive = marker("XL2TPD")?.let { it == "active" },
                ipsecActive = marker("STRONGSWAN")?.let { it == "active" },
                routerReachable = marker("PING")?.let { it == "ok" },
                credentials = creds,
                learnedFingerprint = learned
            )
        } finally {
            try { ssh.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Terapkan l2tp-client langsung ke router lewat API biner profil
     * lokal [profile]. Mengembalikan pesan hasil untuk ditampilkan.
     * Profil WinBox ditolak jujur (jalur tulisnya belum terpetakan) —
     * pemanggil mengarahkan pengguna ke Salin perintah.
     */
    suspend fun applyToRouter(
        profile: RouterProfile,
        vpsHost: String,
        credentials: VpsCredentials
    ): String {
        if (profile.connMethod == ConnMethod.WINBOX) {
            throw ApiException(
                "Terapkan langsung belum tersedia lewat WinBox — salin perintahnya " +
                    "lalu tempel di WinBox → New Terminal, atau pakai profil metode API/API-SSL."
            )
        }
        val cleanHost = validateHost(vpsHost)
        val manager = SessionManager(profile)
        try {
            return manager.runNoRetry { client ->
                val existing = withContext(Dispatchers.IO) {
                    synchronized(client) {
                        client.run("/interface/l2tp-client/print")
                    }
                }
                if (existing.any { it["name"] == L2TP_NAME }) {
                    return@runNoRetry "Interface \"$L2TP_NAME\" sudah ada di router " +
                        "\"${profile.name}\" — tidak dibuat ulang. Bila isinya perlu diganti, " +
                        "ubah manual di WinBox → PPP → Interface."
                }
                CrudRepo.add(
                    client, "/interface/l2tp-client",
                    linkedMapOf(
                        "name" to L2TP_NAME,
                        "connect-to" to cleanHost,
                        "user" to credentials.vpnUser,
                        "password" to credentials.vpnPassword,
                        "use-ipsec" to "yes",
                        "ipsec-secret" to credentials.ipsecPsk,
                        "add-default-route" to "no",
                        "allow" to "mschap2",
                        "disabled" to "no"
                    )
                )
                // Baca balik: pastikan interface benar-benar tercipta.
                val after = withContext(Dispatchers.IO) {
                    synchronized(client) {
                        client.run("/interface/l2tp-client/print")
                    }
                }
                val created = after.firstOrNull { it["name"] == L2TP_NAME }
                    ?: throw ApiException(
                        "Router menerima perintah, tetapi interface \"$L2TP_NAME\" " +
                            "tidak ditemukan saat dibaca balik — periksa di WinBox → PPP → Interface."
                    )
                val running = created["running"] == "true"
                if (running) {
                    "Interface \"$L2TP_NAME\" terpasang di router \"${profile.name}\" dan " +
                        "sudah tersambung ke VPS. Profil Remote siap dipakai dari tab TERSIMPAN."
                } else {
                    "Interface \"$L2TP_NAME\" terpasang di router \"${profile.name}\", " +
                        "tetapi belum tersambung. Tunggu sebentar lalu Cek Status; bila tetap " +
                        "belum, periksa internet router dan port UDP 500/4500 di firewall cloud VPS."
                }
            }
        } finally {
            manager.close()
        }
    }


    /**
     * Uninstall server L2TP/IPsec dari VPS: kebalikan [install]. Script
     * terbundel membackup config, menghentikan layanan, menghapus aturan
     * firewall + config + file kredensial, dan memverifikasi layanan mati
     * dan port tertutup. Idempoten — aman diulang. [removePackages]
     * sekalian mencopot paket strongswan + xl2tpd (ppp tidak disentuh).
     */
    suspend fun uninstall(
        host: String,
        port: Int,
        username: String,
        password: String,
        expectedFingerprint: String?,
        scriptBytes: ByteArray,
        removePackages: Boolean,
        onLine: (String) -> Unit
    ): UninstallResult = withContext(Dispatchers.IO) {
        val cleanHost = validateHost(host)
        val (ssh, learned) = connect(cleanHost, port, username, password, expectedFingerprint)
        try {
            val uid = exec(ssh, "id -u", 30).output.trim()
            if (uid != "0") {
                throw ApiException(
                    "Uninstall butuh user root di VPS (user \"$username\" bukan root). " +
                        "Isi User SSH dengan root, lalu coba lagi."
                )
            }
            onLine("Mengunggah script uninstall…")
            uploadScript(ssh, scriptBytes, UNINSTALL_REMOTE_PATH)
            onLine("Menjalankan uninstall di VPS…")
            val lines = mutableListOf<String>()
            val env = if (removePackages) "REMOVE_PACKAGES=1 " else ""
            val result = execStreaming(
                ssh,
                "${env}bash $UNINSTALL_REMOTE_PATH 2>&1",
                timeoutMinutes = 15
            ) { line ->
                lines.add(line)
                onLine(line)
            }
            val markers = parseUninstallMarkers(lines)
            if (!markers.ok || (result.exitStatus != null && result.exitStatus != 0)) {
                throw ApiException(
                    "Uninstall di VPS belum tuntas. Baris terakhir dari VPS:\n" +
                        lines.takeLast(8).joinToString("\n").ifBlank { "(tidak ada output)" } +
                        "\nMenjalankan ulang uninstall aman — bagian yang sudah hilang dilewati."
                )
            }
            UninstallResult(markers.backupDir, learned)
        } finally {
            try { ssh.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Hapus sisi router: interface l2tp-client [L2TP_NAME] + aturan
     * firewall filter berkomentar "remote via VPS" lewat API biner profil
     * lokal [profile]. Yang sudah tidak ada dilaporkan apa adanya, bukan
     * error. Profil WinBox ditolak jujur — pemanggil mengarahkan manual.
     */
    suspend fun removeFromRouter(profile: RouterProfile): String {
        if (profile.connMethod == ConnMethod.WINBOX) {
            throw ApiException(
                "Hapus dari router belum tersedia lewat WinBox — hapus manual di " +
                    "WinBox: PPP → Interface → \"$L2TP_NAME\", dan IP → Firewall → " +
                    "Filter Rules yang berkomentar \"remote via VPS\"."
            )
        }
        val manager = SessionManager(profile)
        try {
            return manager.runNoRetry { client ->
                suspend fun print(path: String) = withContext(Dispatchers.IO) {
                    synchronized(client) { client.run("$path/print") }
                }
                val parts = mutableListOf<String>()
                val ifaces = print("/interface/l2tp-client")
                    .filter { it["name"] == L2TP_NAME }
                if (ifaces.isEmpty()) {
                    parts += "Interface \"$L2TP_NAME\" sudah tidak ada di router " +
                        "\"${profile.name}\"."
                } else {
                    for (row in ifaces) {
                        row[".id"]?.let { CrudRepo.remove(client, "/interface/l2tp-client", it) }
                    }
                    val left = print("/interface/l2tp-client")
                        .any { it["name"] == L2TP_NAME }
                    if (left) {
                        throw ApiException(
                            "Interface \"$L2TP_NAME\" masih ada di router " +
                                "\"${profile.name}\" sesudah dihapus — periksa di " +
                                "WinBox → PPP → Interface."
                        )
                    }
                    parts += "Interface \"$L2TP_NAME\" dihapus dari router " +
                        "\"${profile.name}\"."
                }
                val rules = print("/ip/firewall/filter")
                    .filter { it["comment"] == "remote via VPS" }
                if (rules.isEmpty()) {
                    parts += "Aturan firewall \"remote via VPS\" sudah tidak ada."
                } else {
                    for (row in rules) {
                        row[".id"]?.let { CrudRepo.remove(client, "/ip/firewall/filter", it) }
                    }
                    val left = print("/ip/firewall/filter")
                        .any { it["comment"] == "remote via VPS" }
                    if (left) {
                        throw ApiException(
                            "Aturan firewall \"remote via VPS\" masih ada di router " +
                                "\"${profile.name}\" sesudah dihapus — periksa di " +
                                "WinBox → IP → Firewall → Filter Rules."
                        )
                    }
                    parts += "Aturan firewall \"remote via VPS\" dihapus " +
                        "(${rules.size} aturan)."
                }
                parts.joinToString(" ")
            }
        } finally {
            manager.close()
        }
    }

    // ---------- internal ----------

    private fun validateHost(host: String): String {
        val clean = host.trim()
        if (clean.isEmpty() || !HOST_PATTERN.matches(clean)) {
            throw ApiException(
                "Alamat VPS tidak valid — isi IP publik atau nama host VPS saja " +
                    "(tanpa spasi dan tanpa awalan http)."
            )
        }
        return clean
    }

    /**
     * Sambung + login SSH ke VPS dengan TOFU sidik jari, pola yang sama
     * seperti SshTunnel: sidik jari berubah = ditolak sebelum password
     * dikirim; sidik jari baru hanya dikembalikan sesudah auth berhasil.
     */
    private fun connect(
        host: String,
        port: Int,
        username: String,
        password: String,
        expectedFingerprint: String?
    ): Pair<SSHClient, String?> {
        val ssh = SSHClient()
        ssh.connectTimeout = 12_000
        ssh.timeout = 30_000
        var learned: String? = null
        var mismatchMessage: String? = null
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val fp = SecurityUtils.getFingerprint(key)
                return when {
                    expectedFingerprint == null -> {
                        learned = fp
                        true
                    }
                    fp.equals(expectedFingerprint, ignoreCase = true) -> true
                    else -> {
                        mismatchMessage =
                            "Sidik jari SSH VPS BERUBAH (tersimpan: $expectedFingerprint, sekarang: $fp). " +
                                "Sambungan ditolak demi keamanan — bila VPS memang diganti atau " +
                                "diinstal ulang, hapus sidik jari di profil router Remote (tombol Ubah)."
                        false
                    }
                }
            }

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                emptyList()
        })
        try {
            ssh.connect(host, port)
        } catch (e: Exception) {
            try { ssh.disconnect() } catch (_: Exception) {}
            mismatchMessage?.let { throw ApiException(it) }
            throw ApiException(
                "Tidak bisa menyambung SSH ke VPS $host:$port — periksa alamat VPS, " +
                    "port SSH, dan jaringan HP."
            )
        }
        try {
            ssh.authPassword(username.trim(), password)
        } catch (e: UserAuthException) {
            try { ssh.disconnect() } catch (_: Exception) {}
            throw ApiException("Login SSH ke VPS gagal — periksa user dan password SSH.")
        } catch (e: Exception) {
            try { ssh.disconnect() } catch (_: Exception) {}
            throw ApiException("Login SSH ke VPS gagal — periksa user dan password SSH.")
        }
        // Auth selesai: pemasangan bisa lama (apt), jadi tanpa batas baca;
        // tiap perintah exec tetap punya batas join sendiri.
        ssh.timeout = 0
        return ssh to learned
    }

    private fun uploadScript(ssh: SSHClient, scriptBytes: ByteArray, remotePath: String) {
        try {
            ssh.newSFTPClient().use { sftp ->
                val remote = sftp.open(
                    remotePath,
                    EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
                )
                try {
                    var offset = 0L
                    while (offset < scriptBytes.size) {
                        val chunk = minOf(32 * 1024, scriptBytes.size - offset.toInt())
                        remote.write(offset, scriptBytes, offset.toInt(), chunk)
                        offset += chunk
                    }
                } finally {
                    remote.close()
                }
            }
        } catch (e: Exception) {
            throw ApiException(
                "Gagal mengunggah script ke VPS — pastikan user SSH " +
                    "boleh menulis /tmp dan service SFTP aktif di VPS."
            )
        }
    }

    private class ExecResult(val output: String, val exitStatus: Int?)

    /** Jalankan perintah, kumpulkan seluruh output (perintah singkat). */
    private fun exec(ssh: SSHClient, command: String, timeoutSeconds: Long): ExecResult {
        val lines = mutableListOf<String>()
        val result = execStreaming(ssh, command, timeoutSeconds / 60 + 1) { lines.add(it) }
        return ExecResult(lines.joinToString("\n"), result.exitStatus)
    }

    /** Jalankan perintah, alirkan output baris demi baris ke [onLine]. */
    private fun execStreaming(
        ssh: SSHClient,
        command: String,
        timeoutMinutes: Long,
        onLine: (String) -> Unit
    ): ExecResult {
        val session = try {
            ssh.startSession()
        } catch (e: Exception) {
            throw ApiException(
                "Sesi SSH ke VPS tidak bisa dibuka — periksa konfigurasi SSH di VPS."
            )
        }
        try {
            val cmd = session.exec(command)
            // Baca output di thread terpisah supaya batas waktu join tetap
            // berlaku walau perintah di VPS menggantung tanpa output.
            val readerThread = Thread {
                try {
                    val reader = cmd.inputStream.bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        onLine(line)
                    }
                } catch (_: Exception) {
                    // Sesi ditutup (selesai / batas waktu) — selesai membaca.
                }
            }
            readerThread.isDaemon = true
            readerThread.name = "mikroku-vps-exec"
            readerThread.start()
            cmd.join(timeoutMinutes, TimeUnit.MINUTES)
            readerThread.join(5_000)
            if (cmd.exitStatus == null) {
                throw ApiException(
                    "Perintah di VPS tidak selesai dalam batas waktu — periksa keadaan " +
                        "VPS, lalu coba lagi. Menjalankan ulang aman."
                )
            }
            return ExecResult("", cmd.exitStatus)
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(
                "Perintah di VPS terputus di tengah jalan — periksa jaringan HP " +
                    "dan keadaan VPS, lalu coba lagi. Menjalankan ulang aman."
            )
        } finally {
            try { session.close() } catch (_: Exception) {}
        }
    }

    /** Baca + parse file kredensial di VPS; null bila tidak terbaca. */
    private fun readCredentials(ssh: SSHClient): VpsCredentials? {
        val out = try {
            exec(ssh, "cat $CRED_REMOTE_PATH 2>/dev/null", 30).output
        } catch (e: Exception) {
            return null
        }
        val map = mutableMapOf<String, String>()
        out.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        val psk = map["IPSEC_PSK"]?.takeIf { it.isNotEmpty() } ?: return null
        val vpnPassword = map["VPN_PASSWORD"]?.takeIf { it.isNotEmpty() } ?: return null
        return VpsCredentials(
            ipsecPsk = psk,
            vpnUser = map["VPN_USER"]?.takeIf { it.isNotEmpty() } ?: "mikrotik",
            vpnPassword = vpnPassword,
            vpsIp = map["VPS_IP"] ?: "",
            routerTunnelIp = map["MIKROTIK_TUNNEL_IP"] ?: ROUTER_TUNNEL_IP
        )
    }
}
