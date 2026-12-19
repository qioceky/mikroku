package id.mikroku.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.data.MonitorRepo
import id.mikroku.data.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TermBg = Color(0xFF141310)
private val TermFg = Color(0xFFE8E6D9)
private val TermCursorBg = Color(0xFFFFD02E)
private val TermCursorFg = Color(0xFF161616)

/** Warna palet xterm 0–255. */
private fun termColor(index: Int, bold: Boolean): Color {
    if (index < 0) return TermFg
    val i = if (bold && index in 0..7) index + 8 else index
    val base = listOf(
        0xFF3A3A3A, 0xFFFF5A5A, 0xFF2FBF71, 0xFFFFD02E,
        0xFF5AA2FF, 0xFFC792EA, 0xFF4FD8D8, 0xFFE8E6D9,
        0xFF8A8778, 0xFFFF8A8A, 0xFF6FE3A5, 0xFFFFE066,
        0xFF8FBEFF, 0xFFE0B0FF, 0xFF8FF0F0, 0xFFFFFFFF
    )
    if (i < 16) return Color(base[i])
    if (i < 232) {
        val v = i - 16
        fun level(n: Int) = if (n == 0) 0 else 55 + n * 40
        return Color(
            level(v / 36), level((v / 6) % 6), level(v % 6)
        )
    }
    val gray = 8 + (i - 232) * 10
    return Color(gray, gray, gray)
}

private fun renderLine(
    line: List<VtEmulator.Cell>,
    cursorX: Int?
): AnnotatedString = buildAnnotatedString {
    var runStart = 0
    fun styleOf(cell: VtEmulator.Cell, isCursor: Boolean): SpanStyle =
        if (isCursor) {
            SpanStyle(color = TermCursorFg, background = TermCursorBg, fontWeight = FontWeight.Bold)
        } else {
            SpanStyle(
                color = termColor(cell.fg, cell.bold),
                background = if (cell.bg >= 0) termColor(cell.bg, false) else Color.Transparent,
                fontWeight = if (cell.bold) FontWeight.Bold else FontWeight.Normal
            )
        }
    var i = 1
    while (i <= line.size) {
        val boundary = i == line.size ||
            styleOf(line[i], i == cursorX) != styleOf(line[runStart], runStart == cursorX)
        if (boundary) {
            val text = buildString { for (j in runStart until i) append(line[j].ch) }
            withStyle(styleOf(line[runStart], runStart == cursorX)) { append(text) }
            runStart = i
        }
        i++
    }
    if (line.isEmpty()) append(" ")
}

/**
 * Terminal WinBox: sesi CLI RouterOS asli lewat handler mepty di
 * koneksi 8291 tersendiri (termasuk lewat Remote via SSH).
 * Hanya profil metode WinBox; profil API diarahkan ke Konsol API.
 */
@Composable
fun TerminalScreen(manager: SessionManager, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val emulator = remember { VtEmulator(80, 24) }
    var version by remember { mutableIntStateOf(0) }
    var session by remember { mutableStateOf<MonitorRepo.TerminalSession?>(null) }
    var status by remember { mutableStateOf("Belum tersambung") }
    var error by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf(false) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val charWidthPx = remember {
        measurer.measure(
            "MMMMMMMMMM",
            style = androidx.compose.ui.text.TextStyle(
                fontFamily = FontFamily.Monospace, fontSize = 12.sp
            )
        ).size.width / 10f
    }
    val lineHeightPx = with(density) { 15.sp.toPx() }

    fun measuredColsRows(): Pair<Int, Int> {
        if (boxSize.width <= 0 || charWidthPx <= 0f) return 80 to 24
        val cols = (boxSize.width / charWidthPx).toInt().coerceIn(20, 240)
        val rows = (boxSize.height / lineHeightPx).toInt().coerceIn(6, 80)
        return cols to rows
    }

    fun sendBytes(bytes: ByteArray) {
        val s = session ?: return
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(s.terminal) { s.terminal.sendInput(bytes) }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    error = friendlyError(e)
                    status = "Terputus"
                }
            }
        }
    }

    fun disconnect() {
        val s = session
        session = null
        status = "Terputus"
        if (s != null) scope.launch(Dispatchers.IO) { s.close() }
    }

    fun connect() {
        if (connecting || session != null) return
        val (cols, rows) = measuredColsRows()
        emulator.resize(cols, rows)
        connecting = true
        error = null
        status = "Menyambungkan…"
        scope.launch {
            try {
                val s = manager.openTerminal(cols, rows)
                session = s
                status = "Terhubung"
                version++
            } catch (e: Exception) {
                error = friendlyError(e)
                status = "Gagal tersambung"
            }
            connecting = false
        }
    }

    // Pembaca output: satu-satunya pembaca sesi terminal.
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            while (isActive && session === s) {
                try {
                    val data = s.terminal.readOutput(250)
                    if (data.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            emulator.feed(data)
                            version++
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        if (session === s) {
                            error = friendlyError(e)
                            status = "Terputus"
                            session = null
                        }
                    }
                    s.close()
                    break
                }
            }
        }
    }

    // Ukuran kotak berubah (rotasi/keyboard): sesuaikan emulator +
    // beri tahu router, diberi jeda agar tidak membanjiri sesi.
    LaunchedEffect(boxSize, session) {
        if (boxSize == IntSize.Zero) return@LaunchedEffect
        delay(300)
        val (cols, rows) = measuredColsRows()
        if (cols != emulator.cols || rows != emulator.rows) {
            emulator.resize(cols, rows)
            version++
            val s = session
            if (s != null) {
                withContext(Dispatchers.IO) {
                    synchronized(s.terminal) { s.terminal.resize(cols, rows) }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { session?.close() }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.semantics { contentDescription = "Kembali" }) {
                NeoIconButton(Fa.ARROW_LEFT) { onBack() }
            }
            Text(
                "Terminal", fontWeight = FontWeight.Black, fontSize = 17.sp,
                modifier = Modifier.weight(1f).padding(start = 10.dp)
            )
            Text(status, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Terminal memberi kuasa CLI penuh sesuai policy user router ini — " +
                "perintah langsung dijalankan. Isi terminal tidak dicatat aplikasi.",
            color = Muted, fontSize = 12.sp
        )
        Spacer(Modifier.height(10.dp))

        if (!manager.isWinbox) {
            NeoCard(fill = MikroBlue) {
                Text("Terminal hanya lewat WinBox", fontWeight = FontWeight.Black, fontSize = 15.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Profil ini memakai metode API/API-SSL. Untuk perintah mentah " +
                        "pakai Menu → Konsol API, atau ubah metode profil ini menjadi WinBox.",
                    fontSize = 13.sp
                )
            }
            return@Column
        }

        error?.let {
            NeoCard(fill = MikroRed) {
                Text(it, color = Color(0xFF161616), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(10.dp))
        }

        // Area terminal
        val focusRequester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val listState = rememberLazyListState()
        val lines = remember(version) {
            val all = emulator.snapshotLines()
            val cursorLine = emulator.cursorLineIndex()
            var last = all.lastIndex
            while (last > cursorLine && all[last].all { it.ch == ' ' && it.bg < 0 }) last--
            all.subList(0, last + 1)
        }
        LaunchedEffect(version) {
            if (lines.isNotEmpty()) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val nearBottom = visible.isEmpty() ||
                    visible.last().index >= lines.size - 3
                if (nearBottom) listState.scrollToItem(lines.lastIndex)
            }
        }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(TermBg)
                .border(2.5.dp, Ink, RoundedCornerShape(12.dp))
                .clickable {
                    focusRequester.requestFocus()
                    keyboard?.show()
                }
                .semantics { contentDescription = "Area terminal, ketuk untuk mengetik" }
                .padding(8.dp)
                .onSizeChanged { boxSize = it }
        ) {
            if (session == null && !connecting) {
                Text(
                    "Belum tersambung. Ketuk Buka Terminal untuk membuka sesi CLI router.",
                    color = TermFg, fontFamily = FontFamily.Monospace, fontSize = 12.sp
                )
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(lines) { index, line ->
                        val cursorX = if (session != null && index == emulator.cursorLineIndex()) {
                            emulator.cursorX
                        } else {
                            null
                        }
                        Text(
                            renderLine(line, cursorX),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            softWrap = false
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        if (session == null) {
            NeoButton(
                if (connecting) "Menyambungkan…" else "Buka Terminal",
                fill = MikroYellow, textColor = Color(0xFF161616),
                enabled = !connecting
            ) { connect() }
        } else {
            // Baris tombol khusus
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TermKey("Tab", "Tab pelengkapan") { sendBytes(byteArrayOf(0x09)) }
                TermKey("Ctrl+C", "Ctrl C, hentikan perintah") { sendBytes(byteArrayOf(0x03)) }
                TermKey("Ctrl+D", "Ctrl D, akhir masukan") { sendBytes(byteArrayOf(0x04)) }
                TermKey("Esc", "Escape") { sendBytes(byteArrayOf(0x1B)) }
                TermKey("↑", "Panah atas, perintah sebelumnya") {
                    sendBytes(byteArrayOf(0x1B, '['.code.toByte(), 'A'.code.toByte()))
                }
                TermKey("↓", "Panah bawah, perintah berikutnya") {
                    sendBytes(byteArrayOf(0x1B, '['.code.toByte(), 'B'.code.toByte()))
                }
                TermKey("←", "Panah kiri") {
                    sendBytes(byteArrayOf(0x1B, '['.code.toByte(), 'D'.code.toByte()))
                }
                TermKey("→", "Panah kanan") {
                    sendBytes(byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte()))
                }
                TermKey("Bersihkan", "Bersihkan layar terminal") {
                    emulator.clearAll()
                    version++
                }
                TermKey("Putuskan", "Putuskan sesi terminal") { disconnect() }
            }
        }

        // Penangkap ketikan keyboard: nilai sentinel dua spasi, selisihnya
        // diteruskan ke PTY (tambah = ketikan, kurang = hapus).
        var fieldValue by remember {
            mutableStateOf(TextFieldValue("  ", TextRange(2)))
        }
        BasicTextField(
            value = fieldValue,
            onValueChange = { new ->
                val old = fieldValue.text
                when {
                    new.text.length > old.length -> {
                        val added = new.text.substring(old.length)
                        sendBytes(
                            added.replace("\n", "\r").toByteArray(Charsets.UTF_8)
                        )
                    }
                    new.text.length < old.length -> {
                        repeat(old.length - new.text.length) {
                            sendBytes(byteArrayOf(0x7F))
                        }
                    }
                }
                fieldValue = TextFieldValue("  ", TextRange(2))
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .alpha(0f)
                .focusRequester(focusRequester)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val bytes = when {
                        event.isCtrlPressed && event.key == Key.C -> byteArrayOf(0x03)
                        event.isCtrlPressed && event.key == Key.D -> byteArrayOf(0x04)
                        event.key == Key.Tab -> byteArrayOf(0x09)
                        event.key == Key.Escape -> byteArrayOf(0x1B)
                        event.key == Key.DirectionUp ->
                            byteArrayOf(0x1B, '['.code.toByte(), 'A'.code.toByte())
                        event.key == Key.DirectionDown ->
                            byteArrayOf(0x1B, '['.code.toByte(), 'B'.code.toByte())
                        event.key == Key.DirectionLeft ->
                            byteArrayOf(0x1B, '['.code.toByte(), 'D'.code.toByte())
                        event.key == Key.DirectionRight ->
                            byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte())
                        else -> null
                    }
                    if (bytes != null) {
                        sendBytes(bytes)
                        true
                    } else {
                        false
                    }
                }
                .semantics { contentDescription = "Masukan terminal" },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii
            ),
            singleLine = true
        )
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun TermKey(label: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CardFill)
            .border(2.dp, Ink, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontWeight = FontWeight.Black, fontSize = 13.sp)
    }
}
