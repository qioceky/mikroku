package id.mikroku.winbox

import id.mikroku.api.ApiException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Autentikasi EC-SRP5 protokol WinBox (RouterOS >= 6.43) + derivasi kunci sesi.
 *
 * Port Kotlin dari probe Python MikroKu (winbox_probe*.py) yang sudah
 * terverifikasi bit-per-bit terhadap implementasi referensi open-source
 * subixonfire/winbox-terminal-protocol (MIT) dan terbukti di hardware nyata
 * (OmniTIK 5 ac, RouterOS 6.47.10). Kurva: Curve25519 dalam bentuk
 * Weierstrass, aritmetika affine BigInteger.
 *
 * Password tidak pernah dikirim mentah: yang dipertukarkan hanya kunci
 * publik efemeral dan konfirmasi SHA-256 turunan rahasia bersama.
 */
object EcSrp5 {

    private val P = BigInteger(
        "7fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffed", 16
    )
    internal val R = BigInteger(
        "1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16
    )
    private val MONT_A = BigInteger.valueOf(486662)
    private val A_COEF = BigInteger(
        "2aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa984914a144", 16
    )
    private val CONV_FROM_M: BigInteger = MONT_A.multiply(BigInteger.valueOf(3).modInverse(P)).mod(P)
    private val CONV_TO_M: BigInteger = P.subtract(CONV_FROM_M)

    internal class Pt(val x: BigInteger, val y: BigInteger)

    private val G: Pt by lazy { liftX(BigInteger.valueOf(9), 0)!! }

    // ------------------------------------------------------------------
    // Aritmetika kurva
    // ------------------------------------------------------------------

    /** Akar kuadrat modular (Tonelli-Shanks); null bila bukan residu kuadratik. */
    internal fun modSqrt(aIn: BigInteger): BigInteger? {
        val a = aIn.mod(P)
        if (a.signum() == 0) return BigInteger.ZERO
        val pm1 = P.subtract(BigInteger.ONE)
        if (a.modPow(pm1.divide(BigInteger.TWO), P) != BigInteger.ONE) return null
        var q = pm1
        var s = 0
        while (!q.testBit(0)) {
            q = q.shiftRight(1)
            s++
        }
        if (s == 1) return a.modPow(P.add(BigInteger.ONE).divide(BigInteger.valueOf(4)), P)
        var z = BigInteger.TWO
        while (z.modPow(pm1.divide(BigInteger.TWO), P) != pm1) z = z.add(BigInteger.ONE)
        var c = z.modPow(q, P)
        var x = a.modPow(q.add(BigInteger.ONE).divide(BigInteger.TWO), P)
        var t = a.modPow(q, P)
        var m = s
        while (t != BigInteger.ONE) {
            var i = 1
            var tt = t.multiply(t).mod(P)
            while (tt != BigInteger.ONE) {
                tt = tt.multiply(tt).mod(P)
                i++
            }
            val b = c.modPow(BigInteger.ONE.shiftLeft(m - i - 1), P)
            x = x.multiply(b).mod(P)
            c = b.multiply(b).mod(P)
            t = t.multiply(c).mod(P)
            m = i
        }
        return x
    }

    /** Montgomery x -> titik Weierstrass dengan paritas y tertentu, atau null. */
    internal fun liftX(xMontIn: BigInteger, parity: Int): Pt? {
        val xMont = xMontIn.mod(P)
        val y2 = xMont.pow(3).add(MONT_A.multiply(xMont.pow(2))).add(xMont).mod(P)
        var y = modSqrt(y2) ?: return null
        if ((if (y.testBit(0)) 1 else 0) != parity) y = P.subtract(y)
        return Pt(xMont.add(CONV_FROM_M).mod(P), y)
    }

    internal fun ptAdd(p1: Pt?, p2: Pt?): Pt? {
        if (p1 == null) return p2
        if (p2 == null) return p1
        if (p1.x == p2.x && p1.y.add(p2.y).mod(P).signum() == 0) return null
        val lam = if (p1.x == p2.x && p1.y == p2.y) {
            p1.x.multiply(p1.x).multiply(BigInteger.valueOf(3)).add(A_COEF)
                .multiply(p1.y.multiply(BigInteger.TWO).modInverse(P)).mod(P)
        } else {
            p2.y.subtract(p1.y)
                .multiply(p2.x.subtract(p1.x).mod(P).modInverse(P)).mod(P)
        }
        val x3 = lam.multiply(lam).subtract(p1.x).subtract(p2.x).mod(P)
        val y3 = lam.multiply(p1.x.subtract(x3)).subtract(p1.y).mod(P)
        return Pt(x3, y3)
    }

    internal fun ptMul(kIn: BigInteger, pt: Pt): Pt? {
        var k = kIn
        var result: Pt? = null
        var addend: Pt? = pt
        while (k.signum() > 0) {
            if (k.testBit(0)) result = ptAdd(result, addend)
            addend = ptAdd(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    internal fun toMontgomery(pt: Pt): Pair<ByteArray, Int> {
        val xm = pt.x.add(CONV_TO_M).mod(P)
        return toBytes32(xm) to (if (pt.y.testBit(0)) 1 else 0)
    }

    internal fun toBytes32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val srcPos = maxOf(0, raw.size - 32)
        val len = minOf(32, raw.size)
        System.arraycopy(raw, srcPos, out, 32 - len, len)
        return out
    }

    // ------------------------------------------------------------------
    // SRP
    // ------------------------------------------------------------------

    /** Kunci publik dari kunci privat 32 byte: (x Montgomery 32B, paritas). */
    fun genPublicKey(priv: ByteArray): Pair<ByteArray, Int> {
        val pt = ptMul(BigInteger(1, priv), G)
            ?: throw ApiException("Kunci privat menghasilkan titik tak hingga")
        return toMontgomery(pt)
    }

    /** Hash-to-curve ala referensi (redp1). */
    internal fun redp1(xBytes: ByteArray, parity: Int): Pt {
        var x = sha256(xBytes)
        while (true) {
            val x2 = sha256(x)
            val pt = liftX(BigInteger(1, x2), parity)
            if (pt != null) return pt
            x = toBytes32(BigInteger(1, x).add(BigInteger.ONE))
        }
    }

    internal fun genPasswordValidatorPriv(username: String, password: String, salt: ByteArray): ByteArray =
        sha256(salt + sha256("$username:$password".toByteArray(Charsets.UTF_8)))

    internal fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    internal fun hmacSha1(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(msg)
    }

    private fun hkdfCustom(message: ByteArray): ByteArray {
        val h1 = hmacSha1(ByteArray(0x40), message)
        var h2 = ByteArray(0)
        var res = ByteArray(0)
        for (i in 0 until 2) {
            h2 = hmacSha1(h1, h2 + byteArrayOf((i + 1).toByte()))
            res += h2
        }
        return res.copyOf(0x24)
    }

    class StreamKeys(
        val sendAes: ByteArray,
        val recvAes: ByteArray,
        val sendHmac: ByteArray,
        val recvHmac: ByteArray
    )

    /** Derivasi kunci sesi sisi klien dari rahasia bersama (SHA-256(z)). */
    internal fun genStreamKeys(secret: ByteArray): StreamKeys {
        val magicSend =
            "On the client side, this is the send key; on the server side, it is the receive key."
                .toByteArray(Charsets.US_ASCII)
        val magicRecv =
            "On the client side, this is the receive key; on the server side, it is the send key."
                .toByteArray(Charsets.US_ASCII)
        fun derive(magic: ByteArray): ByteArray {
            val material = secret + ByteArray(40) + magic + ByteArray(40) { 0xF2.toByte() }
            val h = MessageDigest.getInstance("SHA-1").digest(material).copyOf(16)
            return hkdfCustom(h)
        }
        val send = derive(magicSend)
        val recv = derive(magicRecv)
        return StreamKeys(
            sendAes = send.copyOfRange(0, 16),
            recvAes = recv.copyOfRange(0, 16),
            sendHmac = send.copyOfRange(16, 36),
            recvHmac = recv.copyOfRange(16, 36)
        )
    }

    // ------------------------------------------------------------------
    // AES-128-CBC (tanpa padding; padding protokol ditangani lapisan frame)
    // ------------------------------------------------------------------

    internal fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    internal fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    // ------------------------------------------------------------------
    // Handshake
    // ------------------------------------------------------------------

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw ApiException("Koneksi ditutup router di tengah proses login WinBox")
            off += r
        }
        return buf
    }

    /**
     * Jalankan handshake EC-SRP5 di atas soket yang sudah tersambung.
     * Mengembalikan kunci sesi; melempar ApiException bila gagal
     * (termasuk username/password salah).
     */
    fun authenticate(input: InputStream, output: OutputStream, username: String, password: String): StreamKeys {
        val random = SecureRandom()
        // Tahap 1: kirim kunci publik klien
        val sA = ByteArray(32).also { random.nextBytes(it) }
        val (xWA, parityA) = genPublicKey(sA)
        val hello = username.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + xWA +
            byteArrayOf(parityA.toByte())
        output.write(byteArrayOf(hello.size.toByte(), 0x06) + hello)
        output.flush()

        // Challenge server: [len][0x06][pub 32][paritas][salt 16] = 49 byte isi
        val header = readFully(input, 2)
        val respLen = header[0].toInt() and 0xFF
        val respTag = header[1].toInt() and 0xFF
        if (respTag != 0x06) {
            throw ApiException(
                "Respons port ini bukan EC-SRP5 (tag 0x${respTag.toString(16)}) — " +
                    "pastikan port WinBox dan RouterOS >= 6.43"
            )
        }
        if (respLen != 49) throw ApiException("Ukuran challenge WinBox $respLen byte (diharapkan 49)")
        val resp = readFully(input, respLen)
        val xWB = resp.copyOfRange(0, 32)
        val parityB = resp[32].toInt() and 0xFF
        val salt = resp.copyOfRange(33, 49)

        // Tahap 2: rahasia bersama + konfirmasi
        val i = genPasswordValidatorPriv(username, password, salt)
        val (xGamma, _) = genPublicKey(i)
        val v = redp1(xGamma, 1)
        val wB0 = liftX(BigInteger(1, xWB), parityB)
            ?: throw ApiException("Kunci publik server tidak valid di kurva")
        val wB = ptAdd(wB0, v) ?: throw ApiException("Titik SRP server tak hingga")
        val j = sha256(xWA + xWB)
        val scalar = BigInteger(1, i).multiply(BigInteger(1, j))
            .add(BigInteger(1, sA)).mod(R)
        val pt = ptMul(scalar, wB) ?: throw ApiException("Titik rahasia bersama tak hingga")
        val (z, _) = toMontgomery(pt)
        val secret = sha256(z)
        val clientCc = sha256(j + z)
        output.write(byteArrayOf(clientCc.size.toByte(), 0x06) + clientCc)
        output.flush()

        val serverHeader = readFully(input, 2)
        val serverLen = serverHeader[0].toInt() and 0xFF
        val serverResp = readFully(input, serverLen)
        val expected = sha256(j + clientCc + z)
        if (!serverResp.contentEquals(expected)) {
            throw ApiException("Login WinBox gagal — user/password router salah")
        }
        return genStreamKeys(secret)
    }
}
