package id.mikroku.winbox

import id.mikroku.api.ApiException
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * Klien protokol WinBox (M2 / nv::message) untuk RouterOS v6 >= 6.43.
 *
 * Transport: TCP 8291, frame terenkripsi AES-128-CBC + HMAC-SHA1
 * (MAC-then-encrypt, padding nonstandar pad_byte), chunking 255 byte
 * (tag 0x06, lanjutan 0xff). Query berkorelasi SYS_REQID dengan antrian
 * pesan pending — beberapa frame bisa tiba dalam satu segmen TCP.
 *
 * Port dari probe Python MikroKu yang terbukti di hardware nyata.
 * Semua operasi memblokir; panggil dari Dispatchers.IO dalam synchronized
 * (pola yang sama dengan MikrotikClient).
 */
class WinboxClient private constructor(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream
) : Closeable {

    companion object {
        const val DEFAULT_PORT = 8291
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_BUF_BYTES = 4 * 1024 * 1024
        private const val MAX_PENDING = 256

        fun connect(host: String, port: Int): WinboxClient {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = READ_TIMEOUT_MS
            return WinboxClient(s, s.getInputStream(), s.getOutputStream())
        }

        /** Enkripsi satu pesan M2 menjadi wire bytes (chunked). */
        internal fun encryptFrame(keys: EcSrp5.StreamKeys, msg: ByteArray, iv: ByteArray): ByteArray {
            val h = EcSrp5.hmacSha1(keys.sendHmac, msg)
            val padByte = 0x0F - ((msg.size + h.size) % 0x10)
            val padded = msg + h + ByteArray(padByte + 1) { padByte.toByte() }
            val ct = EcSrp5.aesCbcEncrypt(keys.sendAes, iv, padded)
            val full = byteArrayOf((ct.size shr 8).toByte(), (ct.size and 0xFF).toByte()) + iv + ct
            val out = mutableListOf<Byte>()
            var remaining = full
            var index = 0x06
            while (true) {
                val frameLen = if (remaining.size >= 0xFF) 0xFF else remaining.size
                out.add(frameLen.toByte())
                out.add(index.toByte())
                if (remaining.size >= 0xFF) {
                    remaining.copyOfRange(0, 0xFF).forEach { out.add(it) }
                    remaining = remaining.copyOfRange(0xFF, remaining.size)
                } else {
                    remaining.forEach { out.add(it) }
                    break
                }
                index = 0xFF
            }
            return out.toByteArray()
        }

        /**
         * Ambil satu frame utuh dari buf -> (assembled, consumed) atau null.
         * Frame SELALU berakhir dengan chunk < 0xFF (boleh 0 byte), jadi
         * chunk terakhir 0xFF yang pas di ujung buffer berarti frame belum
         * utuh — tunggu data berikutnya, jangan anggap selesai.
         */
        internal fun tryExtractFrame(buf: ByteArray): Pair<ByteArray, Int>? {
            if (buf.size < 2) return null
            var pos = 0
            var assembled = ByteArray(0)
            while (pos < buf.size) {
                if (pos + 2 > buf.size) return null
                val chunkLen = buf[pos].toInt() and 0xFF
                pos += 2
                if (pos + chunkLen > buf.size) return null
                assembled += buf.copyOfRange(pos, pos + chunkLen)
                pos += chunkLen
                if (chunkLen < 0xFF) return assembled to pos
            }
            return null // buffer habis tepat setelah chunk 0xFF: frame belum utuh
        }

        /** Dekripsi frame terakit -> pesan M2, atau null bila tidak valid. */
        internal fun decryptAssembled(keys: EcSrp5.StreamKeys, assembledIn: ByteArray): ByteArray? {
            if (assembledIn.size < 2 + 16) return null
            val assembled = assembledIn.copyOfRange(2, assembledIn.size)
            val iv = assembled.copyOfRange(0, 16)
            val ct = assembled.copyOfRange(16, assembled.size)
            if (ct.isEmpty() || ct.size % 16 != 0) return null
            var dec = EcSrp5.aesCbcDecrypt(keys.recvAes, iv, ct)
            val last = dec[dec.size - 1].toInt() and 0xFF
            if (last != 0) {
                if (last < dec.size) dec = dec.copyOfRange(0, dec.size - last)
            }
            if (dec.isEmpty()) return null
            dec = dec.copyOfRange(0, dec.size - 1)
            if (dec.size < 20) return null
            val hmc = dec.copyOfRange(dec.size - 20, dec.size)
            val msg = dec.copyOfRange(0, dec.size - 20)
            val expect = EcSrp5.hmacSha1(keys.recvHmac, msg)
            if (!hmc.contentEquals(expect)) return null
            return msg
        }
    }

    private var keys: EcSrp5.StreamKeys? = null
    private var buf = ByteArray(0)
    private val pending = ArrayDeque<ByteArray>()
    private var reqid = 0
    private var sourceId = 8
    private val random = SecureRandom()

    /** Login EC-SRP5 + source-id adoption [13,4]. */
    fun login(username: String, password: String) {
        val k = EcSrp5.authenticate(input, output, username, password)
        keys = k
        // Adoption: kirim initial request, ambil source_id dari SYS_TO balasan.
        val body = M2Codec.encU32Array(M2Codec.SYS_TO, listOf(13, 4)) +
            M2Codec.encU32Array(M2Codec.SYS_FROM, listOf(0, sourceId)) +
            M2Codec.encBool(M2Codec.SYS_REPLYEXP, true) +
            M2Codec.encU8(M2Codec.SYS_REQID, 0) +
            M2Codec.encU8(M2Codec.SYS_CMD, 7)
        output.write(encryptFrame(k, "M2".toByteArray() + body, ByteArray(16).also { random.nextBytes(it) }))
        output.flush()
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            while (pending.isNotEmpty()) {
                val row = M2Row(M2Codec.parse(pending.removeFirst()))
                val to = row.longs(M2Codec.SYS_TO)
                if (to != null && to.size >= 2) {
                    sourceId = to[1].toInt()
                    return
                }
            }
            recvMessages((deadline - System.currentTimeMillis()).coerceAtLeast(100))
        }
        throw ApiException("Adoption WinBox [13,4] tidak dibalas router")
    }

    private fun nextReqid(): Int {
        reqid = (reqid + 1) and 0xFF
        return reqid
    }

    // ------------------------------------------------------------------
    // Akses M2 mentah untuk sesi Terminal (mepty). Terminal memakai
    // koneksi WinBox tersendiri, jadi antrian pending di sini hanya
    // berisi pesan terminal — tidak bercampur balasan query data.
    // ------------------------------------------------------------------

    /** source_id hasil adoption [13,4] — pengirim semua pesan M2. */
    val sourceIdValue: Int get() = sourceId

    fun nextReqId(): Int = nextReqid()

    /** Kirim satu pesan M2 utuh (tanpa menunggu balasan). */
    fun sendM2(body: ByteArray) {
        val k = keys ?: throw ApiException("Sesi WinBox belum login")
        output.write(encryptFrame(k, "M2".toByteArray(Charsets.US_ASCII) + body, ByteArray(16).also { random.nextBytes(it) }))
        output.flush()
    }

    /**
     * Ambil pesan M2 yang sudah tiba; menunggu paling lama [timeoutMs]
     * untuk data baru. Daftar kosong berarti belum ada pesan.
     * Melempar ApiException bila koneksi ditutup router.
     */
    fun pollM2(timeoutMs: Long): List<M2Row> {
        if (pending.isEmpty()) recvMessages(timeoutMs)
        val out = ArrayList<M2Row>(pending.size)
        while (pending.isNotEmpty()) out.add(M2Row(M2Codec.parse(pending.removeFirst())))
        return out
    }

    /** Baca socket sekali; ekstrak semua frame utuh ke antrian pending. */
    private fun recvMessages(timeoutMs: Long) {
        val k = keys ?: return
        socket.soTimeout = timeoutMs.coerceIn(50, 15_000).toInt()
        try {
            val chunk = ByteArray(65536)
            val n = input.read(chunk)
            if (n > 0) {
                buf += chunk.copyOf(n)
                if (buf.size > MAX_BUF_BYTES) {
                    // Router mengirim data yang tidak pernah menjadi frame utuh:
                    // putus sesi agar penyembuh sesi menyambung ulang dari awal.
                    throw ApiException("Data WinBox tidak wajar (buffer melampaui batas) — sesi diputus")
                }
                while (true) {
                    val got = tryExtractFrame(buf) ?: break
                    val (assembled, consumed) = got
                    buf = buf.copyOfRange(consumed, buf.size)
                    val msg = decryptAssembled(k, assembled)
                    if (msg != null) {
                        pending.addLast(msg)
                        while (pending.size > MAX_PENDING) pending.removeFirst()
                    }
                }
            } else if (n < 0) {
                throw ApiException("Koneksi WinBox ditutup router")
            }
        } catch (e: SocketTimeoutException) {
            // tidak ada data dalam jendela ini — normal saat menunggu
        }
    }

    /**
     * Kirim query M2 dan tunggu balasan ber-REQID cocok.
     * Melempar ApiException bila timeout atau router membalas error.
     */
    fun query(pid: Int, handler: Int, cmd: Int, extra: ByteArray = ByteArray(0), timeoutMs: Long = 10_000): M2Row {
        val k = keys ?: throw ApiException("Sesi WinBox belum login")
        val rid = nextReqid()
        val body = M2Codec.encU32Array(M2Codec.SYS_TO, listOf(pid, handler)) +
            M2Codec.encU32Array(M2Codec.SYS_FROM, listOf(0, sourceId)) +
            M2Codec.encBool(M2Codec.SYS_REPLYEXP, true) +
            M2Codec.encU8(M2Codec.SYS_REQID, rid) +
            M2Codec.encU32(M2Codec.SYS_CMD, cmd.toLong()) +
            extra
        output.write(encryptFrame(k, "M2".toByteArray() + body, ByteArray(16).also { random.nextBytes(it) }))
        output.flush()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val iter = pending.iterator()
            while (iter.hasNext()) {
                val msg = iter.next()
                val row = M2Row(M2Codec.parse(msg))
                if (row.int(M2Codec.SYS_REQID) == rid) {
                    iter.remove()
                    checkError(row)
                    return row
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                throw ApiException("Timeout menunggu balasan WinBox [$pid,$handler]")
            }
            recvMessages((deadline - System.currentTimeMillis()).coerceAtLeast(100))
        }
    }

    private fun checkError(row: M2Row) {
        if (row.int(M2Codec.SYS_STATUS) == 2) {
            val errno = row.long(M2Codec.SYS_ERRNO)
            val errstr = row.str(M2Codec.SYS_ERRSTR)
            throw ApiException(
                "Router menolak query WinBox (errno=${errno?.let { "0x" + it.toString(16) } ?: "?"})" +
                    (if (!errstr.isNullOrBlank()) ": $errstr" else "")
            )
        }
    }

    /** GET_ONE untuk handler singleton (mis. [24,2] resource). */
    fun get(pid: Int, handler: Int): M2Row = query(pid, handler, M2Codec.CMD_GET)

    // ------------------------------------------------------------------
    // Perintah tulis (v1.7.0). Ack sukses berbentuk SYS-only telanjang
    // dan TIDAK membuktikan apa-apa (field salah tcode diabaikan
    // diam-diam) — pemanggil WAJIB read-back (lihat WinboxWrite).
    // ------------------------------------------------------------------

    /** SETOBJ: ubah field satu baris (merge — hanya field yang dikirim). */
    fun setObj(pid: Int, handler: Int, rowId: Long, fields: ByteArray): M2Row =
        query(pid, handler, M2Codec.CMD_SETOBJ, M2Codec.encU32(M2Codec.STD_ID, rowId) + fields)

    /**
     * ADDOBJ: tambah baris; balasan membawa 0xfe0001 = row-id baru.
     * Jangan pernah kirim owner token 0xff001e (v7-only, efemeral).
     */
    fun addObj(pid: Int, handler: Int, fields: ByteArray): Long {
        val row = query(pid, handler, M2Codec.CMD_ADDOBJ, fields)
        return row.long(M2Codec.STD_ID)
            ?: throw ApiException("ADDOBJ WinBox tidak mengembalikan row-id baru")
    }

    /** REMOVEOBJ: hapus baris berdasarkan row-id. */
    fun removeObj(pid: Int, handler: Int, rowId: Long): M2Row =
        query(pid, handler, M2Codec.CMD_REMOVEOBJ, M2Codec.encU32(M2Codec.STD_ID, rowId))

    /** CMD_SET: tulis atribut handler singleton (mis. identity [24,1]). */
    fun setSingleton(pid: Int, handler: Int, fields: ByteArray): M2Row =
        query(pid, handler, M2Codec.CMD_SET, fields)

    /** GETCOUNT; null bila handler tidak menjawab hitungan. */
    fun getCount(pid: Int, handler: Int): Long? {
        val row = query(pid, handler, M2Codec.CMD_GETCOUNT, timeoutMs = 5_000)
        return row.long(0xFE0014) ?: row.long(0xFE0019)
    }

    /**
     * GETALL + ikuti token paginasi 0xfe0003.
     * [filter] mengisi STD_FILTER (mis. 7 = grup status berisi counter).
     */
    fun getAll(pid: Int, handler: Int, filter: Int? = null, maxPages: Int = 10): List<M2Row> {
        val rows = mutableListOf<M2Row>()
        var extra = if (filter != null) M2Codec.encU32(M2Codec.STD_FILTER, filter.toLong()) else ByteArray(0)
        repeat(maxPages) {
            val reply = query(pid, handler, M2Codec.CMD_GETALL, extra)
            rows.addAll(reply.rows(M2Codec.STD_OBJS))
            val token = reply.long(M2Codec.STD_GETALLID) ?: return rows
            extra = (if (filter != null) M2Codec.encU32(M2Codec.STD_FILTER, filter.toLong()) else ByteArray(0)) +
                M2Codec.encU32(M2Codec.STD_GETALLID, token)
        }
        return rows
    }

    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }
}
