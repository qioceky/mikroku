package id.mikroku.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.data.ConnMethod
import id.mikroku.data.RemoteVpsRepo
import id.mikroku.data.RouterProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pandu Remote VPS: pasang server L2TP/IPsec di VPS pengguna lewat SSH,
 * lalu tampilkan perintah MikroTik siap-tempel (atau terapkan langsung
 * lewat API) dan buat profil Remote otomatis. Tanpa WireGuard — akses
 * dari HP memakai Remote via SSH yang sudah ada.
 */
@Composable
fun RemoteVpsScreen(
    routers: List<RouterProfile>,
    onBack: () -> Unit,
    onCreateRemoteProfile: (RouterProfile) -> Boolean,
    onDeleteRemoteProfile: (String) -> Boolean
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Isi awal dari profil Remote yang sudah ada (bila pernah dibuat).
    val existingRemote = remember { routers.firstOrNull { it.viaSshTunnel } }
    var host by remember { mutableStateOf(existingRemote?.sshHost ?: "") }
    var port by remember { mutableStateOf((existingRemote?.sshPort ?: 22).toString()) }
    var user by remember { mutableStateOf(existingRemote?.sshUsername ?: "root") }
    var password by remember { mutableStateOf(existingRemote?.sshPassword ?: "") }
    var passwordVisible by remember { mutableStateOf(false) }

    var busy by remember { mutableStateOf<String?>(null) } // "pasang" / "status" / "terapkan"
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val progressLines = remember { mutableStateListOf<String>() }
    var stage by remember { mutableStateOf<String?>(null) }
    var credentials by remember { mutableStateOf<RemoteVpsRepo.VpsCredentials?>(null) }
    var credsVisible by remember { mutableStateOf(false) }
    var learnedFingerprint by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<RemoteVpsRepo.VpsStatus?>(null) }
    var confirmInstall by remember { mutableStateOf(false) }
    var confirmUninstall by remember { mutableStateOf(false) }
    var confirmRemoveRouter by remember { mutableStateOf(false) }
    var removePackages by remember { mutableStateOf(false) }
    // Bawaan mati: menghapus profil menghilangkan kredensial tersimpan,
    // jadi harus pilihan sadar pengguna, bukan bawaan.
    var deleteProfileOpt by remember { mutableStateOf(false) }
    val reportLines = remember { mutableStateListOf<Pair<Boolean, String>>() }
    var routerRemovalPending by remember { mutableStateOf(false) }
    var setupDone by remember { mutableStateOf(existingRemote != null) }
    var confirmApply by remember { mutableStateOf(false) }
    var applyTargetId by remember { mutableStateOf<String?>(null) }
    var applyResult by remember { mutableStateOf<String?>(null) }
    var profileAttempted by remember { mutableStateOf(false) }
    var infoExpanded by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    // Keadaan terpasang: profil Remote sudah ada → Cek Status jadi aksi
    // utama, penjelasan+peringatan menyusut (B2+B3). Sesudah uninstall
    // sukses kembali ke keadaan belum terpasang tanpa keluar layar.
    val alreadySetup = setupDone

    // B1: error tampil di atas → gulir ke atas; hasil lahir di bawah →
    // gulir ke kartu hasil sesudah Pasang/Cek Status selesai.
    LaunchedEffect(error) {
        if (error != null) scrollState.animateScrollTo(0)
    }
    LaunchedEffect(credentials, status) {
        if (credentials != null || status != null) {
            delay(80) // beri waktu kartu hasil terkomposisi
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    LaunchedEffect(reportLines.size, routerRemovalPending) {
        if (reportLines.isNotEmpty() || routerRemovalPending) {
            delay(80)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    val localProfiles = routers.filter { !it.viaSshTunnel }
    val applyTarget = localProfiles.firstOrNull { it.id == applyTargetId }

    fun expectedFingerprint(): String? =
        routers.firstOrNull {
            it.sshHost == host.trim() && it.sshTunnelFingerprint != null
        }?.sshTunnelFingerprint

    fun validateForm(): Boolean {
        error = when {
            host.isBlank() -> "Isi alamat VPS dulu (IP publik atau nama host)."
            port.toIntOrNull() == null || port.toInt() !in 1..65535 ->
                "Port SSH tidak valid — isi angka 1–65535 (bawaan 22)."
            user.isBlank() -> "Isi user SSH dulu (pemasangan butuh root)."
            password.isEmpty() -> "Isi password SSH dulu."
            else -> null
        }
        return error == null
    }

    /** Buat profil Remote otomatis sekali per sesi layar ini. */
    fun ensureRemoteProfile() {
        if (profileAttempted) return
        profileAttempted = true
        val profile = RouterProfile(
            name = "Remote via VPS",
            host = RemoteVpsRepo.ROUTER_TUNNEL_IP,
            port = 8291,
            useSsl = false,
            method = ConnMethod.WINBOX.name,
            username = applyTarget?.username ?: "admin",
            password = applyTarget?.password ?: "",
            note = "Router lewat VPS ${host.trim()} — dibuat Pandu Remote VPS",
            sshTunnel = true,
            sshHost = host.trim(),
            sshPort = port.toIntOrNull() ?: 22,
            sshUsername = user.trim(),
            sshPassword = password,
            sshTunnelFingerprint = learnedFingerprint ?: expectedFingerprint()
        )
        val created = onCreateRemoteProfile(profile)
        setupDone = true
        note = if (created) {
            "Profil \"Remote via VPS\" dibuat di tab TERSIMPAN (WinBox ke " +
                "${RemoteVpsRepo.ROUTER_TUNNEL_IP} lewat SSH). " +
                if (profile.password.isBlank()) {
                    "Password router belum terisi — isi lewat tombol Ubah pada profil itu di tab TERSIMPAN."
                } else {
                    "Kredensial router diambil dari profil \"${applyTarget?.name}\"."
                }
        } else {
            "Profil Remote untuk VPS ini sudah ada di tab TERSIMPAN — tidak dibuat ulang."
        }
    }

    fun runInstall() {
        if (!validateForm()) return
        busy = "pasang"
        error = null
        note = null
        applyResult = null
        progressLines.clear()
        stage = "Menyambung SSH ke VPS…"
        scope.launch {
            try {
                val scriptBytes = withContext(Dispatchers.IO) {
                    context.assets.open("remote-vps/install-l2tp-vps.sh").use { it.readBytes() }
                }
                val result = RemoteVpsRepo.install(
                    host = host,
                    port = port.toIntOrNull() ?: 22,
                    username = user,
                    password = password,
                    expectedFingerprint = expectedFingerprint(),
                    scriptBytes = scriptBytes
                ) { line ->
                    scope.launch(Dispatchers.Main) {
                        if (progressLines.size < 300) progressLines.add(line)
                        stage = stageLabel(line) ?: stage
                    }
                }
                credentials = result.credentials
                credsVisible = false
                learnedFingerprint = result.learnedFingerprint
                stage = "Pemasangan selesai"
                ensureRemoteProfile()
            } catch (e: Exception) {
                error = friendlyError(e)
                stage = null
            } finally {
                busy = null
            }
        }
    }

    fun runStatus() {
        if (!validateForm()) return
        busy = "status"
        error = null
        scope.launch {
            try {
                val result = RemoteVpsRepo.checkStatus(
                    host = host,
                    port = port.toIntOrNull() ?: 22,
                    username = user,
                    password = password,
                    expectedFingerprint = expectedFingerprint()
                )
                status = result
                if (result.learnedFingerprint != null) {
                    learnedFingerprint = result.learnedFingerprint
                }
                if (result.credentials != null && credentials == null) {
                    credentials = result.credentials
                    ensureRemoteProfile()
                }
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                busy = null
            }
        }
    }

    fun runApply() {
        val creds = credentials ?: return
        val target = applyTarget ?: return
        busy = "terapkan"
        error = null
        applyResult = null
        scope.launch {
            try {
                applyResult = RemoteVpsRepo.applyToRouter(target, host, creds)
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                busy = null
            }
        }
    }

    fun runUninstall() {
        if (!validateForm()) return
        busy = "uninstall"
        error = null
        note = null
        applyResult = null
        reportLines.clear()
        routerRemovalPending = false
        progressLines.clear()
        stage = "Menyambung SSH ke VPS…"
        scope.launch {
            try {
                val scriptBytes = withContext(Dispatchers.IO) {
                    context.assets.open("remote-vps/uninstall-l2tp-vps.sh")
                        .use { it.readBytes() }
                }
                val result = RemoteVpsRepo.uninstall(
                    host = host,
                    port = port.toIntOrNull() ?: 22,
                    username = user,
                    password = password,
                    expectedFingerprint = expectedFingerprint(),
                    scriptBytes = scriptBytes,
                    removePackages = removePackages
                ) { line ->
                    scope.launch(Dispatchers.Main) {
                        if (progressLines.size < 300) progressLines.add(line)
                        stage = stageLabel(line) ?: stage
                    }
                }
                if (result.learnedFingerprint != null) {
                    learnedFingerprint = result.learnedFingerprint
                }
                reportLines.add(
                    true to "VPS: server L2TP/IPsec di-uninstall — layanan mati, " +
                        "aturan firewall dan konfigurasi dihapus, port UDP " +
                        "500/4500/1701 tertutup."
                )
                result.backupDir?.let { dir ->
                    reportLines.add(true to "Konfigurasi lama dibackup ke $dir di VPS.")
                }
                if (removePackages) {
                    reportLines.add(
                        true to "Paket strongswan + xl2tpd dicopot dari VPS (ppp tetap)."
                    )
                }
                credentials = null
                credsVisible = false
                status = null
                if (deleteProfileOpt) {
                    val deleted = onDeleteRemoteProfile(host.trim())
                    reportLines.add(
                        deleted to if (deleted) {
                            "Profil Remote untuk VPS ini dihapus dari aplikasi."
                        } else {
                            "Profil Remote untuk VPS ini tidak ditemukan di aplikasi."
                        }
                    )
                }
                setupDone = false
                profileAttempted = false
                routerRemovalPending = true
                stage = "Uninstall selesai"
            } catch (e: Exception) {
                error = friendlyError(e)
                stage = null
            } finally {
                busy = null
            }
        }
    }

    fun runRemoveRouter() {
        val target = applyTarget ?: return
        busy = "hapusRouter"
        error = null
        scope.launch {
            try {
                val result = RemoteVpsRepo.removeFromRouter(target)
                reportLines.add(true to "Router: $result")
                routerRemovalPending = false
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                busy = null
            }
        }
    }

    @Composable
    fun InfoCards() {
            NeoCard {
                Text(
                    "Akses MikroTik dari mana saja lewat VPS milikmu",
                    fontWeight = FontWeight.Black, fontSize = 15.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "MikroKu memasang server L2TP/IPsec di VPS lewat SSH. MikroTik " +
                        "RouterOS v6 menyambung keluar ke VPS (boleh di belakang NAT/CGNAT) " +
                        "dan mendapat IP tunnel tetap ${RemoteVpsRepo.ROUTER_TUNNEL_IP}. " +
                        "Sesudah itu profil Remote via SSH menjangkau router dari jaringan " +
                        "mana pun, tanpa membuka port WinBox ke internet.",
                    fontSize = 13.sp, color = Muted
                )
            }
            Spacer(Modifier.height(12.dp))
            NeoCard(fill = MikroYellow) {
                Text(
                    "Sebelum memasang",
                    fontWeight = FontWeight.Black, fontSize = 14.sp,
                    color = Color(0xFF161616)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "• Butuh VPS Ubuntu/Debian dengan akses root SSH.\n" +
                        "• Buka port UDP 500 dan 4500 di firewall cloud VPS.\n" +
                        "• Konfigurasi VPN lama di VPS ditimpa (di-backup otomatis " +
                        "ke folder backup di VPS).\n" +
                        "• Satu MikroTik per VPS, khusus RouterOS v6.",
                    fontSize = 12.sp, color = Color(0xFF161616)
                )
            }
    }

    @Composable
    fun FormCard() {
            NeoCard {
                Text("VPS", fontWeight = FontWeight.Black, fontSize = 15.sp)
                Spacer(Modifier.height(10.dp))
                PanduField(
                    label = "Alamat VPS",
                    value = host, onValueChange = { host = it },
                    icon = Fa.SERVER, placeholder = "203.0.113.10",
                    keyboardType = KeyboardType.Uri
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        PanduField(
                            label = "Port SSH",
                            value = port, onValueChange = { port = it.filter { c -> c.isDigit() } },
                            icon = Fa.PLUG, placeholder = "22",
                            keyboardType = KeyboardType.Number
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        PanduField(
                            label = "User SSH",
                            value = user, onValueChange = { user = it },
                            icon = Fa.USER, placeholder = "root"
                        )
                    }
                }
                PanduField(
                    label = "Password SSH",
                    value = password, onValueChange = { password = it },
                    icon = Fa.LOCK,
                    visualTransformation = if (passwordVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    keyboardType = KeyboardType.Password,
                    trailingText = if (passwordVisible) "Tutup" else "Lihat",
                    onTrailing = { passwordVisible = !passwordVisible }
                )
                Spacer(Modifier.height(2.dp))
                if (alreadySetup) {
                    PanduButton(
                        text = if (busy == "status") "Mengecek…" else "Cek Status Remote",
                        fill = MikroYellow, textColor = Color(0xFF161616),
                        enabled = busy == null
                    ) { runStatus() }
                    Spacer(Modifier.height(10.dp))
                    PanduButton(
                        text = if (busy == "pasang") "Memasang…" else "Pasang Ulang",
                        fill = CardFill, textColor = Ink,
                        enabled = busy == null
                    ) {
                        if (validateForm()) confirmInstall = true
                    }
                    Spacer(Modifier.height(10.dp))
                    PanduButton(
                        text = if (busy == "uninstall") "Meng-uninstall…"
                        else "Uninstall dari VPS",
                        fill = CardFill, textColor = MikroRed,
                        enabled = busy == null
                    ) {
                        if (validateForm()) confirmUninstall = true
                    }
                } else {
                    PanduButton(
                        text = if (busy == "pasang") "Memasang…" else "Pasang di VPS",
                        fill = MikroYellow, textColor = Color(0xFF161616),
                        enabled = busy == null
                    ) {
                        if (validateForm()) confirmInstall = true
                    }
                    Spacer(Modifier.height(10.dp))
                    PanduButton(
                        text = if (busy == "status") "Mengecek…" else "Cek Status Remote",
                        fill = CardFill, textColor = Ink,
                        enabled = busy == null
                    ) { runStatus() }
                }
            }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Pandu Remote VPS", fontSize = 22.sp, fontWeight = FontWeight.Black)
            PanduIconButton(Fa.ARROW_LEFT, "Kembali") { onBack() }
        }
        Spacer(Modifier.height(14.dp))

        Column(
            Modifier
                .weight(1f)
                .imePadding()
                .verticalScroll(scrollState)
        ) {
            error?.let { err ->
                NeoCard(fill = MikroRed) {
                    Text(
                        err, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        color = Color(0xFF161616)
                    )
                }
            }
            note?.let { n ->
                NeoCard(fill = MikroBlue) {
                    Text(n, fontSize = 13.sp)
                }
            }
            if (error != null || note != null) Spacer(Modifier.height(12.dp))
            if (alreadySetup) {
                FormCard()
                Spacer(Modifier.height(12.dp))
                NeoCard(onClick = { infoExpanded = !infoExpanded }) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Tentang Pandu & peringatan pemasangan",
                            fontWeight = FontWeight.Bold, fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            if (infoExpanded) "Sembunyikan" else "Tampilkan",
                            fontWeight = FontWeight.Bold, fontSize = 12.sp, color = Muted
                        )
                    }
                }
                if (infoExpanded) {
                    Spacer(Modifier.height(12.dp))
                    InfoCards()
                }
            } else {
                InfoCards()
                Spacer(Modifier.height(12.dp))
                FormCard()
            }

            if (busy == "pasang" || busy == "uninstall" || progressLines.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (busy == "pasang" || busy == "uninstall") {
                            CircularProgressIndicator(
                                Modifier.size(18.dp), color = Ink, strokeWidth = 2.5.dp
                            )
                            Spacer(Modifier.size(10.dp))
                        }
                        Text(
                            stage ?: "Progres pemasangan",
                            fontWeight = FontWeight.Black, fontSize = 14.sp
                        )
                    }
                    if (progressLines.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            progressLines.takeLast(12).joinToString("\n"),
                            fontSize = 11.sp, color = Muted,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            status?.let { st ->
                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Text("Status Remote", fontWeight = FontWeight.Black, fontSize = 15.sp)
                    Spacer(Modifier.height(8.dp))
                    StatusRow(
                        "Server L2TP (xl2tpd)", st.l2tpActive,
                        "Aktif", "Tidak aktif — pasang dulu lewat tombol di atas"
                    )
                    StatusRow(
                        "IPsec (strongSwan)", st.ipsecActive,
                        "Aktif", "Tidak aktif — pasang dulu lewat tombol di atas"
                    )
                    StatusRow(
                        "Router ${RemoteVpsRepo.ROUTER_TUNNEL_IP} dari VPS", st.routerReachable,
                        "Terjangkau — router tersambung",
                        "Belum terjangkau — router belum tersambung L2TP"
                    )
                }
            }

            credentials?.let { creds ->
                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Text(
                        "Perintah untuk MikroTik",
                        fontWeight = FontWeight.Black, fontSize = 15.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Tempel di WinBox → New Terminal pada router tujuan. Perintah ini " +
                            "mengandung password VPN dan PSK — jangan bagikan ke orang lain.",
                        fontSize = 12.sp, color = Muted
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Paper)
                            .border(2.dp, Ink.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            if (credsVisible) creds.mikrotikCommand(host.trim())
                            else creds.mikrotikCommandMasked(host.trim()),
                            fontSize = 11.sp, fontFamily = FontFamily.Monospace
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    PanduButton(
                        text = "Salin Perintah", fill = MikroYellow,
                        textColor = Color(0xFF161616), enabled = true
                    ) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                                    as ClipboardManager
                                cm.setPrimaryClip(
                                    ClipData.newPlainText(
                                        "perintah remote MikroTik",
                                        creds.mikrotikCommand(host.trim())
                                    )
                                )
                        note = "Perintah tersalin — tempel di WinBox → New Terminal."
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            PanduButton(
                                text = if (credsVisible) "Tutup" else "Lihat",
                                fill = CardFill, textColor = Ink, enabled = true
                            ) { credsVisible = !credsVisible }
                        }
                        Box(Modifier.weight(1f)) {
                            PanduButton(
                                text = "Bagikan", fill = CardFill, textColor = Ink,
                                enabled = true
                            ) {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        creds.mikrotikCommand(host.trim())
                                    )
                                }
                                context.startActivity(
                                    Intent.createChooser(intent, "Bagikan perintah MikroTik")
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Text(
                        "Atau terapkan langsung ke router",
                        fontWeight = FontWeight.Black, fontSize = 15.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Pilih profil router lokal (satu jaringan dengan HP) metode " +
                            "API/API-SSL; MikroKu memasang interface " +
                            "\"${RemoteVpsRepo.L2TP_NAME}\" ke router itu.",
                        fontSize = 12.sp, color = Muted
                    )
                    Spacer(Modifier.height(8.dp))
                    if (localProfiles.isEmpty()) {
                        Text(
                            "Belum ada profil router lokal — pakai tombol Salin Perintah di atas, " +
                                "lalu tempel perintahnya di WinBox → New Terminal.",
                            fontSize = 12.sp, color = Muted
                        )
                    } else {
                        if (localProfiles.any { it.connMethod == ConnMethod.WINBOX }) {
                            Text(
                                "Profil WinBox tidak bisa dipilih: terapkan langsung " +
                                    "belum bisa lewat WinBox, pakai tombol Salin Perintah di atas.",
                                fontSize = 11.sp, color = Muted
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        localProfiles.forEachIndexed { index, profile ->
                            val isWinbox = profile.connMethod == ConnMethod.WINBOX
                            val selected = profile.id == applyTargetId
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) MikroYellow else Paper)
                                    .border(
                                        2.dp,
                                        if (selected) Ink else Ink.copy(alpha = 0.4f),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .then(
                                        if (isWinbox) Modifier else Modifier.clickable(
                                            role = Role.RadioButton
                                        ) { applyTargetId = profile.id }
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        profile.name, fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (selected) Color(0xFF161616) else Ink
                                    )
                                    Text(
                                        "${profile.host} • " + when (profile.connMethod) {
                                            ConnMethod.WINBOX -> "WinBox"
                                            ConnMethod.API_SSL -> "API-SSL"
                                            ConnMethod.API -> "API"
                                        },
                                        fontSize = 11.sp,
                                        color = if (selected) Color(0xFF161616) else Muted
                                    )
                                }
                                if (selected) {
                                    FaIcon(
                                        Fa.CHEVRON_RIGHT, size = 13.sp,
                                        color = Color(0xFF161616)
                                    )
                                }
                            }
                            if (index < localProfiles.lastIndex) {
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        PanduButton(
                            text = if (busy == "terapkan") "Menerapkan…"
                            else "Terapkan ke Router Terpilih",
                            fill = MikroYellow, textColor = Color(0xFF161616),
                            enabled = busy == null && applyTarget != null
                        ) { confirmApply = true }
                    }
                    applyResult?.let { result ->
                        Spacer(Modifier.height(8.dp))
                        Text(result, fontSize = 12.sp, color = Muted)
                    }
                }
            }

            if (reportLines.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Text(
                        "Hasil Uninstall",
                        fontWeight = FontWeight.Black, fontSize = 15.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    reportLines.forEach { (ok, text) ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusDot(ok, Modifier.padding(end = 8.dp))
                            Text(text, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            if (routerRemovalPending) {
                Spacer(Modifier.height(12.dp))
                NeoCard {
                    Text(
                        "Hapus juga dari router?",
                        fontWeight = FontWeight.Black, fontSize = 15.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Interface \"${RemoteVpsRepo.L2TP_NAME}\" dan aturan firewall " +
                            "\"remote via VPS\" di router tujuan tidak ikut terhapus " +
                            "dari sisi VPS. Hapus sekarang lewat profil router lokal " +
                            "metode API/API-SSL, atau manual di WinBox: PPP → Interface " +
                            "→ \"${RemoteVpsRepo.L2TP_NAME}\", dan IP → Firewall → " +
                            "Filter Rules berkomentar \"remote via VPS\".",
                        fontSize = 12.sp, color = Muted
                    )
                    Spacer(Modifier.height(8.dp))
                    if (localProfiles.isEmpty()) {
                        Text(
                            "Belum ada profil router lokal — hapus manual di WinBox " +
                                "seperti di atas bila perlu.",
                            fontSize = 12.sp, color = Muted
                        )
                        Spacer(Modifier.height(10.dp))
                        PanduButton(
                            text = "Selesai", fill = CardFill, textColor = Ink,
                            enabled = busy == null
                        ) { routerRemovalPending = false }
                    } else {
                        if (localProfiles.any { it.connMethod == ConnMethod.WINBOX }) {
                            Text(
                                "Profil WinBox tidak bisa dipilih: hapus dari router " +
                                    "belum bisa lewat WinBox, pakai cara manual di atas.",
                                fontSize = 11.sp, color = Muted
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        localProfiles.forEachIndexed { index, profile ->
                            val isWinbox = profile.connMethod == ConnMethod.WINBOX
                            val selected = profile.id == applyTargetId
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) MikroYellow else Paper)
                                    .border(
                                        2.dp,
                                        if (selected) Ink else Ink.copy(alpha = 0.4f),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .then(
                                        if (isWinbox) Modifier else Modifier.clickable(
                                            role = Role.RadioButton
                                        ) { applyTargetId = profile.id }
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        profile.name, fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (selected) Color(0xFF161616) else Ink
                                    )
                                    Text(
                                        "${profile.host} • " + when (profile.connMethod) {
                                            ConnMethod.WINBOX -> "WinBox"
                                            ConnMethod.API_SSL -> "API-SSL"
                                            ConnMethod.API -> "API"
                                        },
                                        fontSize = 11.sp,
                                        color = if (selected) Color(0xFF161616) else Muted
                                    )
                                }
                                if (selected) {
                                    FaIcon(
                                        Fa.CHEVRON_RIGHT, size = 13.sp,
                                        color = Color(0xFF161616)
                                    )
                                }
                            }
                            if (index < localProfiles.lastIndex) {
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        PanduButton(
                            text = if (busy == "hapusRouter") "Menghapus…"
                            else "Hapus dari Router Terpilih",
                            fill = MikroYellow, textColor = Color(0xFF161616),
                            enabled = busy == null && applyTarget != null
                        ) { confirmRemoveRouter = true }
                        Spacer(Modifier.height(10.dp))
                        PanduButton(
                            text = "Lewati", fill = CardFill, textColor = Ink,
                            enabled = busy == null
                        ) {
                            reportLines.add(
                                false to "Sisi router dilewati — interface " +
                                    "\"${RemoteVpsRepo.L2TP_NAME}\" masih ada di router " +
                                    "dan akan terus mencoba menyambung ke VPS."
                            )
                            routerRemovalPending = false
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    if (confirmInstall) {
        AlertDialog(
            onDismissRequest = { confirmInstall = false },
            title = { Text("Pasang di VPS ${host.trim()}?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "MikroKu akan SSH sebagai \"$user\", mengunggah script pemasangan, " +
                        "lalu menjalankannya sebagai root: memasang strongSwan + xl2tpd, " +
                        "menulis konfigurasi L2TP/IPsec (konfigurasi VPN lama di-backup " +
                        "otomatis), dan membuka UDP 500/4500 di firewall VPS. " +
                        "Kredensial VPN digenerate di VPS dan hanya dibaca MikroKu sesudahnya.",
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmInstall = false
                    runInstall()
                }) { Text("Pasang", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmInstall = false }) { Text("Batal") }
            }
        )
    }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = {
                Text("Uninstall dari VPS ${host.trim()}?", fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        "MikroKu akan SSH sebagai \"$user\" lalu menghapus dari VPS: " +
                            "layanan xl2tpd + strongSwan (dihentikan), aturan firewall " +
                            "UDP 500/4500/1701, konfigurasi L2TP/IPsec, dan file " +
                            "kredensial VPN. Konfigurasi dibackup dulu ke folder " +
                            "backup-uninstall di VPS.\n\n" +
                            "Sesudah ini router tidak bisa diakses jarak jauh lagi " +
                            "sampai dipasang ulang, dan pasang ulang membuat " +
                            "kredensial VPN baru.",
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    PanduCheckRow(
                        checked = removePackages,
                        label = "Sekalian copot paket strongswan + xl2tpd " +
                            "(ppp tidak dicopot, bisa dipakai hal lain)"
                    ) { removePackages = it }
                    PanduCheckRow(
                        checked = deleteProfileOpt,
                        label = "Hapus profil Remote di aplikasi sekalian"
                    ) { deleteProfileOpt = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmUninstall = false
                    runUninstall()
                }) { Text("Uninstall", fontWeight = FontWeight.Bold, color = MikroRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text("Batal") }
            }
        )
    }

    if (confirmRemoveRouter) {
        AlertDialog(
            onDismissRequest = { confirmRemoveRouter = false },
            title = {
                Text(
                    "Hapus dari router \"${applyTarget?.name}\"?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "MikroKu menghapus interface l2tp-client " +
                        "\"${RemoteVpsRepo.L2TP_NAME}\" dan aturan firewall filter " +
                        "berkomentar \"remote via VPS\" dari router itu. Yang sudah " +
                        "tidak ada dilaporkan apa adanya.",
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoveRouter = false
                    runRemoveRouter()
                }) { Text("Hapus", fontWeight = FontWeight.Bold, color = MikroRed) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoveRouter = false }) { Text("Batal") }
            }
        )
    }

    if (confirmApply) {
        AlertDialog(
            onDismissRequest = { confirmApply = false },
            title = {
                Text(
                    "Terapkan ke router \"${applyTarget?.name}\"?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    "MikroKu menambahkan interface l2tp-client \"${RemoteVpsRepo.L2TP_NAME}\" " +
                        "yang menyambung ke VPS ${host.trim()}. Bila interface itu sudah ada, " +
                        "tidak dibuat ulang. Router akan mulai menyambung ke VPS sesudahnya.",
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmApply = false
                    runApply()
                }) { Text("Terapkan", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmApply = false }) { Text("Batal") }
            }
        )
    }
}

/** Label tahap ramah dari baris penanda script ("== ... =="). */
private fun stageLabel(line: String): String? = when {
    line.contains("== apt install ==") -> "Memasang paket di VPS…"
    line.contains("== credentials ==") -> "Menyiapkan kredensial VPN…"
    line.contains("== backup") -> "Mem-backup konfigurasi lama…"
    line.contains("== write config ==") -> "Menulis konfigurasi L2TP/IPsec…"
    line.contains("== firewall") -> "Menyiapkan firewall VPS…"
    line.contains("== services ==") -> "Menyalakan layanan…"
    line.contains("== verify ==") -> "Memverifikasi pemasangan…"
    line.contains("INSTALL_OK") -> "Pemasangan selesai"
    line.contains("== backup config ==") -> "Mem-backup konfigurasi lama…"
    line.contains("== stop services ==") -> "Menghentikan layanan di VPS…"
    line.contains("== remove firewall") -> "Menghapus aturan firewall VPS…"
    line.contains("== remove config ==") -> "Menghapus konfigurasi L2TP/IPsec…"
    line.contains("== apt remove ==") -> "Mencopot paket dari VPS…"
    line.contains("UNINSTALL_OK") -> "Uninstall selesai"
    else -> null
}

@Composable
private fun StatusRow(label: String, ok: Boolean?, okText: String, badText: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusDot(ok, Modifier.padding(end = 8.dp))
        Column(Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Text(
                when (ok) {
                    true -> okText
                    false -> badText
                    null -> "Belum diketahui"
                },
                fontSize = 12.sp, color = Muted
            )
        }
    }
}

/** Tombol layar pandu: target sentuh ≥48dp, teks gelap tetap di atas kuning. */
@Composable
private fun PanduButton(
    text: String,
    fill: Color,
    textColor: Color,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val sink = if (pressed && enabled) 3.dp else 0.dp
    Box(Modifier.padding(end = 4.dp, bottom = 4.dp)) {
        Box(
            Modifier
                .matchParentSize()
                .offset(x = 4.dp - sink, y = 4.dp - sink)
                .clip(RoundedCornerShape(12.dp))
                .background(Shadow)
        )
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .offset(x = sink, y = sink)
                .clip(RoundedCornerShape(12.dp))
                .background(if (enabled) fill else DisabledFill)
                .border(2.5.dp, Ink, RoundedCornerShape(12.dp))
                .then(
                    if (enabled) {
                        Modifier.clickable(
                            interactionSource = interaction, indication = null,
                            role = Role.Button
                        ) { onClick() }
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(text, fontWeight = FontWeight.Black, fontSize = 15.sp, color = textColor)
        }
    }
}

/** Tombol ikon layar pandu: 48dp + label aksesibilitas. */
@Composable
private fun PanduIconButton(icon: String, label: String, onClick: () -> Unit) {
    Box(Modifier.padding(end = 3.dp, bottom = 3.dp)) {
        Box(
            Modifier
                .matchParentSize()
                .offset(x = 3.dp, y = 3.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Shadow)
        )
        Box(
            Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(CardFill)
                .border(2.5.dp, Ink, RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) { onClick() }
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center
        ) {
            FaIcon(icon, size = 16.sp)
        }
    }
}

/** Kolom isian layar pandu (label + field gaya MikroKu). */
@Composable
private fun PanduField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    icon: String,
    placeholder: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardType: KeyboardType = KeyboardType.Text,
    trailingText: String? = null,
    onTrailing: (() -> Unit)? = null
) {
    Column {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
        OutlinedTextField(
            value, onValueChange,
            Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Ink,
                unfocusedBorderColor = Ink.copy(alpha = 0.4f),
                focusedContainerColor = Paper,
                unfocusedContainerColor = Paper,
                cursorColor = Ink
            ),
            placeholder = if (placeholder != null) ({ Text(placeholder, color = Muted) }) else null,
            leadingIcon = { FaIcon(icon, size = 15.sp, color = Muted) },
            visualTransformation = visualTransformation,
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false
            ),
            trailingIcon = if (trailingText != null && onTrailing != null) {
                {
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { onTrailing() }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(trailingText, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            } else {
                null
            }
        )
        Spacer(Modifier.height(10.dp))
    }
}

/** Baris centang layar pandu: target sentuh ≥48dp, seluruh baris bisa diketuk. */
@Composable
private fun PanduCheckRow(
    checked: Boolean,
    label: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Checkbox) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}
