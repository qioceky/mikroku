package id.mikroku.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.api.ApiTrapException
import id.mikroku.data.DashboardData
import id.mikroku.data.InterfaceData
import id.mikroku.data.MonitorRepo
import id.mikroku.data.RouterProfile
import id.mikroku.data.SessionManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun RouterDetailScreen(
    profile: RouterProfile,
    onBack: () -> Unit,
    onFingerprintLearned: (String) -> Unit,
    onSshFingerprintLearned: (String) -> Unit = {},
    onSshTunnelFingerprintLearned: (String) -> Unit = {}
) {
    val manager = remember(profile.id) {
        SessionManager(
            profile, onFingerprintLearned, onSshFingerprintLearned,
            onSshTunnelFingerprintLearned
        )
    }
    var connected by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var connectAttempt by remember { mutableStateOf(0) }
    var tab by remember { mutableStateOf(0) } // 0 dashboard, 1 interface, 2 menu
    var section by remember { mutableStateOf<String?>(null) } // sub-layar dari menu
    var menuQuery by remember { mutableStateOf("") } // kata kunci Cari fitur (state di header)

    LaunchedEffect(profile.id, connectAttempt) {
        connectError = null
        connected = false
        try {
            manager.warmUp()
            connected = true
        } catch (e: Exception) {
            connectError = friendlyError(e)
        }
    }
    DisposableEffect(manager) {
        onDispose { manager.close() }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        if (section != null && connected && connectError == null) {
            // Di dalam sub-layar cukup SATU header (milik sub-layar itu) —
            // header router tidak ditumpuk di atasnya.
            NetworkSectionScreen(section!!, manager) { section = null }
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            NeoIconButton(Fa.ARROW_LEFT) { onBack() }
            Column(Modifier.padding(start = 10.dp)) {
                Text(profile.name, fontWeight = FontWeight.Black, fontSize = 16.sp)
                Text("${profile.host}:${profile.port}", color = Muted, fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(12.dp))

        when {
            connectError != null -> {
                NeoCard(fill = MikroRed) {
                    Text("Tidak bisa tersambung", color = Color.White, fontWeight = FontWeight.Black, fontSize = 16.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(connectError ?: "", color = Color.White, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Periksa: HP satu jaringan dengan router, service API aktif (IP → Services), user punya policy api, alamat/port benar.",
                        color = Color.White, fontSize = 12.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
                NeoButton("Coba Lagi", fill = CardFill) { connectAttempt++ }
            }
            !connected -> Text("Menyambungkan ke ${profile.host}…", fontWeight = FontWeight.Bold)
            else -> {
                Column(Modifier.fillMaxSize()) {
                    // Kolom pencarian tab Menu tinggal di AREA HEADER yang diam
                    // ini — di luar konten tab yang bergeser & beranimasi —
                    // jadi posisinya menempel, tidak pernah ikut scroll.
                    if (tab == 2) {
                        MenuSearchBar(menuQuery) { menuQuery = it }
                    }
                    Box(Modifier.weight(1f)) {
                    // Konten mengalir DI BELAKANG navbar mengambang (sekeliling
                    // pil transparan); ruang aman item terakhir dari contentPadding.
                    Box(Modifier.fillMaxSize()) {
                        // Pindah tab dianimasikan: konten baru geser + pudar masuk.
                        AnimatedContent(
                            targetState = tab,
                            transitionSpec = {
                                val fwd = targetState >= initialState
                                (fadeIn(tween(220)) + slideInHorizontally(tween(220)) { if (fwd) it / 5 else -it / 5 }) togetherWith
                                    (fadeOut(tween(160)) + slideOutHorizontally(tween(160)) { if (fwd) -it / 5 else it / 5 })
                            },
                            label = "tabContent"
                        ) { t ->
                            when (t) {
                                0 -> DashboardTab(manager, profile)
                                1 -> InterfacesTab(manager)
                                else -> NetworkMenuGrid(menuQuery) { section = it }
                            }
                        }
                    }
                    FloatingNavBar(
                        tab = tab,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                    ) { tab = it }
                    }
                }
            }
        }
    }
}

/** Navbar mengambang di bawah layar: pil neobrutal berisi 3 tab utama. */
@Composable
private fun FloatingNavBar(tab: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    Box(modifier.padding(end = 4.dp, bottom = 4.dp)) {
        Box(
            Modifier
                .matchParentSize()
                .offset(x = 4.dp, y = 4.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Shadow)
        )
        Row(
            Modifier
                .clip(RoundedCornerShape(22.dp))
                .background(CardFill)
                .border(2.5.dp, Ink, RoundedCornerShape(22.dp))
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            NavBarItem(Fa.GAUGE, "Dashboard", tab == 0) { onSelect(0) }
            NavBarItem(Fa.NETWORK_WIRED, "Interface", tab == 1) { onSelect(1) }
            NavBarItem(Fa.GRIP, "Menu", tab == 2) { onSelect(2) }
        }
    }
}

@Composable
private fun NavBarItem(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    // Sorotan kuning berpindah lembut antar tombol (tidak nyala-mati kaku).
    val bg by animateColorAsState(
        if (active) MikroYellow else Color.Transparent,
        animationSpec = tween(250),
        label = "navBg"
    )
    Column(
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 18.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        FaIcon(icon, size = 17.sp)
        Text(label, fontWeight = FontWeight.Black, fontSize = 11.sp)
    }
}

@Composable
private fun DashboardTab(manager: SessionManager, profile: RouterProfile) {
    var data by remember { mutableStateOf<DashboardData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmReboot by remember { mutableStateOf(false) }
    var rebootMsg by remember { mutableStateOf<String?>(null) }
    val cpuHist = remember { mutableStateListOf<Float>() }
    val ramHist = remember { mutableStateListOf<Float>() }

    LaunchedEffect(manager) {
        while (isActive) {
            try {
                val d = manager.fetchDashboard()
                data = d
                error = null
                d.cpuLoad?.let { v ->
                    cpuHist.add(v.toFloat())
                    if (cpuHist.size > 30) cpuHist.removeAt(0)
                }
                if (d.freeMemory != null && d.totalMemory != null && d.totalMemory > 0) {
                    ramHist.add((100 - d.freeMemory * 100 / d.totalMemory).toFloat())
                    if (ramHist.size > 30) ramHist.removeAt(0)
                }
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(5_000)
        }
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 100.dp)
    ) {
        if (data != null && error != null) {
            item {
                Text(
                    "⚠ $error — menyambung ulang otomatis…",
                    color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold
                )
            }
        }
        item {
            val d = data
            if (d == null) {
                Text(if (error != null) "Gagal memuat: $error" else "Memuat data router…", fontWeight = FontWeight.Bold)
            } else {
                NeoCard {
                    Row {
                        StatusDot(true, Modifier.padding(top = 5.dp, end = 8.dp))
                        Column {
                            Text(d.identity, fontWeight = FontWeight.Black, fontSize = 18.sp)
                            Text("${d.boardName} • RouterOS ${d.version}", color = Muted, fontSize = 12.sp)
                            Text("Jam router: ${d.clockTime} • ${d.clockDate}", color = Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        if (data != null) {
            val d = data!!
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard("CPU", d.cpuLoad?.let { "$it%" } ?: "-", Modifier.weight(1f), d.cpuLoad)
                    val usedPct = if (d.freeMemory != null && d.totalMemory != null && d.totalMemory > 0)
                        (100 - d.freeMemory * 100 / d.totalMemory).toInt() else null
                    StatCard(
                        "RAM TERPAKAI",
                        usedPct?.let { "$it%" } ?: "-",
                        Modifier.weight(1f), usedPct
                    )
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    NeoCard(Modifier.weight(1f)) {
                        Text("RAM BEBAS", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                        Text(
                            if (d.freeMemory != null && d.totalMemory != null)
                                "${formatBytes(d.freeMemory)} / ${formatBytes(d.totalMemory)}" else "-",
                            fontWeight = FontWeight.Black, fontSize = 15.sp
                        )
                    }
                    NeoCard(Modifier.weight(1f)) {
                        Text("UPTIME", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                        Text(d.uptime, fontWeight = FontWeight.Black, fontSize = 15.sp)
                    }
                }
            }
            if (d.hotspotActive != null || d.leaseCount != null) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StatCard("SESI HOTSPOT", d.hotspotActive?.toString() ?: "-", Modifier.weight(1f), null)
                        StatCard("LEASE DHCP", d.leaseCount?.toString() ?: "-", Modifier.weight(1f), null)
                    }
                }
            }
            if (cpuHist.size > 1 || ramHist.size > 1) {
                item {
                    NeoCard {
                        Text("AKTIVITAS • 30 SAMPEL TERAKHIR", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                        if (cpuHist.size > 1) {
                            Spacer(Modifier.height(8.dp))
                            Text("CPU ${d.cpuLoad?.let { "$it%" } ?: ""}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MikroGreen)
                            Sparkline(cpuHist.toList(), MikroGreen, maxValue = 100f)
                        }
                        if (ramHist.size > 1) {
                            Spacer(Modifier.height(8.dp))
                            val usedPct = if (d.freeMemory != null && d.totalMemory != null && d.totalMemory > 0)
                                (100 - d.freeMemory * 100 / d.totalMemory).toInt() else null
                            Text("RAM ${usedPct?.let { "$it%" } ?: ""}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFB47600))
                            Sparkline(ramHist.toList(), Color(0xFFB47600), maxValue = 100f)
                        }
                    }
                }
            }
            if (d.temperature != null || d.voltage != null) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        NeoCard(Modifier.weight(1f)) {
                            Text("SUHU", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                            Text(d.temperature?.let { "$it °C" } ?: "-", fontWeight = FontWeight.Black, fontSize = 15.sp)
                        }
                        NeoCard(Modifier.weight(1f)) {
                            Text("TEGANGAN", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                            Text(d.voltage?.let { "$it V" } ?: "-", fontWeight = FontWeight.Black, fontSize = 15.sp)
                        }
                    }
                }
            }
        }
        if (data != null && data!!.internetStates.isNotEmpty()) {
            val d = data!!
            item {
                NeoCard {
                    Text("INTERNET DETECT", fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
                    Spacer(Modifier.height(6.dp))
                    for ((iface, state) in d.internetStates) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            Text(iface, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            val (label, color) = when (state) {
                                "internet" -> "INTERNET" to MikroGreen
                                "wan" -> "WAN" to MikroYellow
                                "lan" -> "LAN" to Muted
                                "no-link" -> "TIDAK ADA LINK" to MikroRed
                                else -> state.uppercase() to Muted
                            }
                            Text(label, fontWeight = FontWeight.Black, fontSize = 11.sp, color = color)
                        }
                    }
                    Text(
                        "Deteksi otomatis RouterOS per interface. Atur di Menu → Alat → Internet Detect.",
                        color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
        item {
            Spacer(Modifier.height(2.dp))
            rebootMsg?.let { Text(it, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
            if (!confirmReboot) {
                NeoButton("Reboot Router", fill = MikroRed, textColor = Color.White) { confirmReboot = true }
            } else {
                NeoCard(fill = MikroRed) {
                    Text(
                        "Yakin reboot ${profile.name}? Semua koneksi lewat router ini akan putus sampai router menyala lagi.",
                        color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeoButton("Batal", Modifier.weight(1f), fill = CardFill) { confirmReboot = false }
                    NeoButton("Ya, Reboot", Modifier.weight(1f), fill = MikroRed, textColor = Color.White) {
                        confirmReboot = false
                        if (manager.isWinbox) {
                            rebootMsg = "Reboot belum tersedia lewat WinBox — gunakan metode API/API-SSL."
                        } else {
                            rebootMsg = "Perintah reboot terkirim…"
                            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                try {
                                    MonitorRepo.reboot(manager.client())
                                } catch (e: Exception) {
                                    // Router menutup koneksi saat reboot — itu tanda berhasil, bukan gagal.
                                    // Polling berikutnya menyambung ulang sendiri setelah router menyala.
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier, percent: Int?) {
    // Nilai persen dianimasikan supaya perubahan antar-polling mengalir,
    // tidak melompat. Teks nilai ikut angka animasi bila formatnya persen.
    val animPercent by androidx.compose.animation.core.animateIntAsState(
        targetValue = percent ?: 0,
        animationSpec = androidx.compose.animation.core.tween(650),
        label = "statPercent"
    )
    val shownValue = if (percent != null && value.endsWith("%")) "$animPercent%" else value
    NeoCard(modifier) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.Black, color = Muted)
        Text(shownValue, fontWeight = FontWeight.Black, fontSize = 22.sp)
        if (percent != null) {
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .border(2.dp, Ink, RoundedCornerShape(99.dp))
                    .background(CardFill)
            ) {
                val barColor = when {
                    animPercent >= 85 -> MikroRed
                    animPercent >= 60 -> MikroYellow
                    else -> MikroGreen
                }
                Box(
                    Modifier
                        .fillMaxWidth(animPercent.coerceIn(0, 100) / 100f)
                        .height(10.dp)
                        .background(barColor)
                )
            }
        }
    }
}

@Composable
private fun InterfacesTab(manager: SessionManager) {
    var ifaces by remember { mutableStateOf<List<InterfaceData>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    val prev = remember { mutableStateMapOf<String, Pair<Long, Long>>() } // name -> (rx, tx)
    val prevTime = remember { mutableStateOf(0L) }
    val rates = remember { mutableStateMapOf<String, Pair<Double, Double>>() }
    val history = remember { mutableStateListOf<Double>() } // total rx rate untuk spark
    val histMap = remember { mutableStateMapOf<String, List<Float>>() } // trafik per interface

    LaunchedEffect(manager) {
        while (isActive) {
            try {
                val now = System.currentTimeMillis()
                val list = manager.fetchInterfaces()
                val last = prevTime.value
                if (last > 0) {
                    val dt = (now - last) / 1000.0
                    if (dt > 0) {
                        var totalRx = 0.0
                        list.forEach { f ->
                            val p = prev[f.name]
                            if (p != null) {
                                val rxRate = (f.rxBytes - p.first).coerceAtLeast(0) / dt
                                val txRate = (f.txBytes - p.second).coerceAtLeast(0) / dt
                                rates[f.name] = rxRate to txRate
                                if (f.running) totalRx += rxRate
                                val h = (histMap[f.name] ?: emptyList()) + (rxRate + txRate).toFloat()
                                histMap[f.name] = if (h.size > 20) h.drop(h.size - 20) else h
                            }
                        }
                        history.add(totalRx)
                        if (history.size > 24) history.removeAt(0)
                    }
                }
                prev.clear()
                list.forEach { prev[it.name] = it.rxBytes to it.txBytes }
                prevTime.value = now
                ifaces = list
                error = null
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            delay(2_000)
        }
    }

    Column {
        Text("Diperbarui tiap 2 detik", color = Muted, fontSize = 12.sp)
        if (history.size > 1) {
            Spacer(Modifier.height(8.dp))
            SparkBars(history.toList())
        }
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text("Gagal memuat interface: $it", color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 100.dp)
        ) {
            items(ifaces, key = { it.name }) { f ->
                val r = rates[f.name]
                NeoCard {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Row {
                                StatusDot(f.running && !f.disabled, Modifier.padding(top = 4.dp, end = 7.dp))
                                Text(f.name, fontWeight = FontWeight.Black, fontSize = 15.sp)
                            }
                            val sub = buildString {
                                if (f.type.isNotBlank()) append(f.type)
                                if (f.comment.isNotBlank()) append(" • ${f.comment}")
                                if (f.disabled) append(" • nonaktif")
                            }
                            if (sub.isNotBlank()) Text(sub, color = Muted, fontSize = 12.sp)
                            f.ipAddresses.forEach { Text(it, color = Muted, fontSize = 12.sp) }
                            Text("Total ↓ ${formatBytes(f.rxBytes)} • ↑ ${formatBytes(f.txBytes)}", color = Muted, fontSize = 11.sp)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("↓ ${formatRate(r?.first ?: 0.0)}", color = MikroGreen, fontWeight = FontWeight.Black, fontSize = 13.sp)
                            Text("↑ ${formatRate(r?.second ?: 0.0)}", color = Color(0xFFB47600), fontWeight = FontWeight.Black, fontSize = 13.sp)
                        }
                    }
                    val h = histMap[f.name]
                    if (h != null && h.size > 1) {
                        Spacer(Modifier.height(8.dp))
                        Sparkline(h, MikroGreen)
                        Text("grafik trafik ↓+↑ • 20 sampel terakhir", color = Muted, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}

/** Ubah pesan error teknis menjadi Bahasa Indonesia yang ramah. */
fun friendlyError(e: Exception): String {
    val raw = e.message ?: return "Terjadi kesalahan tak dikenal"
    if (raw.contains("not enough permissions", ignoreCase = true)) {
        return "Izin kurang: user API ini tidak punya policy yang dibutuhkan (write/test). " +
            "Untuk fitur ubah data & tools, buat user dengan policy read,write,api,test."
    }
    if (e is ApiTrapException) return e.trapMessage
    val msg = raw
    // Pesan "belum tersedia lewat WinBox" mengandung kata API-SSL — jangan
    // sampai tertelan cabang TLS di bawah (bug lapangan v1.6.1).
    if (msg.contains("lewat WinBox", ignoreCase = true)) return msg
    if (msg.contains("Sidik jari", ignoreCase = true)) return msg
    if (msg.contains("dari sisi VPS", ignoreCase = true)) return msg
    // Pesan penyiapan API-SSL mengandung kata SSL — jangan sampai tertelan
    // cabang TLS di bawah (audit v1.8.4, C3): instruksi "tunggu 1-2 menit"
    // dan nama service-nya harus sampai ke pengguna apa adanya.
    if (msg.contains("service api-ssl", ignoreCase = true) ||
        msg.contains("Siapkan API-SSL", ignoreCase = true) ||
        msg.contains("api-ssl ke default", ignoreCase = true)) return msg
    if (msg.contains("SSL", ignoreCase = true) || msg.contains("handshake", ignoreCase = true)) {
        return "Jabat tangan TLS (API-SSL) ditolak router. Sambung lewat API 8728, lalu " +
            "jalankan Menu → Alat → Siapkan API-SSL (memasang sertifikat + memulai ulang " +
            "service-nya), kemudian sambung ulang via 8729. Bila masih gagal setelah itu, " +
            "kirim screenshot-nya — jangan menyerah dulu."
    }
    return when {
        msg.contains("Broken pipe", ignoreCase = true) ||
            msg.contains("Connection reset", ignoreCase = true) ||
            msg.contains("Koneksi terputus", ignoreCase = true) ||
            msg.contains("Koneksi ditutup", ignoreCase = true) ->
            "Koneksi ke router terputus"
        // Timeout WinBox membawa [pid,handler] — berguna untuk diagnosis,
        // jadi tampilkan apa adanya (audit v1.8.4, C4).
        msg.contains("WinBox [", ignoreCase = true) -> msg
        msg.contains("timed out", ignoreCase = true) ||
            msg.contains("timeout", ignoreCase = true) ->
            "Router tidak merespons (timeout)"
        msg.contains("failed to connect", ignoreCase = true) ||
            msg.contains("Connection refused", ignoreCase = true) ->
            "Tidak bisa menjangkau router — periksa WiFi dan service API"
        else -> msg
    }
}

@Composable
private fun SparkBars(values: List<Double>) {
    val max = (values.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
    Row(
        Modifier.fillMaxWidth().height(34.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        values.forEach { v ->
            val frac = (v / max).toFloat().coerceIn(0.05f, 1f)
            Box(
                Modifier
                    .weight(1f)
                    .height((34 * frac).dp)
                    .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                    .background(MikroGreen)
                    .border(1.5.dp, Ink, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
            )
        }
    }
}
