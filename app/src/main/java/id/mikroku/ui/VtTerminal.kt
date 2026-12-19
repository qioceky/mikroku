package id.mikroku.ui

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction

/**
 * Emulator terminal VT102/ANSI sederhana, ditulis sendiri untuk
 * Terminal WinBox. Parser murni tanpa dependensi Android/Compose
 * agar bisa diuji unit di JVM.
 *
 * Didukung: teks tercetak, CR/LF/VT/FF/BS/TAB/BEL, CSI gerak kursor
 * (A B C D E F G H f d e ` a), hapus layar/baris (J K), SGR warna
 * dasar + terang + 256 warna (38;5/48;5) + bold, simpan/pulihkan
 * kursor (s u, ESC 7/8), daerah gulir (r), indeks ESC D/E/M,
 * reset ESC c. OSC dan urutan tak dikenal diabaikan aman.
 *
 * Warna sel disimpan sebagai indeks palet xterm 0–255, -1 = bawaan.
 */
class VtEmulator(colsIn: Int, rowsIn: Int, private val maxScrollback: Int = 1000) {

    data class Cell(val ch: Char = ' ', val fg: Int = -1, val bg: Int = -1, val bold: Boolean = false)

    var cols: Int = colsIn.coerceAtLeast(10)
        private set
    var rows: Int = rowsIn.coerceAtLeast(4)
        private set

    private val scrollback = ArrayDeque<MutableList<Cell>>()
    private val screen = ArrayList<MutableList<Cell>>()

    var cursorX = 0
        private set
    var cursorY = 0
        private set

    private var savedX = 0
    private var savedY = 0
    private var fg = -1
    private var bg = -1
    private var bold = false
    private var wrapPending = false
    private var scrollTop = 0
    private var scrollBottom = rows - 1

    private enum class State { GROUND, ESC, CSI, OSC, OSC_ESC, CHARSET }

    private var state = State.GROUND
    private val csiParams = StringBuilder()

    private val decoder: CharsetDecoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var leftover = ByteArray(0)

    init {
        repeat(rows) { screen.add(blankLine()) }
    }

    private fun blankLine(): MutableList<Cell> = MutableList(cols) { Cell(bg = bg) }

    /** Semua baris untuk dirender: riwayat gulir + layar aktif. */
    fun snapshotLines(): List<List<Cell>> = scrollback.map { it.toList() } + screen.map { it.toList() }

    /** Indeks baris kursor di dalam snapshotLines(). */
    fun cursorLineIndex(): Int = scrollback.size + cursorY

    fun clearAll() {
        scrollback.clear()
        for (i in screen.indices) screen[i] = MutableList(cols) { Cell() }
        cursorX = 0
        cursorY = 0
        wrapPending = false
    }

    fun resize(newCols: Int, newRows: Int) {
        val c = newCols.coerceAtLeast(10)
        val r = newRows.coerceAtLeast(4)
        if (c == cols && r == rows) return
        // Lebar: potong/panjangkan tiap baris (riwayat ikut agar rata).
        for (line in scrollback) fitWidth(line, c)
        for (line in screen) fitWidth(line, c)
        cols = c
        // Tinggi: baris berlebih naik ke riwayat, kekurangan ditambah.
        while (screen.size > r) {
            scrollback.addLast(screen.removeAt(0))
            if (cursorY > 0) cursorY--
        }
        while (screen.size < r) screen.add(MutableList(cols) { Cell() })
        rows = r
        trimScrollback()
        scrollTop = 0
        scrollBottom = rows - 1
        cursorX = cursorX.coerceIn(0, cols - 1)
        cursorY = cursorY.coerceIn(0, rows - 1)
        wrapPending = false
    }

    private fun fitWidth(line: MutableList<Cell>, width: Int) {
        while (line.size > width) line.removeAt(line.size - 1)
        while (line.size < width) line.add(Cell())
    }

    private fun trimScrollback() {
        while (scrollback.size > maxScrollback) scrollback.removeFirst()
    }

    /** Umpankan byte output terminal (UTF-8, boleh terpotong di tengah). */
    fun feed(data: ByteArray) {
        if (data.isEmpty()) return
        val bytes = leftover + data
        val inBuf = ByteBuffer.wrap(bytes)
        val outBuf = CharBuffer.allocate(bytes.size + 2)
        decoder.decode(inBuf, outBuf, false)
        leftover = ByteArray(inBuf.remaining()).also { inBuf.get(it) }
        outBuf.flip()
        while (outBuf.hasRemaining()) feedChar(outBuf.get())
    }

    private fun feedChar(ch: Char) {
        when (state) {
            State.GROUND -> ground(ch)
            State.ESC -> escape(ch)
            State.CSI -> csi(ch)
            State.OSC -> {
                if (ch == '\u0007') state = State.GROUND
                else if (ch == '\u001B') state = State.OSC_ESC
            }
            State.OSC_ESC -> state = State.GROUND
            State.CHARSET -> state = State.GROUND
        }
    }

    private fun ground(ch: Char) {
        when (ch) {
            '\u001B' -> state = State.ESC
            '\r' -> { cursorX = 0; wrapPending = false }
            '\n', '\u000B', '\u000C' -> lineFeed()
            '\b' -> { if (cursorX > 0) cursorX--; wrapPending = false }
            '\t' -> {
                wrapPending = false
                cursorX = minOf(((cursorX / 8) + 1) * 8, cols - 1)
            }
            '\u0007' -> Unit // BEL: diam saja
            else -> if (ch >= ' ' && ch != '\u007F') putChar(ch)
        }
    }

    private fun escape(ch: Char) {
        state = State.GROUND
        when (ch) {
            '[' -> { state = State.CSI; csiParams.setLength(0) }
            ']' -> state = State.OSC
            '(', ')', '*', '+' -> state = State.CHARSET
            '7' -> { savedX = cursorX; savedY = cursorY }
            '8' -> { cursorX = savedX.coerceIn(0, cols - 1); cursorY = savedY.coerceIn(0, rows - 1) }
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'M' -> reverseIndex()
            'c' -> fullReset()
            else -> Unit // urutan escape lain diabaikan
        }
    }

    private fun csi(ch: Char) {
        when {
            ch in '0'..'9' || ch == ';' || ch == '?' || ch == '>' || ch == '!' || ch == ' ' ->
                csiParams.append(ch)
            ch in '@'..'~' -> {
                state = State.GROUND
                dispatchCsi(ch, csiParams.toString())
            }
            else -> state = State.GROUND // rusak: kembali aman
        }
    }

    private fun params(raw: String): List<Int> =
        raw.trimStart('?', '>', '!', ' ').split(';').map { it.toIntOrNull() ?: 0 }

    private fun dispatchCsi(final: Char, raw: String) {
        val p = params(raw)
        fun arg(i: Int, default: Int): Int = p.getOrElse(i) { 0 }.let { if (it == 0) default else it }
        wrapPending = false
        when (final) {
            'A' -> cursorY = (cursorY - arg(0, 1)).coerceAtLeast(0)
            'B', 'e' -> cursorY = (cursorY + arg(0, 1)).coerceAtMost(rows - 1)
            'C', 'a' -> cursorX = (cursorX + arg(0, 1)).coerceAtMost(cols - 1)
            'D' -> cursorX = (cursorX - arg(0, 1)).coerceAtLeast(0)
            'E' -> { cursorY = (cursorY + arg(0, 1)).coerceAtMost(rows - 1); cursorX = 0 }
            'F' -> { cursorY = (cursorY - arg(0, 1)).coerceAtLeast(0); cursorX = 0 }
            'G', '`' -> cursorX = (arg(0, 1) - 1).coerceIn(0, cols - 1)
            'd' -> cursorY = (arg(0, 1) - 1).coerceIn(0, rows - 1)
            'H', 'f' -> {
                cursorY = (arg(0, 1) - 1).coerceIn(0, rows - 1)
                cursorX = (arg(1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> eraseDisplay(p.getOrElse(0) { 0 })
            'K' -> eraseLine(p.getOrElse(0) { 0 })
            'L' -> insertLines(arg(0, 1))
            'M' -> deleteLines(arg(0, 1))
            'P' -> deleteChars(arg(0, 1))
            '@' -> insertChars(arg(0, 1))
            'S' -> repeat(arg(0, 1)) { scrollUp() }
            'T' -> repeat(arg(0, 1)) { scrollDown() }
            'X' -> eraseChars(arg(0, 1))
            'm' -> applySgr(if (raw.isBlank()) listOf(0) else p)
            'r' -> {
                val top = (arg(0, 1) - 1).coerceIn(0, rows - 1)
                val bottom = (if (p.size > 1 && p[1] > 0) p[1] - 1 else rows - 1)
                    .coerceIn(top, rows - 1)
                scrollTop = top
                scrollBottom = bottom
                cursorX = 0
                cursorY = 0
            }
            's' -> { savedX = cursorX; savedY = cursorY }
            'u' -> { cursorX = savedX.coerceIn(0, cols - 1); cursorY = savedY.coerceIn(0, rows - 1) }
            else -> Unit // mode privat & lain-lain diabaikan
        }
    }

    private fun applySgr(p: List<Int>) {
        var i = 0
        while (i < p.size) {
            when (val code = p[i]) {
                0 -> { fg = -1; bg = -1; bold = false }
                1 -> bold = true
                22 -> bold = false
                in 30..37 -> fg = code - 30
                39 -> fg = -1
                in 40..47 -> bg = code - 40
                49 -> bg = -1
                in 90..97 -> fg = code - 90 + 8
                in 100..107 -> bg = code - 100 + 8
                38, 48 -> {
                    // 38;5;n (256 warna) — 38;2;r;g;b dilewati aman.
                    if (i + 2 < p.size && p[i + 1] == 5) {
                        if (code == 38) fg = p[i + 2].coerceIn(0, 255)
                        else bg = p[i + 2].coerceIn(0, 255)
                        i += 2
                    } else if (i + 4 < p.size && p[i + 1] == 2) {
                        i += 4
                    }
                }
                else -> Unit
            }
            i++
        }
    }

    private fun putChar(ch: Char) {
        if (wrapPending) {
            cursorX = 0
            lineFeed()
            wrapPending = false
        }
        screen[cursorY][cursorX] = Cell(ch, fg, bg, bold)
        if (cursorX >= cols - 1) wrapPending = true else cursorX++
    }

    private fun lineFeed() {
        wrapPending = false
        if (cursorY == scrollBottom) scrollUp()
        else if (cursorY < rows - 1) cursorY++
    }

    private fun reverseIndex() {
        wrapPending = false
        if (cursorY == scrollTop) scrollDown()
        else if (cursorY > 0) cursorY--
    }

    private fun scrollUp() {
        val removed = screen.removeAt(scrollTop)
        if (scrollTop == 0) {
            scrollback.addLast(removed)
            trimScrollback()
        }
        screen.add(scrollBottom, blankLine())
    }

    private fun scrollDown() {
        screen.removeAt(scrollBottom)
        screen.add(scrollTop, blankLine())
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseLine(0)
                for (y in cursorY + 1 until rows) screen[y] = blankLine()
            }
            1 -> {
                eraseLine(1)
                for (y in 0 until cursorY) screen[y] = blankLine()
            }
            2, 3 -> {
                if (mode == 3) scrollback.clear()
                for (y in screen.indices) screen[y] = blankLine()
            }
        }
    }

    private fun eraseLine(mode: Int) {
        val line = screen[cursorY]
        val range = when (mode) {
            1 -> 0..cursorX
            2 -> line.indices
            else -> cursorX until cols
        }
        for (x in range) if (x in line.indices) line[x] = Cell(bg = bg)
    }

    private fun eraseChars(n: Int) {
        val line = screen[cursorY]
        for (x in cursorX until minOf(cols, cursorX + n)) line[x] = Cell(bg = bg)
    }

    private fun insertChars(n: Int) {
        val line = screen[cursorY]
        repeat(n.coerceAtMost(cols - cursorX)) {
            line.removeAt(cols - 1)
            line.add(cursorX, Cell(bg = bg))
        }
    }

    private fun deleteChars(n: Int) {
        val line = screen[cursorY]
        repeat(n.coerceAtMost(cols - cursorX)) {
            line.removeAt(cursorX)
            line.add(Cell(bg = bg))
        }
    }

    private fun insertLines(n: Int) {
        if (cursorY < scrollTop || cursorY > scrollBottom) return
        repeat(n.coerceAtMost(scrollBottom - cursorY + 1)) {
            screen.removeAt(scrollBottom)
            screen.add(cursorY, blankLine())
        }
    }

    private fun deleteLines(n: Int) {
        if (cursorY < scrollTop || cursorY > scrollBottom) return
        repeat(n.coerceAtMost(scrollBottom - cursorY + 1)) {
            screen.removeAt(cursorY)
            screen.add(scrollBottom, blankLine())
        }
    }

    private fun fullReset() {
        fg = -1
        bg = -1
        bold = false
        scrollTop = 0
        scrollBottom = rows - 1
        clearAll()
    }
}
