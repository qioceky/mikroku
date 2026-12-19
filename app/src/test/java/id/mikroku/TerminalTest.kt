package id.mikroku

import id.mikroku.ui.VtEmulator
import id.mikroku.winbox.M2Codec
import id.mikroku.winbox.M2Row
import id.mikroku.winbox.MeptyProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parser VT terminal + pengkodean pesan mepty sesuai dokumentasi protokol. */
class TerminalTest {

    private fun VtEmulator.text(): List<String> =
        snapshotLines().map { line -> line.joinToString("") { it.ch.toString() }.trimEnd() }

    private fun VtEmulator.feedText(s: String) = feed(s.toByteArray(Charsets.UTF_8))

    // ---------------- VT emulator ----------------

    @Test
    fun teksDanBarisBaru() {
        val vt = VtEmulator(20, 5)
        vt.feedText("halo\r\ndunia")
        assertEquals(listOf("halo", "dunia"), vt.text().take(2))
        assertEquals(5, vt.cursorX)
        assertEquals(1, vt.cursorY)
    }

    @Test
    fun crMenimpaBaris() {
        val vt = VtEmulator(20, 5)
        vt.feedText("abcdef\rXY")
        assertEquals("XYcdef", vt.text()[0])
    }

    @Test
    fun warnaSgrDanBold() {
        val vt = VtEmulator(20, 5)
        vt.feedText("\u001B[1;31mmerah\u001B[0mbiasa")
        val line = vt.snapshotLines()[0]
        assertEquals(1, line[0].fg)
        assertTrue(line[0].bold)
        assertEquals(-1, line[5].fg)
        assertTrue(!line[5].bold)
    }

    @Test
    fun warna256DanLatar() {
        val vt = VtEmulator(20, 5)
        vt.feedText("\u001B[38;5;196;48;5;240mX")
        val cell = vt.snapshotLines()[0][0]
        assertEquals(196, cell.fg)
        assertEquals(240, cell.bg)
    }

    @Test
    fun gerakKursorCup() {
        val vt = VtEmulator(20, 5)
        vt.feedText("\u001B[3;5HX")
        assertEquals(5, vt.cursorX) // kursor sesudah X di kolom 6 (indeks 5)
        assertEquals(2, vt.cursorY)
        assertEquals("    X", vt.text()[2])
    }

    @Test
    fun hapusBarisDanLayar() {
        val vt = VtEmulator(20, 5)
        vt.feedText("abcdef\r\u001B[K")
        assertEquals("", vt.text()[0])
        vt.feedText("satu\r\ndua\u001B[2J\u001B[Htiga")
        assertEquals("tiga", vt.text()[0])
    }

    @Test
    fun escapeTakDikenalDiabaikan() {
        val vt = VtEmulator(20, 5)
        vt.feedText("\u001B[?25l\u001B]0;judul\u0007aman\u001B[999z!")
        assertEquals("aman!", vt.text()[0])
    }

    @Test
    fun gulirMasukRiwayat() {
        val vt = VtEmulator(10, 3)
        vt.feedText("a\r\nb\r\nc\r\nd\r\ne")
        val lines = vt.text()
        assertTrue(lines.contains("a"))
        assertTrue(lines.contains("e"))
        assertEquals(4, vt.cursorLineIndex())
    }

    @Test
    fun resizeMenjagaIsi() {
        val vt = VtEmulator(20, 5)
        vt.feedText("halo")
        vt.resize(10, 4)
        assertEquals(10, vt.cols)
        assertEquals(4, vt.rows)
        assertEquals("halo", vt.text()[0])
    }

    @Test
    fun utf8TerpotongAntarChunk() {
        val vt = VtEmulator(20, 5)
        val bytes = "é".toByteArray(Charsets.UTF_8)
        vt.feed(bytes.copyOfRange(0, 1))
        vt.feed(bytes.copyOfRange(1, bytes.size))
        assertEquals("é", vt.text()[0])
    }

    // ---------------- mepty protocol ----------------

    @Test
    fun loginTerencodeBenar() {
        val body = MeptyProtocol.buildLogin(
            sourceId = 429, reqId = 7, password = "rahasia", cols = 80, rows = 24
        )
        val row = M2Row(M2Codec.parse("M2".toByteArray() + body))
        assertEquals(listOf(76L), row.longs(M2Codec.SYS_TO))
        assertEquals(listOf(0L, 429L), row.longs(M2Codec.SYS_FROM))
        assertEquals(MeptyProtocol.CMD_LOGIN, row.int(M2Codec.SYS_CMD))
        assertEquals(7, row.int(M2Codec.SYS_REQID))
        assertEquals(80, row.int(MeptyProtocol.KEY_COLS))
        assertEquals(24, row.int(MeptyProtocol.KEY_ROWS))
        assertEquals("vt102", row.str(MeptyProtocol.KEY_TERM_TYPE))
        assertEquals("rahasia", row.str(MeptyProtocol.KEY_PASSWORD))
        val inner = row.bytes(MeptyProtocol.KEY_INNER)
        assertTrue(inner != null && inner.size >= 2 && inner[0] == 'M'.code.toByte())
    }

    @Test
    fun dataKetikanSesuaiContohProtokol() {
        // Contoh byte-level dari dokumentasi: ketikan 't', source 429,
        // sesi 28, penghitung 664.
        val body = MeptyProtocol.buildData(429, 28, 664, byteArrayOf('t'.code.toByte()))
        val expected = "0100ff8801004c0000000200ff88020000000000ad010000" +
            "03000008980200000100fe091c0700ff0867000a00020000310174"
        assertEquals(expected, body.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun ackTanpaData() {
        val body = MeptyProtocol.buildData(429, 28, 8192, null)
        val row = M2Row(M2Codec.parse("M2".toByteArray() + body))
        assertEquals(MeptyProtocol.CMD_DATA, row.int(M2Codec.SYS_CMD))
        assertEquals(28, row.int(MeptyProtocol.SESSION_ID))
        assertEquals(8192, row.int(MeptyProtocol.KEY_COUNTER))
        assertTrue(row.bytes(MeptyProtocol.KEY_DATA) == null)
    }
}
