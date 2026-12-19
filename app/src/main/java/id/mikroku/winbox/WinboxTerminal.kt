package id.mikroku.winbox

import id.mikroku.api.ApiException
import java.io.Closeable

/**
 * Pembangun pesan sesi Terminal WinBox (handler mepty [76]).
 *
 * Bentuk pesan mengikuti dokumentasi protokol terminal WinBox:
 * meptyLogin (SYS_CMD 0x0A0065) membuka sesi PTY vt102, meptyData
 * (0x0A0067) menukar data. key_3 adalah penghitung byte: pada pesan
 * berisi key_2 nilainya total byte yang sudah dikirim klien sebelum
 * pesan ini; pada pesan tanpa key_2 nilainya total byte output yang
 * sudah diterima klien (ACK flow-control — router menahan output
 * sesudah ±8 KB sampai ACK datang).
 */
object MeptyProtocol {

    const val HANDLER = 76
    const val CMD_LOGIN = 0x0A0065
    const val CMD_DATA = 0x0A0067

    // Kunci user (namespace 0x00)
    const val KEY_PASSWORD = 0x000001
    const val KEY_DATA = 0x000002
    const val KEY_COUNTER = 0x000003
    const val KEY_COLS = 0x000005
    const val KEY_ROWS = 0x000006
    const val KEY_TERM_TYPE = 0x000007
    const val KEY_CONN_TYPE = 0x000008
    const val KEY_INNER = 0x00000B

    /** SESSION_ID sesi terminal (namespace 0xFE, kunci 1). */
    const val SESSION_ID = 0xFE0001

    fun buildLogin(sourceId: Int, reqId: Int, password: String, cols: Int, rows: Int): ByteArray =
        M2Codec.encU32Array(M2Codec.SYS_TO, listOf(HANDLER)) +
            M2Codec.encU32Array(M2Codec.SYS_FROM, listOf(0, sourceId)) +
            M2Codec.encBool(M2Codec.SYS_REPLYEXP, true) +
            M2Codec.encU32(KEY_COLS, cols.toLong()) +
            M2Codec.encU32(KEY_ROWS, rows.toLong()) +
            M2Codec.encU8(KEY_CONN_TYPE, 0) +
            M2Codec.encU8(M2Codec.SYS_REQID, reqId) +
            M2Codec.encU32(M2Codec.SYS_CMD, CMD_LOGIN.toLong()) +
            M2Codec.encEmbeddedMsg(KEY_INNER, M2Codec.encU8(KEY_PASSWORD, 0)) +
            M2Codec.encStr(KEY_TERM_TYPE, "vt102") +
            M2Codec.encStr(KEY_PASSWORD, password)

    /** [data] null = sinyal siap / ACK flow-control (tanpa key_2). */
    fun buildData(sourceId: Int, sessionId: Int, counter: Long, data: ByteArray?): ByteArray {
        var body = M2Codec.encU32Array(M2Codec.SYS_TO, listOf(HANDLER)) +
            M2Codec.encU32Array(M2Codec.SYS_FROM, listOf(0, sourceId)) +
            M2Codec.encU32(KEY_COUNTER, counter) +
            M2Codec.encU8(SESSION_ID, sessionId) +
            M2Codec.encU32(M2Codec.SYS_CMD, CMD_DATA.toLong())
        if (data != null) body += M2Codec.encRaw(KEY_DATA, data)
        return body
    }

    /**
     * Perubahan ukuran terminal. Bentuk ini tidak terdokumentasi di
     * referensi protokol: dikirim sebagai meptyData tanpa key_2
     * (setara ACK) ditambah key_5/key_6 seperti pada meptyLogin.
     * Handler yang tidak mengenalnya mengabaikan field tambahan.
     */
    fun buildResize(sourceId: Int, sessionId: Int, recvCounter: Long, cols: Int, rows: Int): ByteArray =
        buildData(sourceId, sessionId, recvCounter, null) +
            M2Codec.encU32(KEY_COLS, cols.toLong()) +
            M2Codec.encU32(KEY_ROWS, rows.toLong())
}

/**
 * Satu sesi Terminal WinBox di atas koneksi WinBox tersendiri.
 *
 * Koneksi terpisah dari sesi data dashboard/menu: output terminal
 * datang asinkron dan tidak boleh bercampur antrian balasan query M2,
 * dan menutup terminal tidak mengganggu sesi data. Semua operasi
 * memblokir; panggil dari Dispatchers.IO. Isi terminal tidak pernah
 * dicatat ke log.
 */
class WinboxTerminal(
    private val client: WinboxClient,
    private val password: String
) : Closeable {

    private var sessionId: Int = -1
    private var sentCounter: Long = 0
    private var recvCounter: Long = 0
    private val earlyOutput = ArrayDeque<ByteArray>()

    val isOpen: Boolean get() = sessionId >= 0

    /**
     * Buka sesi PTY [cols]×[rows] lalu kirim sinyal siap.
     * Melempar ApiException berpesan jujur bila router menolak/tidak
     * membuka sesi (mis. policy user tidak mengizinkan terminal).
     */
    fun open(cols: Int, rows: Int) {
        val rid = client.nextReqId()
        client.sendM2(
            MeptyProtocol.buildLogin(client.sourceIdValue, rid, password, cols, rows)
        )
        val deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val messages = client.pollM2(500)
            for (row in messages) {
                val from = row.longs(M2Codec.SYS_FROM)
                val sid = row.int(MeptyProtocol.SESSION_ID)
                if (sid != null && from != null && MeptyProtocol.HANDLER.toLong() in from) {
                    sessionId = sid
                    row.bytes(MeptyProtocol.KEY_DATA)?.let { collect(it) }
                    sendAck()
                    return
                }
                // Penolakan eksplisit dari handler mepty sebelum sesi ada.
                if (from != null && MeptyProtocol.HANDLER.toLong() in from &&
                    row.int(M2Codec.SYS_STATUS) == 2
                ) {
                    val errstr = row.str(M2Codec.SYS_ERRSTR)
                    throw ApiException(
                        "Router menolak membuka Terminal WinBox" +
                            (if (!errstr.isNullOrBlank()) ": $errstr" else "") +
                            " — periksa policy user ini (terminal butuh akses WinBox penuh)."
                    )
                }
                row.bytes(MeptyProtocol.KEY_DATA)?.let { collect(it) }
            }
        }
        throw ApiException(
            "Router tidak membuka sesi Terminal WinBox — periksa policy user ini " +
                "(terminal butuh akses WinBox penuh), lalu coba lagi."
        )
    }

    private fun collect(data: ByteArray) {
        if (data.isEmpty()) return
        recvCounter += data.size
        earlyOutput.addLast(data)
    }

    /**
     * Baca output terminal yang tiba dalam [timeoutMs]. Mengembalikan
     * byte output (boleh kosong bila belum ada) dan mengirim ACK
     * flow-control sesudahnya agar router terus mengirim.
     * Melempar ApiException bila koneksi putus di tengah sesi.
     */
    fun readOutput(timeoutMs: Long): ByteArray {
        checkOpen()
        if (earlyOutput.isNotEmpty()) {
            val out = earlyOutput.fold(ByteArray(0)) { acc, b -> acc + b }
            earlyOutput.clear()
            sendAck()
            return out
        }
        val messages = client.pollM2(timeoutMs)
        var out = ByteArray(0)
        for (row in messages) {
            val data = row.bytes(MeptyProtocol.KEY_DATA) ?: continue
            if (data.isEmpty()) continue
            recvCounter += data.size
            out += data
        }
        if (out.isNotEmpty()) sendAck()
        return out
    }

    /** Kirim input pengguna (ketikan/tombol khusus) ke PTY. */
    fun sendInput(data: ByteArray) {
        checkOpen()
        if (data.isEmpty()) return
        var offset = 0
        while (offset < data.size) {
            val chunk = data.copyOfRange(offset, minOf(offset + MAX_INPUT_CHUNK, data.size))
            client.sendM2(
                MeptyProtocol.buildData(
                    client.sourceIdValue, sessionId, sentCounter, chunk
                )
            )
            sentCounter += chunk.size
            offset += chunk.size
        }
    }

    /** Beri tahu router ukuran terminal berubah (upaya terbaik). */
    fun resize(cols: Int, rows: Int) {
        if (!isOpen) return
        try {
            client.sendM2(
                MeptyProtocol.buildResize(
                    client.sourceIdValue, sessionId, recvCounter, cols, rows
                )
            )
        } catch (_: Exception) {
            // Resize gagal tidak boleh menjatuhkan sesi; pembacaan
            // berikutnya yang akan melaporkan koneksi putus bila mati.
        }
    }

    private fun sendAck() {
        client.sendM2(
            MeptyProtocol.buildData(client.sourceIdValue, sessionId, recvCounter, null)
        )
    }

    private fun checkOpen() {
        if (!isOpen) throw ApiException("Sesi Terminal WinBox belum terbuka")
    }

    override fun close() {
        sessionId = -1
        client.close()
    }

    companion object {
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val MAX_INPUT_CHUNK = 1024
    }
}
