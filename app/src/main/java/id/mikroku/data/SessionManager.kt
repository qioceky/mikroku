package id.mikroku.data

import id.mikroku.api.ApiException
import id.mikroku.api.MikrotikClient
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Memegang satu sesi API ke router dan menyembuhkannya sendiri.
 *
 * Koneksi API bisa putus kapan saja (router reboot, WiFi terputus sesaat,
 * service API di router restart). Bila sebuah perintah gagal karena
 * koneksi mati (IOException: broken pipe, connection reset, EOF, timeout),
 * sesi lama dibuang, dibuat sesi baru (konek + login ulang), lalu perintah
 * diulang sekali. Bila pengulangan juga gagal, sesi ditandai kosong agar
 * polling berikutnya mencoba menyambung dari awal — jadi layar monitoring
 * pulih sendiri tanpa pengguna keluar-masuk.
 *
 * ApiTrapException TIDAK memicu sambung ulang: itu penolakan sah dari
 * router dan koneksinya masih sehat. ApiException dari lapisan protokol
 * (aliran balasan desinkron, word tidak wajar, koneksi ditutup di tengah
 * balasan) MEMBUANG sesi — tanpa itu, satu desinkron membuat semua
 * perintah berikutnya gagal sampai pengguna keluar layar.
 */
class SessionManager(
    private val profile: RouterProfile,
    private val onFingerprintLearned: (String) -> Unit = {},
    private val onSshFingerprintLearned: (String) -> Unit = {},
    private val onSshTunnelFingerprintLearned: (String) -> Unit = {}
) : AutoCloseable {

    private val mutex = Mutex()
    private var session: RouterSession? = null
    private var learnedFingerprint: String? = profile.certFingerprint
    private var learnedSshFingerprint: String? = profile.sshFingerprint
    private var learnedSshTunnelFingerprint: String? = profile.sshTunnelFingerprint

    /** True bila profil ini memakai backend WinBox (8291). */
    val isWinbox: Boolean get() = profile.connMethod == ConnMethod.WINBOX

    /** Pastikan sesi tersambung (dipakai layar detail saat dibuka). */
    suspend fun warmUp() {
        ensure()
    }

    /** Klien API aktif; menyambung dulu bila belum ada sesi. */
    suspend fun client(): MikrotikClient =
        ensure().client ?: throw ApiException(WINBOX_UNSUPPORTED)

    /** Klien WinBox aktif; menyambung dulu bila belum ada sesi. */
    suspend fun winboxClient(): WinboxClient =
        ensure().winbox ?: throw ApiException("Profil ini tidak memakai metode WinBox")

    /**
     * Buka sesi Terminal WinBox (koneksi tersendiri, lihat
     * MonitorRepo.openTerminalSession). Sidik jari VPS yang dipelajari
     * dicatat seperti sesi data. Pemanggil wajib menutup sesinya.
     */
    suspend fun openTerminal(cols: Int, rows: Int): MonitorRepo.TerminalSession {
        var effective = profile
        val tfp = learnedSshTunnelFingerprint
        if (tfp != null && effective.sshTunnelFingerprint == null)
            effective = effective.copy(sshTunnelFingerprint = tfp)
        val s = MonitorRepo.openTerminalSession(effective, cols, rows)
        val newTunnelFp = s.sshTunnelFingerprint
        if (newTunnelFp != null && learnedSshTunnelFingerprint == null) {
            learnedSshTunnelFingerprint = newTunnelFp
            onSshTunnelFingerprintLearned(newTunnelFp)
        }
        return s
    }

    /** Profil koneksi — dipakai transfer file SFTP (kredensial yang sama). */
    fun connectionProfile(): RouterProfile = profile

    /**
     * Profil untuk SFTP: sidik jari SSH (router + VPS tunnel) yang
     * dipelajari sesi ini ikut serta agar transfer berikutnya langsung
     * menegakkannya.
     */
    fun sftpProfile(): RouterProfile {
        var p = profile
        val fp = learnedSshFingerprint
        if (fp != null && fp != p.sshFingerprint) p = p.copy(sshFingerprint = fp)
        val tfp = learnedSshTunnelFingerprint
        if (tfp != null && tfp != p.sshTunnelFingerprint) p = p.copy(sshTunnelFingerprint = tfp)
        return p
    }

    /** Catat sidik jari SSH router yang dipelajari dari transfer pertama. */
    fun learnSshFingerprint(fp: String) {
        if (learnedSshFingerprint == null) {
            learnedSshFingerprint = fp
            onSshFingerprintLearned(fp)
        }
    }

    /** Catat sidik jari VPS yang dipelajari dari terowongan pertama. */
    fun learnSshTunnelFingerprint(fp: String) {
        if (learnedSshTunnelFingerprint == null) {
            learnedSshTunnelFingerprint = fp
            onSshTunnelFingerprintLearned(fp)
        }
    }

    /**
     * Jalankan [block] dengan klien API aktif. Pada kegagalan koneksi,
     * sambung ulang dan ulangi [block] satu kali.
     *
     * Pada profil WinBox, jalur API tidak tersedia: lempar pesan jujur
     * agar layar yang belum terpetakan ke M2 menampilkan keterangan yang
     * benar, bukan data kosong.
     */
    suspend fun <T> run(block: suspend (MikrotikClient) -> T): T {
        if (isWinbox) throw ApiException(WINBOX_UNSUPPORTED)
        val first = ensure()
        return try {
            block(first.client!!)
        } catch (e: IOException) {
            retryOnce(block)
        } catch (e: ApiException) {
            retryOnce(block)
        }
    }

    private suspend fun <T> retryOnce(block: suspend (MikrotikClient) -> T): T {
        val second = reconnect()
        return try {
            block(second.client!!)
        } catch (e2: Exception) {
            if (e2 is IOException || e2 is ApiException) invalidate()
            throw e2
        }
    }

    /** Padanan [run] untuk backend WinBox (semantik retry yang sama). */
    suspend fun <T> runWinbox(block: suspend (WinboxClient) -> T): T {
        val first = ensure()
        return try {
            block(first.winbox ?: throw ApiException("Profil ini tidak memakai metode WinBox"))
        } catch (e: IOException) {
            retryWinboxOnce(block)
        } catch (e: ApiException) {
            // Penolakan sah dari router (errno) bukan kegagalan koneksi:
            // sesi masih sehat, jangan sambung ulang + login SRP lagi.
            if (e.message?.contains("Router menolak query WinBox") == true) throw e
            retryWinboxOnce(block)
        }
    }

    private suspend fun <T> retryWinboxOnce(block: suspend (WinboxClient) -> T): T {
        val second = reconnect()
        return try {
            block(second.winbox ?: throw ApiException("Profil ini tidak memakai metode WinBox"))
        } catch (e2: Exception) {
            if (e2 is IOException || e2 is ApiException) invalidate()
            throw e2
        }
    }

    // ------------------------------------------------------------------
    // Dataset yang tersedia di kedua backend (API + WinBox)
    // ------------------------------------------------------------------

    suspend fun fetchDashboard(): DashboardData =
        if (isWinbox) runWinbox { WinboxRepos.fetchDashboard(it) }
        else run { MonitorRepo.fetchDashboard(it) }

    suspend fun fetchInterfaces(): List<InterfaceData> =
        if (isWinbox) runWinbox { WinboxRepos.fetchInterfaces(it) }
        else run { MonitorRepo.fetchInterfaces(it) }

    /**
     * Jalankan [block] SATU kali tanpa pengulangan otomatis, pada backend
     * WinBox. Padanan [runNoRetry] untuk tulis: bila koneksi putus di
     * tengah aksi, hasilnya ambigu — mengulang bisa menggandakan data.
     * Penolakan sah router (errno) BUKAN kegagalan koneksi: sesi tidak
     * dibuang, exception diteruskan apa adanya.
     */
    suspend fun <T> runWinboxNoRetry(block: suspend (WinboxClient) -> T): T {
        val s = ensure()
        return try {
            block(s.winbox ?: throw ApiException("Profil ini tidak memakai metode WinBox"))
        } catch (e: IOException) {
            invalidate()
            throw e
        }
    }

    /**
     * Jalankan aksi tulis pada backend yang aktif: [api] untuk profil
     * API/API-SSL, [winbox] untuk profil WinBox. Bila [winbox] null pada
     * profil WinBox, lempar pesan jujur (WINBOX_UNSUPPORTED) agar layar
     * yang belum terpetakan tulisnya menampilkan keterangan yang benar.
     */
    suspend fun runWrite(
        api: suspend (MikrotikClient) -> Unit,
        winbox: (suspend (WinboxClient) -> Unit)? = null
    ) {
        if (isWinbox) {
            if (winbox != null) runWinboxNoRetry(winbox)
            else throw ApiException(WINBOX_UNSUPPORTED)
        } else {
            runNoRetry(api)
        }
    }

    /**
     * Jalankan [block] SATU kali tanpa pengulangan otomatis.
     * Untuk aksi tulis (tambah/ubah/hapus): bila koneksi putus di tengah
     * aksi, hasilnya ambigu — mengulang bisa menggandakan data. Sesi yang
     * mati tetap dibuang agar panggilan berikutnya menyambung ulang.
     */
    suspend fun <T> runNoRetry(block: suspend (MikrotikClient) -> T): T {
        if (isWinbox) throw ApiException(WINBOX_UNSUPPORTED)
        val s = ensure()
        return try {
            block(s.client!!)
        } catch (e: IOException) {
            invalidate()
            throw e
        } catch (e: ApiException) {
            invalidate()
            throw e
        }
    }

    private suspend fun ensure(): RouterSession = mutex.withLock {
        session ?: openLocked()
    }

    private suspend fun reconnect(): RouterSession = mutex.withLock {
        closeLocked()
        openLocked()
    }

    private suspend fun invalidate() = mutex.withLock {
        closeLocked()
    }

    private fun closeLocked() {
        session?.let { try { it.close() } catch (_: Exception) {} }
        session = null
    }

    private suspend fun openLocked(): RouterSession {
        // Pakai sidik jari yang dipelajari sesi sebelumnya agar pemeriksaan
        // TOFU pada sambung ulang tetap menegakkan sidik jari yang sama.
        var effective = profile
        val fp = learnedFingerprint
        if (fp != null && effective.certFingerprint == null)
            effective = effective.copy(certFingerprint = fp)
        val tfp = learnedSshTunnelFingerprint
        if (tfp != null && effective.sshTunnelFingerprint == null)
            effective = effective.copy(sshTunnelFingerprint = tfp)
        val s = MonitorRepo.openSession(effective)
        val newFp = s.certFingerprint
        if (newFp != null && learnedFingerprint == null) {
            learnedFingerprint = newFp
            onFingerprintLearned(newFp)
        }
        val newTunnelFp = s.sshTunnelFingerprint
        if (newTunnelFp != null && learnedSshTunnelFingerprint == null) {
            learnedSshTunnelFingerprint = newTunnelFp
            onSshTunnelFingerprintLearned(newTunnelFp)
        }
        session = s
        return s
    }

    override fun close() {
        session?.let { try { it.close() } catch (_: Exception) {} }
        session = null
    }

    companion object {
        const val WINBOX_UNSUPPORTED =
            "Layar ini belum tersedia lewat WinBox — gunakan metode API/API-SSL untuk fitur ini."
    }
}
