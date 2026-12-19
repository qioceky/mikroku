package id.mikroku.winbox

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Codec pesan M2 (nv::message) protokol WinBox: TLV 3-namespace.
 *
 * Kunci penuh = (ns << 16) | (mid << 8) | low. Satu kunci yang sama bisa
 * muncul dua kali dengan tcode berbeda (typed-identity, mis. 0x01001e
 * sebagai u8 dan string) — karena itu entri disimpan sebagai daftar dan
 * getter M2Row mencocokkan kunci + kategori tipe nilai.
 *
 * Nilai: Boolean (0x00/0x01), Long (0x09 u8, 0x08 u32, 0x10 u64),
 * String (0x21/0x20), ByteArray (0x31/0x30/0x29/0x28),
 * List<Long> (0x88 u32_array), List<String> (0xa0 str_array),
 * List<ByteArray> (0xa8 msg_array).
 */
class M2Entry(val key: Int, val type: Int, val value: Any)

class M2Row(val entries: List<M2Entry>) {

    private fun find(key: Int, pred: (Any) -> Boolean): Any? =
        entries.firstOrNull { it.key == key && pred(it.value) }?.value

    fun long(key: Int): Long? = find(key) { it is Long } as? Long
    fun int(key: Int): Int? = long(key)?.toInt()
    fun str(key: Int): String? = find(key) { it is String } as? String
    fun bool(key: Int): Boolean? = find(key) { it is Boolean } as? Boolean
    fun bytes(key: Int): ByteArray? = find(key) { it is ByteArray } as? ByteArray

    @Suppress("UNCHECKED_CAST")
    fun longs(key: Int): List<Long>? = find(key) { it is List<*> && (it.isEmpty() || it[0] is Long) } as? List<Long>

    @Suppress("UNCHECKED_CAST")
    fun strs(key: Int): List<String>? = find(key) { it is List<*> && (it.isEmpty() || it[0] is String) } as? List<String>

    /** Baris-baris dari field msg_array (0xfe0002 pada balasan GETALL). */
    @Suppress("UNCHECKED_CAST")
    fun rows(key: Int): List<M2Row> {
        val raw = find(key) { it is List<*> && (it.isEmpty() || it[0] is ByteArray) } as? List<ByteArray>
            ?: return emptyList()
        return raw.map { M2Row(M2Codec.parse(it)) }
    }

    fun has(key: Int): Boolean = entries.any { it.key == key }
}

object M2Codec {

    // Kunci SYS (namespace 0xff)
    const val SYS_TO = 0xFF0001
    const val SYS_FROM = 0xFF0002
    const val SYS_TYPE = 0xFF0003
    const val SYS_STATUS = 0xFF0004
    const val SYS_REPLYEXP = 0xFF0005
    const val SYS_REQID = 0xFF0006
    const val SYS_CMD = 0xFF0007
    const val SYS_ERRNO = 0xFF0008
    const val SYS_ERRSTR = 0xFF0009

    // Kunci STD (namespace 0xfe)
    const val STD_ID = 0xFE0001
    const val STD_OBJS = 0xFE0002
    const val STD_GETALLID = 0xFE0003
    const val STD_DYNAMIC = 0xFE0007
    const val STD_INVALID = 0xFE0008
    const val STD_COMMENT = 0xFE0009
    const val STD_DISABLED = 0xFE000A
    const val STD_FILTER = 0xFE000C
    const val STD_NAME = 0xFE0010

    // Perintah STD (nilai SYS_CMD)
    const val CMD_GETALL = 0xFE0004
    const val CMD_GET = 0xFE000D
    const val CMD_GETCOUNT = 0xFE0015
    // Perintah tulis (v1.7.0): SETOBJ = ubah baris, ADDOBJ = tambah baris,
    // REMOVEOBJ = hapus baris, CMD_SET = tulis atribut singleton.
    const val CMD_SETOBJ = 0xFE0003
    const val CMD_ADDOBJ = 0xFE0005
    const val CMD_REMOVEOBJ = 0xFE0006
    const val CMD_SET = 0xFE000E

    fun parse(data: ByteArray): List<M2Entry> {
        val entries = mutableListOf<M2Entry>()
        var pos = if (data.size >= 2 && data[0] == 'M'.code.toByte() && data[1] == '2'.code.toByte()) 2 else 0
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        while (pos + 4 <= data.size) {
            val kl = data[pos].toInt() and 0xFF
            val kh = data[pos + 1].toInt() and 0xFF
            val ns = data[pos + 2].toInt() and 0xFF
            val typ = data[pos + 3].toInt() and 0xFF
            val full = (ns shl 16) or (kh shl 8) or kl
            pos += 4
            try {
                val value: Any = when (typ) {
                    0x00 -> false
                    0x01 -> true
                    0x09 -> {
                        val v = data[pos].toInt() and 0xFF; pos += 1; v.toLong()
                    }
                    0x08 -> {
                        val v = buf.getInt(pos).toLong() and 0xFFFFFFFFL; pos += 4; v
                    }
                    0x10 -> {
                        val v = buf.getLong(pos); pos += 8; v
                    }
                    0x21, 0x31, 0x29 -> {
                        val ln = data[pos].toInt() and 0xFF; pos += 1
                        if (pos + ln > data.size) return entries // terpotong: jangan nol-padding
                        val raw = data.copyOfRange(pos, pos + ln); pos += ln
                        if (typ == 0x21) String(raw, Charsets.UTF_8) else raw
                    }
                    0x20, 0x30, 0x28 -> {
                        val ln = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
                        if (pos + ln > data.size) return entries
                        val raw = data.copyOfRange(pos, pos + ln); pos += ln
                        if (typ == 0x20) String(raw, Charsets.UTF_8) else raw
                    }
                    0x88 -> {
                        val cnt = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
                        val list = ArrayList<Long>(cnt)
                        repeat(cnt) { list.add(buf.getInt(pos).toLong() and 0xFFFFFFFFL); pos += 4 }
                        list
                    }
                    0xA0, 0xA8 -> {
                        val cnt = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
                        val list = ArrayList<Any>(cnt)
                        repeat(cnt) {
                            val ln = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
                            if (pos + ln > data.size) return entries
                            val raw = data.copyOfRange(pos, pos + ln); pos += ln
                            list.add(if (typ == 0xA0) String(raw, Charsets.UTF_8) else raw)
                        }
                        list
                    }
                    else -> return entries // tipe tak dikenal: berhenti, jangan desinkron
                }
                entries.add(M2Entry(full, typ, value))
            } catch (e: Exception) {
                return entries // pesan terpotong
            }
        }
        return entries
    }

    // ------------------------------------------------------------------
    // Encoder
    // ------------------------------------------------------------------

    private fun kh(key: Int): ByteArray =
        byteArrayOf((key and 0xFF).toByte(), ((key shr 8) and 0xFF).toByte(), ((key shr 16) and 0xFF).toByte())

    fun encBool(key: Int, v: Boolean): ByteArray = kh(key) + byteArrayOf(if (v) 0x01 else 0x00)

    fun encU8(key: Int, v: Int): ByteArray = kh(key) + byteArrayOf(0x09, (v and 0xFF).toByte())

    fun encU32(key: Int, v: Long): ByteArray {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt())
        return kh(key) + byteArrayOf(0x08) + b.array()
    }

    fun encU32Array(key: Int, values: List<Int>): ByteArray {
        val b = ByteBuffer.allocate(2 + 4 * values.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(values.size.toShort())
        values.forEach { b.putInt(it) }
        return kh(key) + byteArrayOf(0x88.toByte()) + b.array()
    }

    fun encStr(key: Int, s: String): ByteArray {
        val d = s.toByteArray(Charsets.UTF_8)
        return if (d.size < 256) {
            kh(key) + byteArrayOf(0x21, d.size.toByte()) + d
        } else {
            val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(d.size.toShort())
            kh(key) + byteArrayOf(0x20) + b.array() + d
        }
    }

    /** Nilai raw (mis. MAC 6 byte): tcode 0x31 (<256 byte) atau 0x30. */
    fun encRaw(key: Int, bytes: ByteArray): ByteArray {
        return if (bytes.size < 256) {
            kh(key) + byteArrayOf(0x31, bytes.size.toByte()) + bytes
        } else {
            val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(bytes.size.toShort())
            kh(key) + byteArrayOf(0x30) + b.array() + bytes
        }
    }

    /** Pesan M2 tertanam (0x29/0x28): isi diawali header "M2". */
    fun encEmbeddedMsg(key: Int, innerEntries: ByteArray): ByteArray {
        val d = "M2".toByteArray(Charsets.US_ASCII) + innerEntries
        return if (d.size < 256) {
            kh(key) + byteArrayOf(0x29, d.size.toByte()) + d
        } else {
            val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(d.size.toShort())
            kh(key) + byteArrayOf(0x28) + b.array() + d
        }
    }

    /** Array string (0xA0): dipakai mis. topics logging rule. */
    fun encStrArray(key: Int, values: List<String>): ByteArray {
        val parts = values.map { s ->
            val d = s.toByteArray(Charsets.UTF_8)
            val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(d.size.toShort())
            b.array() + d
        }
        val b = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(values.size.toShort())
        return kh(key) + byteArrayOf(0xA0.toByte()) + b.array() + parts.fold(ByteArray(0)) { a, p -> a + p }
    }
}
