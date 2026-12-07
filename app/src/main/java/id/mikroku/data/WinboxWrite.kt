package id.mikroku.data

import id.mikroku.api.ApiException
import id.mikroku.winbox.M2Codec
import id.mikroku.winbox.M2Row
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Jalur tulis WinBox (v1.7.0): SETOBJ/ADDOBJ/REMOVEOBJ/CMD_SET di atas
 * WinboxClient, dengan **read-back wajib** sesudah tiap tulis — ack
 * sukses WinBox berbentuk SYS-only telanjang dan tidak membuktikan
 * apa-apa (field salah tcode diabaikan diam-diam oleh router).
 *
 * Peta field: katalog m2ir lokal (`~/workspace/winbox-protocol/refs/m2ir`)
 * — `gui-handlers.yaml` (filter-20-3, nat-20-5, user-list-13-1,
 * user-group-13-2, address-list-20-35, ip-address, bridge-port,
 * system-identity) + `undo-oracle-mapping-7.25.md` (ARP [20,8], DNS
 * [14,2]/[14,3], service-port [20,33], queue-type [20,10],
 * logging-action [3,1], address-list [20,35]) + hasil probe lapangan
 * MikroKu sendiri (DHCP [23,x], route [44,1], bridge host/port,
 * security-profile [88,14] WPA2 0x15).
 *
 * Catatan versi: bukti live tulis m2ir adalah RouterOS 7.25; hardware
 * user (6.47.10/6.48.6/6.44.5) hanya punya satu bukti tulis live
 * (probe v4: SETOBJ comment [20,1]). Karena itu SET/ADD di sini selalu
 * diverifikasi read-back, dan ADD yang read-back-nya gagal langsung
 * dihapus kembali (rollback) agar tidak meninggalkan baris setengah jadi.
 *
 * Yang SENGAJA tidak ditulis lewat WinBox (field tidak terpetakan):
 * password + address user [13,1] (tidak ada field M2-nya di katalog),
 * mode/auth security-profile, protocol-mode bridge, kind queue-type
 * selain pfifo, target logging-action selain memory, distance rute,
 * gateway rute berupa nama interface, matcher firewall (src/dst-address,
 * dst-port, in/out-interface), hotspot, mangle, pool, queue simple,
 * PPP, scheduler, script. Bila form mengirim field itu, fungsi tulis
 * melempar ApiException yang jujur (lihat [rejectUnmapped]).
 */
object WinboxWrite {

    // ------------------------------------------------------------------
    // Encoder nilai
    // ------------------------------------------------------------------

    /** "192.168.1.10" -> u32 be32 (byte IP berurutan jaringan, dibaca LE). */
    fun ipToBe32(s: String): Long {
        val p = s.trim().split(".")
        if (p.size != 4) throw ApiException("Alamat IP tidak valid: $s")
        var v = 0L
        for (i in 0..3) {
            val o = p[i].toIntOrNull() ?: throw ApiException("Alamat IP tidak valid: $s")
            if (o !in 0..255) throw ApiException("Alamat IP tidak valid: $s")
            v = v or (o.toLong() shl (8 * (3 - i)))
        }
        return v
    }

    /** Prefix /24 -> netmask be32 0x00FFFFFF (byte 255.255.255.0 dibaca LE). */
    fun netmaskBe32(prefix: Int): Long {
        if (prefix !in 0..32) throw ApiException("Prefix tidak valid: /$prefix")
        return if (prefix == 0) 0L else (0xFFFFFFFFL ushr (32 - prefix))
    }

    /** "192.168.88.1/24" -> (alamat be32, netmask be32); tanpa prefix = /32. */
    fun parseIpPrefix(s: String): Pair<Long, Long> {
        val t = s.trim()
        val slash = t.indexOf('/')
        return if (slash < 0) {
            ipToBe32(t) to netmaskBe32(32)
        } else {
            ipToBe32(t.substring(0, slash)) to
                netmaskBe32(t.substring(slash + 1).trim().toIntOrNull()
                    ?: throw ApiException("Prefix tidak valid: $s"))
        }
    }

    /** "AA:BB:CC:DD:EE:FF" (atau dipisah "-") -> 6 byte. */
    fun parseMac(s: String): ByteArray {
        val p = s.trim().split(":", "-")
        if (p.size != 6) throw ApiException("MAC tidak valid: $s")
        return ByteArray(6) { i ->
            p[i].toIntOrNull(16)?.takeIf { it in 0..255 }?.toByte()
                ?: throw ApiException("MAC tidak valid: $s")
        }
    }

    /**
     * Durasi RouterOS -> detik: "1d", "10m", "1h30m", "3600",
     * "1d 00:00:00", "12:00:00".
     */
    fun parseDurationSeconds(s: String): Long {
        val t = s.trim()
        if (t.isEmpty()) throw ApiException("Durasi kosong")
        // Bentuk "1d 00:00:00": hari + jam:menit:detik.
        val dayParts = t.split(" ")
        var total = 0L
        var rest = t
        if (dayParts.size == 2 && dayParts[0].endsWith("d")) {
            val d = dayParts[0].dropLast(1).toLongOrNull()
                ?: throw ApiException("Durasi tidak valid: $s")
            total += d * 86400
            rest = dayParts[1]
        }
        if (rest.contains(":")) {
            val hms = rest.split(":")
            if (hms.size != 3) throw ApiException("Durasi tidak valid: $s")
            val h = hms[0].toLongOrNull()
            val m = hms[1].toLongOrNull()
            val sec = hms[2].toLongOrNull()
            if (h == null || m == null || sec == null) throw ApiException("Durasi tidak valid: $s")
            return total + h * 3600 + m * 60 + sec
        }
        // Bentuk satuan: 1w / 1d / 10h / 30m / 45s, boleh gabung ("1h30m").
        val unitRe = Regex("""(\d+)\s*([wdhms])""")
        val matches = unitRe.findAll(rest).toList()
        if (matches.isNotEmpty() && matches.sumOf { it.value.length } >= rest.replace(" ", "").length) {
            for (mt in matches) {
                val n = mt.groupValues[1].toLong()
                total += when (mt.groupValues[2]) {
                    "w" -> n * 604800
                    "d" -> n * 86400
                    "h" -> n * 3600
                    "m" -> n * 60
                    else -> n
                }
            }
            return total
        }
        return t.toLongOrNull() ?: throw ApiException("Durasi tidak valid: $s")
    }

    /** "1.1.1.1, 8.8.8.8" -> daftar be32. */
    fun parseIpList(s: String): List<Long> =
        s.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { ipToBe32(it) }

    /** "80" / "8000-9000" / "80, 443" -> daftar port (range diurai, maks 64). */
    fun parsePortList(s: String): List<Int> {
        val out = mutableListOf<Int>()
        for (part in s.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
            if (part.contains("-")) {
                val (a, b) = part.split("-").map {
                    it.trim().toIntOrNull()?.takeIf { p -> p in 1..65535 }
                        ?: throw ApiException("Port tidak valid: $part")
                }
                if (b < a) throw ApiException("Rentang port tidak valid: $part")
                for (p in a..b) out += p
            } else {
                out += part.toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw ApiException("Port tidak valid: $part")
            }
            if (out.size > 64) throw ApiException("Terlalu banyak port (maks 64)")
        }
        return out
    }

    /** "8080" -> (8080, 8080); "8000-9000" -> (8000, 9000). Daftar koma TIDAK diterima. */
    fun parsePortRange(s: String): Pair<Long, Long> {
        val t = s.trim()
        return if (t.contains("-")) {
            val (a, b) = t.split("-").map {
                it.trim().toLongOrNull()?.takeIf { p -> p in 1..65535 }
                    ?: throw ApiException("Port tidak valid: $t")
            }
            if (b < a) throw ApiException("Rentang port tidak valid: $t")
            a to b
        } else {
            val p = t.toLongOrNull()?.takeIf { it in 1..65535 }
                ?: throw ApiException("Port tidak valid: $t")
            p to p
        }
    }

    /** "10.0.0.1" -> (x, x); "10.0.0.1-10.0.0.10" -> (awal, akhir). */
    fun parseIpRange(s: String): Pair<Long, Long> {
        val t = s.trim()
        return if (t.contains("-")) {
            val (a, b) = t.split("-").map { ipToBe32(it.trim()) }
            if (b < a) throw ApiException("Rentang IP tidak valid: $s")
            a to b
        } else {
            val v = ipToBe32(t)
            v to v
        }
    }

    /** Nama protokol -> nomor IP (tcp 6, udp 17, icmp 1, ...); angka diterima. */
    fun protocolNumber(s: String): Long {
        val t = s.trim().lowercase()
        val named = mapOf(
            "tcp" to 6L, "udp" to 17L, "icmp" to 1L, "igmp" to 2L, "gre" to 47L,
            "esp" to 50L, "ipsec-esp" to 50L, "ah" to 51L, "ipsec-ah" to 51L,
            "ospf" to 89L, "vrrp" to 112L, "pim" to 103L, "l2tp" to 115L
        )
        return named[t] ?: t.toLongOrNull()?.takeIf { it in 0..255 }
            ?: throw ApiException("Protokol tidak dikenal: $s")
    }

    // ------------------------------------------------------------------
    // Resolver referensi (nama -> row-id)
    // ------------------------------------------------------------------

    suspend fun ifaceRowId(client: WinboxClient, name: String): Long = withContext(Dispatchers.IO) {
        synchronized(client) {
            client.getAll(20, 0)
                .firstOrNull { it.str(0x010006) == name.trim() }
                ?.long(M2Codec.STD_ID)
                ?: throw ApiException("Interface \"$name\" tidak ditemukan di router")
        }
    }

    suspend fun groupRowId(client: WinboxClient, name: String): Long = withContext(Dispatchers.IO) {
        synchronized(client) {
            client.getAll(13, 2)
                .firstOrNull { it.str(0x000001) == name.trim() }
                ?.long(M2Codec.STD_ID)
                ?: throw ApiException("Grup \"$name\" tidak ditemukan di router")
        }
    }

    /** Nama policy (katalog [13,3], bit k = policy id k) -> mask f2 [13,2]. */
    suspend fun policyMask(client: WinboxClient, names: List<String>): Long = withContext(Dispatchers.IO) {
        synchronized(client) {
            val catalog = client.getAll(13, 3).associate {
                (it.str(0x000002) ?: "") to (it.long(M2Codec.STD_ID) ?: 0L)
            }
            var mask = 0L
            for (n in names) {
                val id = catalog[n.trim()]
                    ?: throw ApiException("Policy tidak dikenal: $n")
                mask = mask or (1L shl id.toInt())
            }
            mask
        }
    }

    suspend fun loggingActionRowId(client: WinboxClient, name: String): Long = withContext(Dispatchers.IO) {
        synchronized(client) {
            client.getAll(3, 1)
                .firstOrNull { it.str(0x000001) == name.trim() }
                ?.long(M2Codec.STD_ID)
                ?: throw ApiException("Logging action \"$name\" tidak ditemukan di router")
        }
    }

    // ------------------------------------------------------------------
    // Primitif tulis + read-back
    // ------------------------------------------------------------------

    private fun rowId(id: String): Long =
        id.toLongOrNull() ?: throw ApiException("Row-id tidak valid: $id")

    /** Tolak nilai non-kosong untuk field yang belum terpetakan tulisnya. */
    private fun rejectUnmapped(v: Map<String, String>, vararg allowed: String) {
        val bad = v.keys.filter { it !in allowed && v[it].orEmpty().isNotBlank() }
        if (bad.isNotEmpty()) {
            throw ApiException(
                "Field ${bad.joinToString(", ")} belum didukung lewat WinBox — " +
                    "gunakan metode API/API-SSL untuk mengubahnya."
            )
        }
    }

    private fun findRow(client: WinboxClient, pid: Int, handler: Int, id: Long): M2Row? =
        client.getAll(pid, handler).firstOrNull { it.long(M2Codec.STD_ID) == id }

    /**
     * SETOBJ + read-back: [verify] harus true pada baris hasil GETALL,
     * kalau tidak lempar ApiException (router mengabaikan tulis diam-diam).
     */
    private fun setFields(
        client: WinboxClient, pid: Int, handler: Int, id: Long,
        fields: ByteArray, what: String, verify: (M2Row) -> Boolean
    ) {
        client.setObj(pid, handler, id, fields)
        val row = findRow(client, pid, handler, id)
            ?: throw ApiException("Tulis $what tidak diterapkan: baris tidak ditemukan sesudah tulis")
        if (!verify(row)) {
            throw ApiException("Tulis $what tidak diterapkan di router (read-back tidak cocok)")
        }
    }

    /**
     * ADDOBJ + read-back. Bila read-back gagal, baris baru langsung
     * dihapus kembali agar tidak tertinggal baris setengah jadi.
     */
    private fun addRow(
        client: WinboxClient, pid: Int, handler: Int,
        fields: ByteArray, what: String, verify: (M2Row) -> Boolean
    ): Long {
        val newId = client.addObj(pid, handler, fields)
        val row = findRow(client, pid, handler, newId)
        if (row == null || !verify(row)) {
            try { client.removeObj(pid, handler, newId) } catch (_: Exception) {}
            throw ApiException("Tambah $what tidak diterapkan di router (read-back tidak cocok)")
        }
        return newId
    }

    /** REMOVEOBJ + read-back (baris harus hilang). */
    private fun removeRow(client: WinboxClient, pid: Int, handler: Int, id: Long, what: String) {
        client.removeObj(pid, handler, id)
        if (findRow(client, pid, handler, id) != null) {
            throw ApiException("Hapus $what tidak diterapkan: baris masih ada sesudah hapus")
        }
    }

    private fun setSingletonFields(
        client: WinboxClient, pid: Int, handler: Int,
        fields: ByteArray, what: String, verify: (M2Row) -> Boolean
    ) {
        client.setSingleton(pid, handler, fields)
        val row = client.get(pid, handler)
        if (!verify(row)) {
            throw ApiException("Tulis $what tidak diterapkan di router (read-back tidak cocok)")
        }
    }

    // ------------------------------------------------------------------
    // Primitif umum: toggle + komentar (dipakai semua layar port)
    // ------------------------------------------------------------------

    /** Toggle aktif/nonaktif satu baris (STD_DISABLED, terbukti di [16,2]).
     * [disabledKey] bisa di-override bila handler memakai kunci lain
     * (mis. DNS static [14,1] memakai user key 0x03). */
    suspend fun setDisabled(
        client: WinboxClient, pid: Int, handler: Int, id: String, disabled: Boolean,
        disabledKey: Int = M2Codec.STD_DISABLED
    ) =
        withContext(Dispatchers.IO) { synchronized(client) {
            val rid = rowId(id)
            setFields(
                client, pid, handler, rid,
                M2Codec.encBool(disabledKey, disabled),
                "toggle", verify = { it.bool(disabledKey) == disabled }
            )
        } }

    /** Ubah komentar satu baris (STD_COMMENT, terbukti probe v4 di [20,1]). */
    suspend fun setComment(client: WinboxClient, pid: Int, handler: Int, id: String, comment: String) =
        withContext(Dispatchers.IO) { synchronized(client) {
            val rid = rowId(id)
            setFields(
                client, pid, handler, rid,
                M2Codec.encStr(M2Codec.STD_COMMENT, comment),
                "komentar", verify = { (it.str(M2Codec.STD_COMMENT).orEmpty()) == comment }
            )
        } }

    /** Hapus satu baris (dipakai tombol Hapus semua layar port). */
    suspend fun removeEntry(client: WinboxClient, pid: Int, handler: Int, id: String, what: String) =
        withContext(Dispatchers.IO) { synchronized(client) {
            removeRow(client, pid, handler, rowId(id), what)
        } }

    // ------------------------------------------------------------------
    // Alamat IP [20,1] — resep ADD m2ir: f1 + f3 + f10 + comment
    // ------------------------------------------------------------------

    suspend fun addIpAddress(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "interface", "comment")
            val (addr, mask) = parseIpPrefix(v["address"].orEmpty().trim().ifBlank {
                throw ApiException("Alamat IP wajib diisi")
            })
            val ifaceId = ifaceRowId(client, v["interface"].orEmpty().trim().ifBlank {
                throw ApiException("Interface wajib diisi")
            })
            var fields = M2Codec.encU32(0x000001, addr) +
                M2Codec.encU32(0x000003, mask) +
                M2Codec.encU32(0x00000A, ifaceId)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 20, 1, fields, "alamat IP") {
                it.long(0x000001) == addr && it.long(0x000003) == mask && it.long(0x00000A) == ifaceId
            }
        } }

    suspend fun updateIpAddress(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "interface", "comment")
            var fields = ByteArray(0)
            var addr: Long? = null
            var mask: Long? = null
            var ifaceId: Long? = null
            val comment = v["comment"]
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                val (a, m) = parseIpPrefix(it.trim())
                addr = a; mask = m
                fields += M2Codec.encU32(0x000001, a) + M2Codec.encU32(0x000003, m)
            }
            v["interface"]?.takeIf { it.isNotBlank() }?.let {
                ifaceId = ifaceRowId(client, it.trim())
                fields += M2Codec.encU32(0x00000A, ifaceId!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 1, rowId(id), fields, "alamat IP") { r ->
                (addr == null || r.long(0x000001) == addr) &&
                    (mask == null || r.long(0x000003) == mask) &&
                    (ifaceId == null || r.long(0x00000A) == ifaceId) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // ARP [20,8] — peta oracle: address u1, interface u3, mac r2,
    // published b5, comment, disabled
    // ------------------------------------------------------------------

    suspend fun addArp(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "mac-address", "interface", "published", "comment")
            val ip = ipToBe32(v["address"].orEmpty().trim().ifBlank {
                throw ApiException("Alamat IP wajib diisi")
            })
            val mac = parseMac(v["mac-address"].orEmpty().trim().ifBlank {
                throw ApiException("MAC wajib diisi")
            })
            val ifaceId = ifaceRowId(client, v["interface"].orEmpty().trim().ifBlank {
                throw ApiException("Interface wajib diisi")
            })
            var fields = M2Codec.encU32(0x000001, ip) +
                M2Codec.encRaw(0x000002, mac) +
                M2Codec.encU32(0x000003, ifaceId)
            v["published"]?.takeIf { it.equals("yes", true) || it.equals("no", true) }?.let {
                fields += M2Codec.encBool(0x000005, it.equals("yes", true))
            }
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 20, 8, fields, "entri ARP") {
                it.long(0x000001) == ip && it.bytes(0x000002)?.contentEquals(mac) == true &&
                    it.long(0x000003) == ifaceId
            }
        } }

    suspend fun updateArp(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "mac-address", "interface", "published", "comment")
            var fields = ByteArray(0)
            var ip: Long? = null
            var mac: ByteArray? = null
            var ifaceId: Long? = null
            val comment = v["comment"]
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                ip = ipToBe32(it.trim())
                fields += M2Codec.encU32(0x000001, ip!!)
            }
            v["mac-address"]?.takeIf { it.isNotBlank() }?.let {
                mac = parseMac(it.trim())
                fields += M2Codec.encRaw(0x000002, mac!!)
            }
            v["interface"]?.takeIf { it.isNotBlank() }?.let {
                ifaceId = ifaceRowId(client, it.trim())
                fields += M2Codec.encU32(0x000003, ifaceId!!)
            }
            v["published"]?.takeIf { it.equals("yes", true) || it.equals("no", true) }?.let {
                fields += M2Codec.encBool(0x000005, it.equals("yes", true))
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 8, rowId(id), fields, "entri ARP") { r ->
                (ip == null || r.long(0x000001) == ip) &&
                    (mac == null || r.bytes(0x000002)?.contentEquals(mac) == true) &&
                    (ifaceId == null || r.long(0x000003) == ifaceId) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // DHCP server [23,0] / lease [23,1] / network [23,2]
    // Peta baca probe lapangan; lease-time = detik (u32), gateway/DNS =
    // array be32, MAC lease ditulis ke 0x64 DAN 0x70 (keduanya berisi
    // MAC pada baris baca).
    // ------------------------------------------------------------------

    suspend fun addDhcpServer(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "interface", "lease-time")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama server wajib diisi")
            }
            val ifaceId = ifaceRowId(client, v["interface"].orEmpty().trim().ifBlank {
                throw ApiException("Interface wajib diisi")
            })
            var fields = M2Codec.encStr(0x000009, name) + M2Codec.encU32(0x000007, ifaceId)
            val leaseSec = v["lease-time"]?.takeIf { it.isNotBlank() }?.let { parseDurationSeconds(it.trim()) }
            if (leaseSec != null) fields += M2Codec.encU32(0x000005, leaseSec)
            addRow(client, 23, 0, fields, "server DHCP") {
                it.str(0x000009) == name && it.long(0x000007) == ifaceId &&
                    (leaseSec == null || it.long(0x000005) == leaseSec)
            }
        } }

    suspend fun updateDhcpServer(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "interface", "lease-time")
            var fields = ByteArray(0)
            var name: String? = null
            var ifaceId: Long? = null
            var leaseSec: Long? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000009, name!!)
            }
            v["interface"]?.takeIf { it.isNotBlank() }?.let {
                ifaceId = ifaceRowId(client, it.trim())
                fields += M2Codec.encU32(0x000007, ifaceId!!)
            }
            v["lease-time"]?.takeIf { it.isNotBlank() }?.let {
                leaseSec = parseDurationSeconds(it.trim())
                fields += M2Codec.encU32(0x000005, leaseSec!!)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 23, 0, rowId(id), fields, "server DHCP") { r ->
                (name == null || r.str(0x000009) == name) &&
                    (ifaceId == null || r.long(0x000007) == ifaceId) &&
                    (leaseSec == null || r.long(0x000005) == leaseSec)
            }
        } }

    suspend fun addDhcpLease(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "mac-address", "host-name", "comment")
            val ip = ipToBe32(v["address"].orEmpty().trim().ifBlank {
                throw ApiException("Alamat IP wajib diisi")
            })
            val mac = parseMac(v["mac-address"].orEmpty().trim().ifBlank {
                throw ApiException("MAC wajib diisi")
            })
            var fields = M2Codec.encU32(0x000065, ip) +
                M2Codec.encRaw(0x000064, mac) + M2Codec.encRaw(0x000070, mac)
            val host = v["host-name"].orEmpty().trim()
            if (host.isNotBlank()) fields += M2Codec.encStr(0x000073, host)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 23, 1, fields, "lease DHCP") {
                it.long(0x000065) == ip && it.bytes(0x000064)?.contentEquals(mac) == true
            }
        } }

    suspend fun updateDhcpLease(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "mac-address", "host-name", "comment")
            var fields = ByteArray(0)
            var ip: Long? = null
            var mac: ByteArray? = null
            var host: String? = null
            val comment = v["comment"]
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                ip = ipToBe32(it.trim())
                fields += M2Codec.encU32(0x000065, ip!!)
            }
            v["mac-address"]?.takeIf { it.isNotBlank() }?.let {
                mac = parseMac(it.trim())
                fields += M2Codec.encRaw(0x000064, mac!!) + M2Codec.encRaw(0x000070, mac!!)
            }
            v["host-name"]?.takeIf { it.isNotBlank() }?.let {
                host = it.trim()
                fields += M2Codec.encStr(0x000073, host!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 23, 1, rowId(id), fields, "lease DHCP") { r ->
                (ip == null || r.long(0x000065) == ip) &&
                    (mac == null || r.bytes(0x000064)?.contentEquals(mac) == true) &&
                    (host == null || r.str(0x000073) == host) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    /** "Jadikan Statis": lease dinamis -> statis (STD_DYNAMIC=false). */
    suspend fun makeLeaseStatic(client: WinboxClient, id: String) =
        withContext(Dispatchers.IO) { synchronized(client) {
            setFields(
                client, 23, 1, rowId(id),
                M2Codec.encBool(M2Codec.STD_DYNAMIC, false),
                "jadikan statis", verify = { it.bool(M2Codec.STD_DYNAMIC) == false }
            )
        } }

    suspend fun addDhcpNetwork(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "gateway", "dns-server", "comment")
            val (netIp, _) = parseIpPrefix(v["address"].orEmpty().trim().ifBlank {
                throw ApiException("Alamat network wajib diisi")
            })
            var fields = M2Codec.encU32(0x000001, netIp)
            val gw = v["gateway"]?.takeIf { it.isNotBlank() }?.let { parseIpList(it) }
            if (gw != null) fields += M2Codec.encU32Array(0x000003, gw.map { it.toInt() })
            val dns = v["dns-server"]?.takeIf { it.isNotBlank() }?.let { parseIpList(it) }
            if (dns != null) fields += M2Codec.encU32Array(0x000004, dns.map { it.toInt() })
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 23, 2, fields, "network DHCP") { it.long(0x000001) == netIp }
        } }

    suspend fun updateDhcpNetwork(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "address", "gateway", "dns-server", "comment")
            var fields = ByteArray(0)
            var netIp: Long? = null
            var gw: List<Long>? = null
            var dns: List<Long>? = null
            val comment = v["comment"]
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                val (n, _) = parseIpPrefix(it.trim())
                netIp = n
                fields += M2Codec.encU32(0x000001, n)
            }
            v["gateway"]?.takeIf { it.isNotBlank() }?.let {
                gw = parseIpList(it)
                fields += M2Codec.encU32Array(0x000003, gw!!.map { x -> x.toInt() })
            }
            v["dns-server"]?.takeIf { it.isNotBlank() }?.let {
                dns = parseIpList(it)
                fields += M2Codec.encU32Array(0x000004, dns!!.map { x -> x.toInt() })
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 23, 2, rowId(id), fields, "network DHCP") { r ->
                (netIp == null || r.long(0x000001) == netIp) &&
                    (gw == null || r.longs(0x000003) == gw) &&
                    (dns == null || r.longs(0x000004) == dns) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // Routing [44,1] — peta probe6: dst f1, netmask f2, pref-src f3,
    // gateway f4 (array be32). Distance (0x07/0x08) belum terpetakan.
    // ------------------------------------------------------------------

    suspend fun addRoute(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "dst-address", "gateway", "comment")
            val (dst, mask) = parseIpPrefix(v["dst-address"].orEmpty().trim().ifBlank {
                throw ApiException("Jaringan tujuan wajib diisi")
            })
            val gwText = v["gateway"].orEmpty().trim()
            if (gwText.isBlank()) throw ApiException("Gateway wajib diisi")
            val gw = try {
                ipToBe32(gwText)
            } catch (_: ApiException) {
                throw ApiException(
                    "Gateway berupa nama interface belum didukung lewat WinBox — " +
                        "isi alamat IP gateway, atau gunakan metode API/API-SSL."
                )
            }
            var fields = M2Codec.encU32(0x000001, dst) +
                M2Codec.encU32(0x000002, mask) +
                M2Codec.encU32Array(0x000004, listOf(gw.toInt()))
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 44, 1, fields, "rute") {
                it.long(0x000001) == dst && it.long(0x000002) == mask &&
                    it.longs(0x000004)?.firstOrNull() == gw
            }
        } }

    suspend fun updateRoute(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "dst-address", "gateway", "comment")
            var fields = ByteArray(0)
            var dst: Long? = null
            var mask: Long? = null
            var gw: Long? = null
            val comment = v["comment"]
            v["dst-address"]?.takeIf { it.isNotBlank() }?.let {
                val (d, m) = parseIpPrefix(it.trim())
                dst = d; mask = m
                fields += M2Codec.encU32(0x000001, d) + M2Codec.encU32(0x000002, m)
            }
            v["gateway"]?.takeIf { it.isNotBlank() }?.let {
                gw = try {
                    ipToBe32(it.trim())
                } catch (_: ApiException) {
                    throw ApiException(
                        "Gateway berupa nama interface belum didukung lewat WinBox — " +
                            "isi alamat IP gateway, atau gunakan metode API/API-SSL."
                    )
                }
                fields += M2Codec.encU32Array(0x000004, listOf(gw!!.toInt()))
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 44, 1, rowId(id), fields, "rute") { r ->
                (dst == null || r.long(0x000001) == dst) &&
                    (mask == null || r.long(0x000002) == mask) &&
                    (gw == null || r.longs(0x000004)?.firstOrNull() == gw) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // Firewall NAT [20,5] / Filter [20,3] — enum action m2ir penuh:
    // NAT: accept 0, jump 1, return 2, log 3, passthrough 4,
    // add-src 5, add-dst 6, src-nat 20, masquerade 21, dst-nat 22,
    // redirect 23, same 24, netmap 25.
    // Filter: 0-6 sama + drop 10, reject 11, tarpit 12, fasttrack 40.
    // Matcher src/dst-address, dst-port, in/out-interface TIDAK terpetakan
    // di katalog — bila diisi, tulis ditolak dengan pesan jujur.
    // ------------------------------------------------------------------

    private fun firewallActionCode(kind: String, name: String): Long {
        val nat = mapOf(
            "accept" to 0L, "jump" to 1L, "return" to 2L, "log" to 3L,
            "passthrough" to 4L, "add-src-to-address-list" to 5L,
            "add-dst-to-address-list" to 6L, "src-nat" to 20L,
            "masquerade" to 21L, "dst-nat" to 22L, "redirect" to 23L,
            "same" to 24L, "netmap" to 25L
        )
        val filter = mapOf(
            "accept" to 0L, "jump" to 1L, "return" to 2L, "log" to 3L,
            "passthrough" to 4L, "add-src-to-address-list" to 5L,
            "add-dst-to-address-list" to 6L, "drop" to 10L, "reject" to 11L,
            "tarpit" to 12L, "fasttrack-connection" to 40L
        )
        val map = if (kind == "nat") nat else filter
        return map[name.trim().lowercase()]
            ?: throw ApiException("Action \"$name\" belum didukung lewat WinBox")
    }

    private fun firewallHandler(kind: String): Int = when (kind) {
        "nat" -> 5
        "filter" -> 3
        else -> throw ApiException("Firewall $kind belum tersedia lewat WinBox")
    }

    private fun firewallFields(kind: String, v: Map<String, String>): Pair<ByteArray, Pair<String, Long>> {
        val chain = v["chain"].orEmpty().trim().ifBlank {
            throw ApiException("Chain wajib diisi")
        }
        val actionName = v["action"].orEmpty().trim().ifBlank {
            throw ApiException("Action wajib diisi")
        }
        val action = firewallActionCode(kind, actionName)
        var fields = M2Codec.encStr(0x000027, chain) + M2Codec.encU32(0x000028, action)
        v["protocol"]?.takeIf { it.isNotBlank() }?.let {
            fields += M2Codec.encU32(0x00000B, protocolNumber(it.trim()))
        }
        if (kind == "nat") {
            v["to-addresses"]?.takeIf { it.isNotBlank() }?.let {
                val (a, b) = parseIpRange(it.trim())
                fields += M2Codec.encU32(0x0003E8, a) + M2Codec.encU32(0x0003E9, b)
            }
            v["to-ports"]?.takeIf { it.isNotBlank() }?.let {
                val (a, b) = parsePortRange(it.trim())
                fields += M2Codec.encU32(0x0003EA, a) + M2Codec.encU32(0x0003EB, b)
            }
        }
        val comment = v["comment"].orEmpty()
        if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
        return fields to (chain to action)
    }

    suspend fun addFirewallRule(client: WinboxClient, kind: String, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            val handler = firewallHandler(kind)
            rejectUnmapped(
                v, "chain", "action", "protocol", "comment",
                *(if (kind == "nat") arrayOf("to-addresses", "to-ports") else emptyArray())
            )
            val (fields, chainAction) = firewallFields(kind, v)
            val (chain, action) = chainAction
            addRow(client, 20, handler, fields, "rule firewall") {
                it.str(0x000027) == chain && it.long(0x000028) == action
            }
        } }

    suspend fun updateFirewallRule(client: WinboxClient, kind: String, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            val handler = firewallHandler(kind)
            rejectUnmapped(
                v, "chain", "action", "protocol", "comment",
                *(if (kind == "nat") arrayOf("to-addresses", "to-ports") else emptyArray())
            )
            var fields = ByteArray(0)
            var chain: String? = null
            var action: Long? = null
            v["chain"]?.takeIf { it.isNotBlank() }?.let {
                chain = it.trim()
                fields += M2Codec.encStr(0x000027, chain!!)
            }
            v["action"]?.takeIf { it.isNotBlank() }?.let {
                action = firewallActionCode(kind, it.trim())
                fields += M2Codec.encU32(0x000028, action!!)
            }
            v["protocol"]?.takeIf { it.isNotBlank() }?.let {
                fields += M2Codec.encU32(0x00000B, protocolNumber(it.trim()))
            }
            if (kind == "nat") {
                v["to-addresses"]?.takeIf { it.isNotBlank() }?.let {
                    val (a, b) = parseIpRange(it.trim())
                    fields += M2Codec.encU32(0x0003E8, a) + M2Codec.encU32(0x0003E9, b)
                }
                v["to-ports"]?.takeIf { it.isNotBlank() }?.let {
                    val (a, b) = parsePortRange(it.trim())
                    fields += M2Codec.encU32(0x0003EA, a) + M2Codec.encU32(0x0003EB, b)
                }
            }
            val comment = v["comment"]
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, handler, rowId(id), fields, "rule firewall") { r ->
                (chain == null || r.str(0x000027) == chain) &&
                    (action == null || r.long(0x000028) == action) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // Address List [20,35] — peta oracle: address ditulis ke f3 DAN f4
    // (nilai sama), list = STD_NAME, comment, disabled
    // ------------------------------------------------------------------

    suspend fun addAddressList(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "list", "address", "comment")
            val list = v["list"].orEmpty().trim().ifBlank {
                throw ApiException("Nama list wajib diisi")
            }
            val ip = ipToBe32(v["address"].orEmpty().trim().substringBefore("/").ifBlank {
                throw ApiException("Alamat IP wajib diisi")
            })
            var fields = M2Codec.encU32(0x000003, ip) + M2Codec.encU32(0x000004, ip) +
                M2Codec.encStr(M2Codec.STD_NAME, list)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 20, 35, fields, "entri address-list") {
                it.long(0x000003) == ip && it.str(M2Codec.STD_NAME) == list
            }
        } }

    suspend fun updateAddressList(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "list", "address", "comment")
            var fields = ByteArray(0)
            var list: String? = null
            var ip: Long? = null
            val comment = v["comment"]
            v["list"]?.takeIf { it.isNotBlank() }?.let {
                list = it.trim()
                fields += M2Codec.encStr(M2Codec.STD_NAME, list!!)
            }
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                ip = ipToBe32(it.trim().substringBefore("/"))
                fields += M2Codec.encU32(0x000003, ip!!) + M2Codec.encU32(0x000004, ip!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 35, rowId(id), fields, "entri address-list") { r ->
                (list == null || r.str(M2Codec.STD_NAME) == list) &&
                    (ip == null || r.long(0x000003) == ip) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // User [13,1] / Grup [13,2] — password + address user TIDAK punya
    // field M2 di katalog (ditolak jujur bila diisi).
    // ------------------------------------------------------------------

    suspend fun addUser(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "group", "comment")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Username wajib diisi")
            }
            val groupId = groupRowId(client, v["group"].orEmpty().trim().ifBlank { "read" })
            var fields = M2Codec.encStr(0x000001, name) + M2Codec.encU32(0x000002, groupId)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 13, 1, fields, "user RouterOS") {
                it.str(0x000001) == name && it.long(0x000002) == groupId
            }
        } }

    suspend fun updateUser(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "group", "comment")
            var fields = ByteArray(0)
            var name: String? = null
            var groupId: Long? = null
            val comment = v["comment"]
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000001, name!!)
            }
            v["group"]?.takeIf { it.isNotBlank() }?.let {
                groupId = groupRowId(client, it.trim())
                fields += M2Codec.encU32(0x000002, groupId!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 13, 1, rowId(id), fields, "user RouterOS") { r ->
                (name == null || r.str(0x000001) == name) &&
                    (groupId == null || r.long(0x000002) == groupId) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    suspend fun addGroup(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "policy")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama grup wajib diisi")
            }
            val mask = policyMask(
                client,
                v["policy"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            )
            val fields = M2Codec.encStr(0x000001, name) + M2Codec.encU32(0x000002, mask)
            addRow(client, 13, 2, fields, "grup user") {
                it.str(0x000001) == name && it.long(0x000002) == mask
            }
        } }

    suspend fun updateGroup(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "policy")
            var fields = ByteArray(0)
            var name: String? = null
            var mask: Long? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000001, name!!)
            }
            v["policy"]?.takeIf { it.isNotBlank() }?.let {
                mask = policyMask(client, it.split(",").map { p -> p.trim() }.filter { p -> p.isNotEmpty() })
                fields += M2Codec.encU32(0x000002, mask!!)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 13, 2, rowId(id), fields, "grup user") { r ->
                (name == null || r.str(0x000001) == name) &&
                    (mask == null || r.long(0x000002) == mask)
            }
        } }

    // ------------------------------------------------------------------
    // Security Profile [88,14] — nama f2, kunci WPA2 f0x15, komentar.
    // Mode + authentication-types belum terpetakan kodenya.
    // ------------------------------------------------------------------

    suspend fun addSecurityProfile(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "wpa2-pre-shared-key", "comment")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama profil wajib diisi")
            }
            var fields = M2Codec.encStr(0x000002, name)
            val key = v["wpa2-pre-shared-key"].orEmpty().trim()
            if (key.isNotBlank()) fields += M2Codec.encStr(0x000015, key)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 88, 14, fields, "profil keamanan") { it.str(0x000002) == name }
        } }

    suspend fun updateSecurityProfile(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "wpa2-pre-shared-key", "comment")
            var fields = ByteArray(0)
            var name: String? = null
            var key: String? = null
            val comment = v["comment"]
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000002, name!!)
            }
            v["wpa2-pre-shared-key"]?.takeIf { it.isNotBlank() }?.let {
                key = it
                fields += M2Codec.encStr(0x000015, key!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 88, 14, rowId(id), fields, "profil keamanan") { r ->
                (name == null || r.str(0x000002) == name) &&
                    (key == null || r.str(0x000015) == key) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // Wireless [20,0] — SSID f0x7d3, komentar. Mode belum terpetakan.
    // ------------------------------------------------------------------

    suspend fun updateWireless(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "ssid", "comment")
            var fields = ByteArray(0)
            var ssid: String? = null
            val comment = v["comment"]
            v["ssid"]?.takeIf { it.isNotBlank() }?.let {
                ssid = it
                fields += M2Codec.encStr(0x0007D3, ssid!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 0, rowId(id), fields, "interface wireless") { r ->
                (ssid == null || r.str(0x0007D3) == ssid) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // Queue Type [20,10] — nama f0x16, kind f0x15 (oracle: pfifo = 2).
    // Kind lain belum terpetakan kodenya.
    // ------------------------------------------------------------------

    suspend fun addQueueType(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "kind")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama tipe wajib diisi")
            }
            var fields = M2Codec.encStr(0x000016, name)
            val kind = v["kind"]?.takeIf { it.isNotBlank() }?.let {
                if (it.trim().lowercase() != "pfifo") {
                    throw ApiException("Kind \"$it\" belum didukung lewat WinBox — baru pfifo yang terpetakan")
                }
                2L
            }
            if (kind != null) fields += M2Codec.encU32(0x000015, kind)
            addRow(client, 20, 10, fields, "tipe antrean") { it.str(0x000016) == name }
        } }

    suspend fun updateQueueType(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "kind")
            var fields = ByteArray(0)
            var name: String? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000016, name!!)
            }
            v["kind"]?.takeIf { it.isNotBlank() }?.let {
                if (it.trim().lowercase() != "pfifo") {
                    throw ApiException("Kind \"$it\" belum didukung lewat WinBox — baru pfifo yang terpetakan")
                }
                fields += M2Codec.encU32(0x000015, 2L)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 10, rowId(id), fields, "tipe antrean") { r ->
                name == null || r.str(0x000016) == name
            }
        } }

    // ------------------------------------------------------------------
    // Service Port [20,33] — nama f1, ports f2 (array u32, peta oracle).
    // Field SIP f3/f4 tampil di detail saja (belum ada bukti tulis).
    // ------------------------------------------------------------------

    suspend fun addServicePort(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "ports")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama service wajib diisi")
            }
            var fields = M2Codec.encStr(0x000001, name)
            val ports = v["ports"]?.takeIf { it.isNotBlank() }?.let { parsePortList(it.trim()) }
            if (ports != null) fields += M2Codec.encU32Array(0x000002, ports)
            addRow(client, 20, 33, fields, "service port") { it.str(0x000001) == name }
        } }

    suspend fun updateServicePort(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "ports")
            var fields = ByteArray(0)
            var name: String? = null
            var ports: List<Int>? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000001, name!!)
            }
            v["ports"]?.takeIf { it.isNotBlank() }?.let {
                ports = parsePortList(it.trim())
                fields += M2Codec.encU32Array(0x000002, ports!!)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 33, rowId(id), fields, "service port") { r ->
                (name == null || r.str(0x000001) == name) &&
                    (ports == null || r.longs(0x000002)?.map { it.toInt() } == ports)
            }
        } }

    // ------------------------------------------------------------------
    // Logging action [3,1] / rule [3,2] — target action u2 (oracle:
    // memory = 0; target lain belum terpetakan). Rule: topics = array
    // string f1, action = row-id [3,1] f4.
    // ------------------------------------------------------------------

    suspend fun addLoggingAction(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "target")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama action wajib diisi")
            }
            var fields = M2Codec.encStr(0x000001, name)
            v["target"]?.takeIf { it.isNotBlank() }?.let {
                if (it.trim().lowercase() != "memory") {
                    throw ApiException("Target \"$it\" belum didukung lewat WinBox — baru memory yang terpetakan")
                }
                fields += M2Codec.encU32(0x000002, 0L)
            }
            addRow(client, 3, 1, fields, "logging action") { it.str(0x000001) == name }
        } }

    suspend fun updateLoggingAction(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "target")
            var fields = ByteArray(0)
            var name: String? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000001, name!!)
            }
            v["target"]?.takeIf { it.isNotBlank() }?.let {
                if (it.trim().lowercase() != "memory") {
                    throw ApiException("Target \"$it\" belum didukung lewat WinBox — baru memory yang terpetakan")
                }
                fields += M2Codec.encU32(0x000002, 0L)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 3, 1, rowId(id), fields, "logging action") { r ->
                name == null || r.str(0x000001) == name
            }
        } }

    suspend fun addLoggingRule(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "topics", "action")
            val topics = v["topics"].orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (topics.isEmpty()) throw ApiException("Topics wajib diisi")
            val actionId = loggingActionRowId(
                client, v["action"].orEmpty().trim().ifBlank {
                    throw ApiException("Action wajib diisi")
                }
            )
            val fields = M2Codec.encStrArray(0x000001, topics) + M2Codec.encU32(0x000004, actionId)
            addRow(client, 3, 2, fields, "logging rule") {
                it.strs(0x000001) == topics && it.long(0x000004) == actionId
            }
        } }

    suspend fun updateLoggingRule(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "topics", "action")
            var fields = ByteArray(0)
            var topics: List<String>? = null
            var actionId: Long? = null
            v["topics"]?.takeIf { it.isNotBlank() }?.let {
                topics = it.split(",").map { t -> t.trim() }.filter { t -> t.isNotEmpty() }
                fields += M2Codec.encStrArray(0x000001, topics!!)
            }
            v["action"]?.takeIf { it.isNotBlank() }?.let {
                actionId = loggingActionRowId(client, it.trim())
                fields += M2Codec.encU32(0x000004, actionId!!)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 3, 2, rowId(id), fields, "logging rule") { r ->
                (topics == null || r.strs(0x000001) == topics) &&
                    (actionId == null || r.long(0x000004) == actionId)
            }
        } }

    // ------------------------------------------------------------------
    // Bridge [20,0] (tipe 12) / Bridge Port [16,2] — resep ADD m2ir:
    // port = {f3 interface row-id, f4 bridge row-id}; disable [16,2]
    // terbukti via 0xfe000a.
    // ------------------------------------------------------------------

    suspend fun addBridge(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "comment")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama bridge wajib diisi")
            }
            var fields = M2Codec.encU32(0x010001, 12L) + M2Codec.encStr(0x010006, name)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 20, 0, fields, "bridge") {
                it.str(0x010006) == name && it.long(0x010001) == 12L
            }
        } }

    suspend fun updateBridge(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "comment")
            var fields = ByteArray(0)
            var name: String? = null
            val comment = v["comment"]
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x010006, name!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 20, 0, rowId(id), fields, "bridge") { r ->
                (name == null || r.str(0x010006) == name) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    suspend fun addBridgePort(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "interface", "bridge", "pvid", "comment")
            val ifaceId = ifaceRowId(client, v["interface"].orEmpty().trim().ifBlank {
                throw ApiException("Interface wajib diisi")
            })
            val bridgeId = ifaceRowId(client, v["bridge"].orEmpty().trim().ifBlank {
                throw ApiException("Bridge wajib diisi")
            })
            var fields = M2Codec.encU32(0x000003, ifaceId) + M2Codec.encU32(0x000004, bridgeId)
            val pvid = v["pvid"]?.takeIf { it.isNotBlank() }?.let {
                it.trim().toLongOrNull()?.takeIf { p -> p in 1..4094 }
                    ?: throw ApiException("PVID tidak valid: $it")
            }
            if (pvid != null) fields += M2Codec.encU32(0x000013, pvid)
            val comment = v["comment"].orEmpty()
            if (comment.isNotBlank()) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            addRow(client, 16, 2, fields, "port bridge") {
                it.long(0x000003) == ifaceId && it.long(0x000004) == bridgeId
            }
        } }

    suspend fun updateBridgePort(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "bridge", "pvid", "comment")
            var fields = ByteArray(0)
            var bridgeId: Long? = null
            var pvid: Long? = null
            val comment = v["comment"]
            v["bridge"]?.takeIf { it.isNotBlank() }?.let {
                bridgeId = ifaceRowId(client, it.trim())
                fields += M2Codec.encU32(0x000004, bridgeId!!)
            }
            v["pvid"]?.takeIf { it.isNotBlank() }?.let {
                pvid = it.trim().toLongOrNull()?.takeIf { p -> p in 1..4094 }
                    ?: throw ApiException("PVID tidak valid: $it")
                fields += M2Codec.encU32(0x000013, pvid!!)
            }
            if (comment != null) fields += M2Codec.encStr(M2Codec.STD_COMMENT, comment)
            if (fields.isEmpty()) return@synchronized
            setFields(client, 16, 2, rowId(id), fields, "port bridge") { r ->
                (bridgeId == null || r.long(0x000004) == bridgeId) &&
                    (pvid == null || r.long(0x000013) == pvid) &&
                    (comment == null || r.str(M2Codec.STD_COMMENT).orEmpty() == comment)
            }
        } }

    // ------------------------------------------------------------------
    // DNS static [14,1] (v6; oracle 7.25 menunjuk [14,3] — peta field
    // sama persis dengan baris baca probe6 di [14,1]) + pengaturan
    // DNS [14,2] via CMD_SET (peta oracle cocok dengan peta baca).
    // ------------------------------------------------------------------

    suspend fun addDnsStatic(client: WinboxClient, v: Map<String, String>): Long =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "address", "ttl")
            val name = v["name"].orEmpty().trim().ifBlank {
                throw ApiException("Nama wajib diisi")
            }
            val addr = ipToBe32(v["address"].orEmpty().trim().ifBlank {
                throw ApiException("Alamat IP wajib diisi")
            })
            var fields = M2Codec.encStr(0x000001, name) +
                M2Codec.encU32(0x000002, 1L) + M2Codec.encU32(0x000005, addr)
            val ttl = v["ttl"]?.takeIf { it.isNotBlank() }?.let {
                parseDurationSeconds(it.trim())
            }
            if (ttl != null) fields += M2Codec.encU32(0x000004, ttl)
            addRow(client, 14, 1, fields, "entri DNS static") {
                it.str(0x000001) == name && it.long(0x000005) == addr
            }
        } }

    suspend fun updateDnsStatic(client: WinboxClient, id: String, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "name", "address", "ttl")
            var fields = ByteArray(0)
            var name: String? = null
            var addr: Long? = null
            var ttl: Long? = null
            v["name"]?.takeIf { it.isNotBlank() }?.let {
                name = it.trim()
                fields += M2Codec.encStr(0x000001, name!!)
            }
            v["address"]?.takeIf { it.isNotBlank() }?.let {
                addr = ipToBe32(it.trim())
                fields += M2Codec.encU32(0x000005, addr!!)
            }
            v["ttl"]?.takeIf { it.isNotBlank() }?.let {
                ttl = parseDurationSeconds(it.trim())
                fields += M2Codec.encU32(0x000004, ttl!!)
            }
            if (fields.isEmpty()) return@synchronized
            setFields(client, 14, 1, rowId(id), fields, "entri DNS static") { r ->
                (name == null || r.str(0x000001) == name) &&
                    (addr == null || r.long(0x000005) == addr) &&
                    (ttl == null || r.long(0x000004) == ttl)
            }
        } }

    /** Pengaturan DNS [14,2] (singleton): allow-remote f3, cache-size f4, cache-max-ttl f6. */
    suspend fun updateDnsSettings(client: WinboxClient, v: Map<String, String>) =
        withContext(Dispatchers.IO) { synchronized(client) {
            rejectUnmapped(v, "allow-remote-requests", "cache-size", "cache-max-ttl")
            var fields = ByteArray(0)
            var allow: Boolean? = null
            var size: Long? = null
            var maxTtl: Long? = null
            v["allow-remote-requests"]?.takeIf { it.equals("yes", true) || it.equals("no", true) }?.let {
                allow = it.equals("yes", true)
                fields += M2Codec.encBool(0x000003, allow!!)
            }
            v["cache-size"]?.takeIf { it.isNotBlank() }?.let {
                size = it.trim().toLongOrNull()?.takeIf { n -> n > 0 }
                    ?: throw ApiException("Cache size tidak valid: $it")
                fields += M2Codec.encU32(0x000004, size!!)
            }
            v["cache-max-ttl"]?.takeIf { it.isNotBlank() }?.let {
                maxTtl = parseDurationSeconds(it.trim())
                fields += M2Codec.encU32(0x000006, maxTtl!!)
            }
            if (fields.isEmpty()) return@synchronized
            setSingletonFields(client, 14, 2, fields, "pengaturan DNS") { r ->
                (allow == null || r.bool(0x000003) == allow) &&
                    (size == null || r.long(0x000004) == size) &&
                    (maxTtl == null || r.long(0x000006) == maxTtl)
            }
        } }

    // ------------------------------------------------------------------
    // Identity [24,1] — CMD_SET field 12 (terbukti m2ir 7.25).
    // ------------------------------------------------------------------

    suspend fun setIdentity(client: WinboxClient, name: String) =
        withContext(Dispatchers.IO) { synchronized(client) {
            val clean = name.trim()
            if (clean.isEmpty()) throw ApiException("Nama router tidak boleh kosong")
            setSingletonFields(client, 24, 1, M2Codec.encStr(12, clean), "identity") { r ->
                r.str(12) == clean
            }
        } }
}
