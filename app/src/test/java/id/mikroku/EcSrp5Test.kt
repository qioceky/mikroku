package id.mikroku

import id.mikroku.winbox.EcSrp5
import id.mikroku.winbox.M2Codec
import id.mikroku.winbox.M2Row
import id.mikroku.winbox.WinboxClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Uji kripto WinBox (EC-SRP5 + frame M2) terhadap vektor yang dihasilkan
 * probe Python MikroKu (winbox_probe4.py) — probe itu sendiri terverifikasi
 * bit-per-bit terhadap referensi MIT subixonfire/winbox-terminal-protocol
 * dan terbukti di hardware nyata. Fungsi murni, tanpa Android.
 */
class EcSrp5Test {

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun aesFips197() {
        val key = ByteArray(16) { it.toByte() }
        val pt = hex("00112233445566778899aabbccddeeff")
        val ct = EcSrp5.aesCbcEncrypt(key, ByteArray(16), pt)
        assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", ct.toHex())
        assertArrayEquals(pt, EcSrp5.aesCbcDecrypt(key, ByteArray(16), ct))
    }

    @Test
    fun kunciPublikDariPrivat() {
        val priv = ByteArray(32) { (it + 1).toByte() }
        val (x, parity) = EcSrp5.genPublicKey(priv)
        assertEquals(
            "718f0034ba92aade2eb5495170db6aa13f5d8c29f2c575942eb2d6390788a50a",
            x.toHex()
        )
        assertEquals(1, parity)
    }

    @Test
    fun validatorDanRedp1() {
        val salt = ByteArray(16) { it.toByte() }
        val i = EcSrp5.genPasswordValidatorPriv("admin", "password", salt)
        assertEquals(
            "0c0eadcc13c3f87d6b989c1a86068a1fbec92587f71853b097441e9cba147721",
            i.toHex()
        )
        val (xGamma, _) = EcSrp5.genPublicKey(i)
        assertEquals(
            "401c36021104e49ff1d9f6918051da87b6efb2131d7df184e2c385eb9f62a7da",
            xGamma.toHex()
        )
        val v = EcSrp5.redp1(xGamma, 1)
        assertEquals(
            "368537ad02a0e9a7743479aeba83d5cc4525c5fc8b716f0331ffa8ac153bc592",
            "%064x".format(v.x)
        )
        assertEquals(
            "3aa190b0baac51d96d7453fc469dcf800e99b33af52d4ebf2363e9b39e816351",
            "%064x".format(v.y)
        )
    }

    @Test
    fun srpPenuhSisiKlien() {
        val privA = ByteArray(32) { (it + 1).toByte() }
        val (xA, _) = EcSrp5.genPublicKey(privA)
        val xB = hex("2d9050e8cc86428ec8e8ec6513ce4190f609f6e085faa97103091651baa1a671")
        val salt = ByteArray(16) { it.toByte() }
        val i = EcSrp5.genPasswordValidatorPriv("admin", "password", salt)
        val (xGamma, _) = EcSrp5.genPublicKey(i)
        val v = EcSrp5.redp1(xGamma, 1)
        val wB = EcSrp5.ptAdd(EcSrp5.liftX(BigInteger(1, xB), 0), v)!!
        val j = EcSrp5.sha256(xA + xB)
        assertEquals(
            "c055d19bdb7a5b341db29cb8b30abb2f46dac54d1cf3f33fdb7c7e7aac642bab",
            j.toHex()
        )
        val scalar = BigInteger(1, i).multiply(BigInteger(1, j))
            .add(BigInteger(1, privA)).mod(EcSrp5.R)
        val (z, _) = EcSrp5.toMontgomery(EcSrp5.ptMul(scalar, wB)!!)
        assertEquals(
            "784a6498cc216931d48a3a02f36a66fb1ba49ea4a796abf92af219dbf9e758e4",
            z.toHex()
        )
        val secret = EcSrp5.sha256(z)
        assertEquals(
            "a2bc27c25d79cd61ce69fef6a3ffd23826d4dce57fb29d12510331f121e3f0f8",
            secret.toHex()
        )
        val cc = EcSrp5.sha256(j + z)
        assertEquals(
            "3c78ccfe89c2e17444bbfd05971c689a89aaa3604722ae17de29d6167da76177",
            cc.toHex()
        )
        val scc = EcSrp5.sha256(j + cc + z)
        assertEquals(
            "eb2a87e81d3ee4f906d57cec79623bf39b9501ed6fc97de88c572296f567599e",
            scc.toHex()
        )
        val keys = EcSrp5.genStreamKeys(secret)
        assertEquals("550101142377aa2501dcd64eabe4beb0", keys.sendAes.toHex())
        assertEquals("b37aeb4ff58963944083ec9127e1eb53", keys.recvAes.toHex())
        assertEquals("e33f694bda528a44aca583cfd101f76abb6439fb", keys.sendHmac.toHex())
        assertEquals("1d0f36064b19c2cc36f6df1d56f7a8e5f3f71c55", keys.recvHmac.toHex())
    }

    @Test
    fun frameEnkripsiDekripsi() {
        val secret = hex("a2bc27c25d79cd61ce69fef6a3ffd23826d4dce57fb29d12510331f121e3f0f8")
        val keys = EcSrp5.genStreamKeys(secret)
        val msg = hex("4d320100ff88020018000000020000000600ff0907")
        val iv = ByteArray(16) { (it + 16).toByte() }
        val wire = WinboxClient.encryptFrame(keys, msg, iv)
        assertEquals(
            "42060030101112131415161718191a1b1c1d1e1f5295333033de5feb17f05639bdbe41bdd0ba87511bbb44a2ccf5b6d52df601f8f6225a2221d22be2c55ccdee4250a3a5",
            wire.toHex()
        )
        val extracted = WinboxClient.tryExtractFrame(wire)
        assertNotNull(extracted)
        val (assembled, consumed) = extracted!!
        assertEquals(wire.size, consumed)
        // Kunci kirim dipakai dua arah di uji ini (pasangan simetris).
        val back = WinboxClient.decryptAssembled(
            EcSrp5.StreamKeys(keys.sendAes, keys.sendAes, keys.sendHmac, keys.sendHmac),
            assembled
        )
        assertArrayEquals(msg, back)
    }

    @Test
    fun codecParseDanEncode() {
        val msg = hex("4d320100ff88020018000000020000000600ff0907")
        val row = M2Row(M2Codec.parse(msg))
        assertEquals(listOf(24L, 2L), row.longs(M2Codec.SYS_TO))
        assertEquals(7, row.int(M2Codec.SYS_REQID))

        val built = "M2".toByteArray() +
            M2Codec.encU32Array(M2Codec.SYS_TO, listOf(24, 2)) +
            M2Codec.encU8(M2Codec.SYS_REQID, 7)
        assertArrayEquals(msg, built)
    }

    @Test
    fun frameChunk255DiUjungBufferBelumUtuh() {
        // Frame >255 byte: chunk pertama 0xFF, chunk kedua 0xFF, lalu sisa.
        val payload = ByteArray(600) { (it % 251).toByte() }
        val wire = mutableListOf<Byte>()
        var rest = payload
        var tag = 0x06
        while (rest.isNotEmpty()) {
            val n = minOf(0xFF, rest.size)
            wire.add(n.toByte()); wire.add(tag.toByte())
            rest.copyOf(n).forEach { wire.add(it) }
            rest = rest.copyOfRange(n, rest.size)
            tag = 0xFF
        }
        val full = wire.toByteArray()
        // Buffer terpotong tepat setelah chunk 0xFF pertama (2 + 255 byte):
        // belum utuh, harus null (regresi audit 2026-12-02).
        assertEquals(null, WinboxClient.tryExtractFrame(full.copyOf(2 + 255)))
        // Buffer utuh: frame terekstrak penuh.
        val got = WinboxClient.tryExtractFrame(full)
        assertTrue(got != null)
        assertArrayEquals(payload, got!!.first)
        assertEquals(full.size, got.second)
    }

    @Test
    fun codecTipeGandaSatuKunci() {
        // Kunci 0x01001e muncul sebagai u8 lalu string (terlihat di lapangan).
        val body = byteArrayOf(0x1E, 0x00, 0x01, 0x09, 0x01) +
            M2Codec.encStr(0x01001E, "ether")
        val row = M2Row(M2Codec.parse("M2".toByteArray() + body))
        assertEquals(1L, row.long(0x01001E))
        assertEquals("ether", row.str(0x01001E))
        assertTrue(row.has(0x01001E))
    }
}
