package id.mikroku.data

import id.mikroku.api.ApiException
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.connection.channel.direct.Parameters
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.PublicKey
import java.security.Security

/**
 * Terowongan SSH ke VPS untuk akses router jarak jauh (remote).
 *
 * MikroKu menyambung SSH ke VPS milik pengguna, lalu membuka local port
 * forward 127.0.0.1:<port acak> -> host:port router sebagaimana terlihat
 * DARI VPS (mis. IP tunnel router 10.10.10.2:8291). Klien WinBox/API
 * kemudian menyambung ke 127.0.0.1 itu, persis seperti perintah manual
 * `ssh -L 8291:10.10.10.2:8291 root@vps` di Termux — bedanya terowongan
 * hidup di dalam aplikasi, tanpa Termux/VPN terpisah.
 *
 * Kunci host VPS diverifikasi TOFU seperti SFTP router: koneksi pertama
 * mencatat sidik jarinya ke profil; koneksi berikutnya DITOLAK bila
 * sidik jari berubah — password SSH tidak pernah dikirim ke server
 * yang tidak dikenal.
 */
class SshTunnelHandle internal constructor(
    /** Port lokal di HP yang diteruskan ke router lewat VPS. */
    val localPort: Int,
    /** Sidik jari VPS yang baru dipelajari (null bila sudah tersimpan). */
    val learnedFingerprint: String?,
    private val ssh: SSHClient,
    private val serverSocket: ServerSocket
) : AutoCloseable {
    override fun close() {
        try { serverSocket.close() } catch (_: Exception) {}
        try { ssh.disconnect() } catch (_: Exception) {}
    }
}

object SshTunnel {

    init {
        // Sama seperti SftpRepo: sshj di Android perlu BouncyCastle lengkap.
        try {
            if (Security.getProvider("BC")?.javaClass != BouncyCastleProvider::class.java) {
                Security.removeProvider("BC")
                Security.insertProviderAt(BouncyCastleProvider(), 1)
            }
        } catch (e: Exception) {
            // Abaikan — koneksi tetap dicoba dengan provider yang ada.
        }
    }

    /**
     * Buka terowongan ke [RouterProfile.host]:[remotePort] lewat VPS di
     * profil. Memblokir — panggil dari Dispatchers.IO.
     */
    fun open(
        profile: RouterProfile,
        remotePort: Int = profile.port
    ): SshTunnelHandle {
        val ssh = SSHClient()
        ssh.connectTimeout = 12_000
        // Batas baca 30 detik selama connect/auth saja (C5): bila VPS
        // menerima TCP lalu diam, auth tidak menggantung selamanya.
        // Sesudah auth berhasil, batas dikembalikan ke 0 (tanpa batas)
        // karena terowongan harus hidup selama sesi router.
        ssh.timeout = 30_000
        val expected = profile.sshTunnelFingerprint
        var learned: String? = null
        var mismatchMessage: String? = null
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val fp = SecurityUtils.getFingerprint(key)
                return when {
                    expected == null -> {
                        // Dicatat saja; pemanggil menyimpan sesudah auth
                        // berhasil (lewat handle), bukan di sini.
                        learned = fp
                        true
                    }
                    fp.equals(expected, ignoreCase = true) -> true
                    else -> {
                        mismatchMessage =
                            "Sidik jari SSH VPS BERUBAH (tersimpan: $expected, sekarang: $fp). " +
                                "Sambungan ditolak demi keamanan — bila VPS memang diganti atau " +
                                "diinstal ulang, hapus sidik jari di profil router (tombol Ubah)."
                        false
                    }
                }
            }

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                emptyList()
        })
        try {
            ssh.connect(profile.sshHost.trim(), profile.sshPort)
        } catch (e: Exception) {
            try { ssh.disconnect() } catch (_: Exception) {}
            mismatchMessage?.let { throw ApiException(it) }
            throw ApiException(
                "Tidak bisa menyambung SSH ke VPS ${profile.sshHost.trim()}:${profile.sshPort} — " +
                    "periksa alamat VPS, port SSH, dan jaringan HP."
            )
        }
        try {
            ssh.authPassword(profile.sshUsername.trim(), profile.sshPassword)
        } catch (e: UserAuthException) {
            try { ssh.disconnect() } catch (_: Exception) {}
            throw ApiException(
                "Login SSH ke VPS gagal — periksa user dan password SSH di profil router."
            )
        } catch (e: Exception) {
            try { ssh.disconnect() } catch (_: Exception) {}
            throw ApiException(
                "Login SSH ke VPS gagal — periksa user dan password SSH di profil router."
            )
        }
        // Auth selesai: tanpa batas baca lagi, dan keepalive 30 detik.
        // Keepalive disetel DI SINI karena objek koneksi sshj baru ada
        // sesudah connect() — v1.8.2 menyetelnya sebelum connect (nilai
        // null, NPE ditelan catch) sehingga keepalive tidak pernah aktif.
        ssh.timeout = 0
        try {
            ssh.connection.keepAlive.keepAliveInterval = 30
        } catch (e: Exception) {
            android.util.Log.w("MikroKu", "Keepalive SSH gagal disetel", e)
        }
        val serverSocket = ServerSocket()
        try {
            serverSocket.reuseAddress = true
            serverSocket.bind(InetSocketAddress("127.0.0.1", 0))
            val params = Parameters(
                "127.0.0.1", serverSocket.localPort, profile.host.trim(), remotePort
            )
            val forwarder = ssh.newLocalPortForwarder(params, serverSocket)
            val thread = Thread {
                try {
                    forwarder.listen()
                } catch (_: Exception) {
                    // Terowongan ditutup (close()) atau SSH putus — selesai.
                }
            }
            thread.isDaemon = true
            thread.name = "mikroku-ssh-tunnel"
            thread.start()
        } catch (e: Exception) {
            try { serverSocket.close() } catch (_: Exception) {}
            try { ssh.disconnect() } catch (_: Exception) {}
            throw ApiException(
                "Gagal membuka terowongan SSH ke router — pastikan VPS mengizinkan " +
                    "port forwarding (AllowTcpForwarding) dan router terjangkau dari VPS."
            )
        }
        return SshTunnelHandle(serverSocket.localPort, learned, ssh, serverSocket)
    }
}
