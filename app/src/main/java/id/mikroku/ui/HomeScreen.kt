package id.mikroku.ui

import android.content.Context
import android.net.wifi.WifiManager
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import id.mikroku.BuildConfig
import id.mikroku.api.DiscoveredRouter
import id.mikroku.api.MikrotikClient
import id.mikroku.api.MndpDiscovery
import id.mikroku.data.ConnMethod
import id.mikroku.data.RouterProfile
import id.mikroku.data.RouterQr
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Layar awal model aplikasi resmi (dipilih user untuk v0.1.1):
 * form login langsung + tab MASUK / TERSIMPAN / DITEMUKAN,
 * gaya tetap soft neobrutalism MikroKu.
 */
@Composable
fun HomeScreen(
    routers: List<RouterProfile>,
    statuses: Map<String, Boolean>,
    prefill: RouterProfile?,
    prefillRequest: Int,
    onConnect: (session: RouterProfile, saveAs: RouterProfile?) -> Unit,
    onSaveOnly: (RouterProfile) -> Unit,
    onOpenSaved: (RouterProfile) -> Unit,
    onEditSaved: (RouterProfile) -> Unit,
    onRefreshSaved: () -> Unit,
    onGuide: () -> Unit,
    onAbout: () -> Unit,
    onRemoteVps: () -> Unit
) {
    var tab by remember { mutableStateOf(0) } // 0 Masuk, 1 Tersimpan, 2 Ditemukan

    // Form login
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("admin") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var keepPassword by remember { mutableStateOf(true) }
    var method by remember { mutableStateOf(ConnMethod.API) }
    var sshTunnel by remember { mutableStateOf(false) }
    var sshHost by remember { mutableStateOf("") }
    var sshPort by remember { mutableStateOf("22") }
    var sshUsername by remember { mutableStateOf("root") }
    var sshPassword by remember { mutableStateOf("") }
    var sshPasswordVisible by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    var savedNote by remember { mutableStateOf<String?>(null) }

    // Isi form dari QR (tambah router): tempel teks atau pilih gambar QR.
    val homeContext = LocalContext.current
    val homeScope = rememberCoroutineScope()
    var qrDialog by remember { mutableStateOf(false) }
    var qrText by remember { mutableStateOf("") }

    fun applyQr(raw: String) {
        val parsed = RouterQr.parse(raw)
        if (parsed == null) {
            formError = "Isi QR tidak dikenali sebagai QR router (format MikroKu atau winbox://)."
            return
        }
        val qrMethod = parsed.method?.let { runCatching { ConnMethod.valueOf(it) }.getOrNull() }
            ?: parsed.useSsl?.let { if (it) ConnMethod.API_SSL else ConnMethod.API }
            ?: method
        val defaultPort = when (qrMethod) {
            ConnMethod.WINBOX -> WinboxClient.DEFAULT_PORT
            ConnMethod.API_SSL -> MikrotikClient.DEFAULT_PORT_SSL
            ConnMethod.API -> MikrotikClient.DEFAULT_PORT_PLAIN
        }
        address = if (parsed.port != null && parsed.port != defaultPort) {
            "${parsed.host}:${parsed.port}"
        } else {
            parsed.host
        }
        if (parsed.username.isNotBlank()) username = parsed.username
        method = qrMethod
        formError = null
        savedNote = "Form terisi dari QR${if (parsed.name.isNotBlank()) " \"${parsed.name}\"" else ""} — " +
            "isi password lalu Sambungkan/Simpan. Password tidak pernah ada di QR."
        tab = 0
    }

    val qrImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            homeScope.launch {
                val text = withContext(Dispatchers.IO) {
                    RouterQr.decodeFromImage(homeContext, uri)
                }
                if (text != null) {
                    qrDialog = false
                    applyQr(text)
                } else {
                    formError = "QR tidak terbaca dari gambar itu — coba gambar yang lebih jelas."
                }
            }
        }
    }

    LaunchedEffect(prefillRequest) {
        if (prefill != null) {
            address = if (prefill.port == prefill.defaultPort) prefill.host
            else "${prefill.host}:${prefill.port}"
            username = prefill.username
            if (prefill.password.isNotBlank()) password = prefill.password
            method = prefill.connMethod
            sshTunnel = prefill.sshTunnel
            sshHost = prefill.sshHost
            sshPort = prefill.sshPort.toString()
            sshUsername = prefill.sshUsername
            if (prefill.sshPassword.isNotBlank()) sshPassword = prefill.sshPassword
            tab = 0
            formError = null
        }
    }

    fun buildSession(): RouterProfile? {
        val raw = address.trim()
        if (raw.isEmpty()) {
            formError = "Isi alamat router dulu (mis. 192.168.88.1)."
            return null
        }
        if (username.isBlank()) {
            formError = "Isi User router dulu."
            return null
        }
        if (sshTunnel && sshHost.isBlank()) {
            formError = "Isi alamat VPS untuk tunnel SSH dulu."
            return null
        }
        if (sshTunnel && sshUsername.isBlank()) {
            formError = "Isi user SSH VPS dulu."
            return null
        }
        var host = raw
        var port = when (method) {
            ConnMethod.WINBOX -> WinboxClient.DEFAULT_PORT
            ConnMethod.API_SSL -> MikrotikClient.DEFAULT_PORT_SSL
            ConnMethod.API -> MikrotikClient.DEFAULT_PORT_PLAIN
        }
        val colon = raw.lastIndexOf(':')
        if (colon > 0) {
            val maybePort = raw.substring(colon + 1).toIntOrNull()
            if (maybePort != null) {
                host = raw.substring(0, colon)
                port = maybePort
            }
        }
        formError = null
        val existing = routers.firstOrNull {
            it.host == host && it.port == port && it.username == username.trim()
        }
        return RouterProfile(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = existing?.name ?: host,
            host = host,
            port = port,
            useSsl = method == ConnMethod.API_SSL,
            method = method.name,
            username = username.trim(),
            password = password,
            note = existing?.note ?: "",
            group = existing?.group ?: "",
            certFingerprint = existing?.certFingerprint,
            sshFingerprint = existing?.sshFingerprint,
            sshTunnel = sshTunnel,
            sshHost = sshHost.trim(),
            sshPort = sshPort.toIntOrNull() ?: 22,
            sshUsername = sshUsername.trim(),
            sshPassword = sshPassword,
            sshTunnelFingerprint = if (existing != null && existing.sshHost == sshHost.trim())
                existing.sshTunnelFingerprint else null
        )
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Tile logo: kotak kuning khas MikroKu berikon menara siar FA.
            Box(Modifier.padding(end = 3.dp, bottom = 3.dp)) {
                Box(
                    Modifier
                        .matchParentSize()
                        .offset(x = 3.dp, y = 3.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Shadow)
                )
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MikroYellow)
                        .border(2.5.dp, Ink, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    FaIcon(Fa.TOWER, size = 20.sp, color = Color(0xFF161616))
                }
            }
            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                Text("MikroKu", fontSize = 23.sp, fontWeight = FontWeight.Black)
                Text("v${BuildConfig.VERSION_NAME} • RouterOS v6", color = Muted, fontSize = 11.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallHeaderButton("Panduan") { onGuide() }
                SmallHeaderButton("Pengaturan") { onAbout() }
            }
        }
        Spacer(Modifier.height(14.dp))

        // Pintu masuk Pandu Remote VPS: kartu penuh hanya bila belum ada
        // profil Remote (penyiapan sekali jalan); sesudah terpasang ia
        // menyusut jadi baris ramping di bawah isi tab.
        val hasRemoteProfile = routers.any { it.viaSshTunnel }
        if (!hasRemoteProfile) NeoCard(onClick = onRemoteVps) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FaIcon(Fa.ROUTE, size = 18.sp, color = Muted)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(
                        "Pandu Remote VPS",
                        fontWeight = FontWeight.Black, fontSize = 15.sp
                    )
                    Text(
                        "Pasang L2TP/IPsec di VPS agar MikroTik terjangkau dari mana saja",
                        color = Muted, fontSize = 12.sp
                    )
                }
                FaIcon(Fa.CHEVRON_RIGHT, size = 14.sp, color = Muted)
            }
        }
        if (!hasRemoteProfile) Spacer(Modifier.height(14.dp))

        // A2: padding end 4dp menyamakan tepi kanan tab dengan kartu
        // (bayangan NeoCard/NeoButton memakan 4dp di kanan).
        Row(
            Modifier.padding(end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HomeTab("MASUK", tab == 0, Modifier.weight(1f)) { tab = 0 }
            HomeTab("TERSIMPAN", tab == 1, Modifier.weight(1f)) { tab = 1 }
            HomeTab("DITEMUKAN", tab == 2, Modifier.weight(1f)) { tab = 2 }
        }
        Spacer(Modifier.height(14.dp))

        Box(Modifier.weight(1f)) {
        when (tab) {
            0 -> NeoCard {
                LoginForm(
                address = address, onAddress = { address = it },
                username = username, onUsername = { username = it },
                password = password, onPassword = { password = it },
                passwordVisible = passwordVisible, onToggleVisible = { passwordVisible = !passwordVisible },
                keepPassword = keepPassword, onKeep = { keepPassword = it },
                method = method, onMethod = { method = it },
                sshTunnel = sshTunnel, onSshTunnel = { sshTunnel = it },
                sshHost = sshHost, onSshHost = { sshHost = it },
                sshPort = sshPort, onSshPort = { sshPort = it },
                sshUsername = sshUsername, onSshUsername = { sshUsername = it },
                sshPassword = sshPassword, onSshPassword = { sshPassword = it },
                sshPasswordVisible = sshPasswordVisible,
                onToggleSshVisible = { sshPasswordVisible = !sshPasswordVisible },
                error = formError, savedNote = savedNote,
                onSave = {
                    val session = buildSession() ?: return@LoginForm
                    val toSave = if (keepPassword) session else session.copy(password = "")
                    onSaveOnly(toSave)
                    savedNote = "Tersimpan sebagai \"${toSave.name}\" — lihat tab TERSIMPAN."
                },
                onConnect = {
                    val session = buildSession() ?: return@LoginForm
                    val saveAs = if (keepPassword) session else null
                    onConnect(session, saveAs)
                },
                onQr = { qrDialog = true }
                )
            }
            1 -> SavedTab(
                routers = routers,
                statuses = statuses,
                onOpen = onOpenSaved,
                onEdit = onEditSaved,
                onRefresh = onRefreshSaved,
                onGoLogin = { tab = 0 }
            )
            2 -> DiscoveredTab(
                onPick = { d ->
                    address = d.ipAddress
                    formError = null
                    savedNote = "Router \"${d.identity}\" dipilih — isi User router & Password router, lalu Sambungkan."
                    tab = 0
                }
            )
        }
        }

        if (hasRemoteProfile && tab != 2) {
            Spacer(Modifier.height(12.dp))
            NeoCard(onClick = onRemoteVps) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FaIcon(Fa.ROUTE, size = 16.sp, color = Muted)
                    Text(
                        "Pandu Remote VPS",
                        fontWeight = FontWeight.Black, fontSize = 14.sp,
                        modifier = Modifier.padding(start = 12.dp).weight(1f)
                    )
                    FaIcon(Fa.CHEVRON_RIGHT, size = 14.sp, color = Muted)
                }
            }
        }

        if (qrDialog) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { qrDialog = false },
                title = { Text("Isi Form dari QR", fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text(
                            "Pilih gambar QR dari galeri, atau tempel isi teks QR " +
                                "(format MikroKu / winbox://). Password tidak pernah " +
                                "ada di QR — tetap diketik manual.",
                            fontSize = 12.sp, color = Muted
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            qrText, { qrText = it },
                            Modifier.fillMaxWidth(), singleLine = false,
                            label = { Text("Isi teks QR") },
                            placeholder = { Text("mikroku://add?…") }
                        )
                    }
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        qrDialog = false
                        applyQr(qrText)
                    }) { Text("Terapkan Teks", fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    Row {
                        androidx.compose.material3.TextButton(onClick = {
                            qrImageLauncher.launch("image/*")
                        }) { Text("Pilih Gambar", fontWeight = FontWeight.Bold) }
                        androidx.compose.material3.TextButton(onClick = { qrDialog = false }) {
                            Text("Batal")
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun HomeTab(text: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) MikroYellow else CardFill)
            .border(2.5.dp, Ink, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontWeight = FontWeight.Black, fontSize = 13.sp)
    }
}

@Composable
private fun LoginForm(
    address: String, onAddress: (String) -> Unit,
    username: String, onUsername: (String) -> Unit,
    password: String, onPassword: (String) -> Unit,
    passwordVisible: Boolean, onToggleVisible: () -> Unit,
    keepPassword: Boolean, onKeep: (Boolean) -> Unit,
    method: ConnMethod, onMethod: (ConnMethod) -> Unit,
    sshTunnel: Boolean, onSshTunnel: (Boolean) -> Unit,
    sshHost: String, onSshHost: (String) -> Unit,
    sshPort: String, onSshPort: (String) -> Unit,
    sshUsername: String, onSshUsername: (String) -> Unit,
    sshPassword: String, onSshPassword: (String) -> Unit,
    sshPasswordVisible: Boolean, onToggleSshVisible: () -> Unit,
    error: String?, savedNote: String?,
    onSave: () -> Unit, onConnect: () -> Unit, onQr: () -> Unit
) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        FormField("Alamat router (boleh tambah :port)") {
            NeoField(address, onAddress, Fa.SERVER, placeholder = "192.168.88.1")
        }
        FormField("User router") {
            NeoField(username, onUsername, Fa.USER)
        }
        FormField("Password router") {
            NeoField(
                password, onPassword, Fa.LOCK,
                visualTransformation = if (passwordVisible) VisualTransformation.None
                else PasswordVisualTransformation(),
                trailing = {
                    Text(
                        if (passwordVisible) "Tutup" else "Lihat",
                        fontWeight = FontWeight.Bold, fontSize = 12.sp,
                        modifier = Modifier
                            .clickable { onToggleVisible() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = keepPassword, onCheckedChange = onKeep)
            Text("Simpan password (terenkripsi di HP)", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HomeTab("API 8728", method == ConnMethod.API, Modifier.weight(1f)) { onMethod(ConnMethod.API) }
            HomeTab("API-SSL 8729", method == ConnMethod.API_SSL, Modifier.weight(1f)) { onMethod(ConnMethod.API_SSL) }
            HomeTab("WinBox 8291", method == ConnMethod.WINBOX, Modifier.weight(1f)) { onMethod(ConnMethod.WINBOX) }
        }
        when (method) {
            ConnMethod.API -> {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Mode API polos: password terkirim tanpa enkripsi — hanya LAN tepercaya/VPN.",
                    color = MikroRed, fontSize = 11.sp
                )
            }
            ConnMethod.WINBOX -> {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Mode WinBox: login terenkripsi (EC-SRP5) tanpa perlu mengaktifkan API di router. " +
                        "Hampir semua layar tersedia termasuk ubah/tambah/hapus; yang belum lewat WinBox: hotspot, PPP, mangle, pool, queue, scheduler, script.",
                    color = Muted, fontSize = 11.sp
                )
            }
            ConnMethod.API_SSL -> {}
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = sshTunnel, onCheckedChange = onSshTunnel)
            Text("Remote via SSH (lewat VPS)", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        if (sshTunnel) {
            Text(
                "MikroKu menyambung SSH ke VPS lalu meneruskan ke alamat router di atas " +
                    "sebagaimana terlihat dari VPS (mis. IP tunnel 10.10.10.2). " +
                    "Untuk mengakses router dari luar jaringan lokal.",
                color = Muted, fontSize = 11.sp
            )
            Spacer(Modifier.height(8.dp))
            FormField("Alamat VPS") {
                NeoField(sshHost, onSshHost, Fa.SERVER, placeholder = "203.0.113.10")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    FormField("Port SSH") {
                        NeoField(sshPort, onSshPort, Fa.PLUG, placeholder = "22")
                    }
                }
                Column(Modifier.weight(1f)) {
                    FormField("User SSH") {
                        NeoField(sshUsername, onSshUsername, Fa.USER, placeholder = "root")
                    }
                }
            }
            FormField("Password SSH") {
                NeoField(
                    sshPassword, onSshPassword, Fa.LOCK,
                    visualTransformation = if (sshPasswordVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailing = {
                        Text(
                            if (sshPasswordVisible) "Tutup" else "Lihat",
                            fontWeight = FontWeight.Bold, fontSize = 12.sp,
                            modifier = Modifier
                                .clickable { onToggleSshVisible() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                )
            }
        }

        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MikroRed, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        savedNote?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MikroGreen, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NeoButton("Simpan", Modifier.weight(1f), fill = CardFill) { onSave() }
            NeoButton("Sambungkan", Modifier.weight(1f)) { onConnect() }
        }
        Spacer(Modifier.height(10.dp))
        NeoButton("Isi dari QR", fill = CardFill) { onQr() }
        Spacer(Modifier.height(14.dp))
        Text(
            "Untuk mode API/API-SSL, router harus mengaktifkan service API (WinBox → IP → Services) dan user ber-policy api. Mode WinBox tidak perlu itu. Lihat Panduan untuk langkah lengkapnya.",
            color = Muted, fontSize = 12.sp
        )
    }
}

/** Kolom isian gaya MikroKu: ikon FA di kiri, border tinta, latar Paper. */
@Composable
private fun NeoField(
    value: String,
    onValueChange: (String) -> Unit,
    icon: String,
    placeholder: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: @Composable (() -> Unit)? = null
) {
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
        trailingIcon = trailing
    )
}

@Composable
private fun FormField(label: String, content: @Composable () -> Unit) {
    Column {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
        content()
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun SavedTab(
    routers: List<RouterProfile>,
    statuses: Map<String, Boolean>,
    onOpen: (RouterProfile) -> Unit,
    onEdit: (RouterProfile) -> Unit,
    onRefresh: () -> Unit,
    onGoLogin: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        if (routers.isEmpty()) {
            NeoCard {
                Text("Belum ada router tersimpan", fontWeight = FontWeight.Black, fontSize = 16.sp)
                Spacer(Modifier.height(4.dp))
                Text("Isi form di tab MASUK lalu ketuk Simpan, atau pilih router dari tab DITEMUKAN.", color = Muted, fontSize = 13.sp)
            }
            Spacer(Modifier.height(12.dp))
            NeoButton("Ke Form Masuk") { onGoLogin() }
        } else {
            // Grup bertingkat: profil tanpa grup di tingkat atas, lalu per
            // grup (path "Induk/Anak") dengan judul berindentasi per kedalaman.
            val ungrouped = routers.filter { it.group.isBlank() }
            val grouped = routers.filter { it.group.isNotBlank() }
                .groupBy { it.group.trim() }
                .toSortedMap()
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(ungrouped, key = { it.id }) { profile ->
                    RouterCard(
                        modifier = Modifier.animateItem(),
                        profile = profile,
                        online = statuses[profile.id],
                        onOpen = { onOpen(profile) },
                        onEdit = { onEdit(profile) }
                    )
                }
                for ((groupName, members) in grouped) {
                    item(key = "grup-$groupName") {
                        val depth = groupName.count { it == '/' }
                        Text(
                            groupName.replace("/", "  ›  ").uppercase(),
                            fontWeight = FontWeight.Black, fontSize = 12.sp,
                            color = Muted,
                            modifier = Modifier.padding(start = (depth * 14).dp, top = 12.dp)
                        )
                    }
                    items(members, key = { it.id }) { profile ->
                        RouterCard(
                            modifier = Modifier.animateItem(),
                            profile = profile,
                            online = statuses[profile.id],
                            onOpen = { onOpen(profile) },
                            onEdit = { onEdit(profile) }
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            NeoButton("Segarkan Status", fill = CardFill) { onRefresh() }
        }
    }
}

@Composable
private fun DiscoveredTab(onPick: (DiscoveredRouter) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<DiscoveredRouter>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }

    val multicastLock = remember {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.createMulticastLock("mikroku-mndp").apply { setReferenceCounted(false) }
    }
    DisposableEffect(Unit) {
        onDispose { try { if (multicastLock.isHeld) multicastLock.release() } catch (_: Exception) {} }
    }

    fun scan() {
        if (scanning) return
        scanning = true
        message = null
        scope.launch {
            try {
                if (!multicastLock.isHeld) multicastLock.acquire()
                results = MndpDiscovery.discover()
                message = if (results.isEmpty())
                    "Tidak ada router ditemukan. Pastikan HP tersambung ke WiFi yang sama dengan router dan penemuan tetangga (neighbor discovery) router aktif."
                else "Ditemukan ${results.size} router."
            } catch (e: Exception) {
                message = if (e is java.net.BindException ||
                    (e.message?.contains("already in use", ignoreCase = true) == true)
                ) {
                    "Port penemuan (UDP 5678) sedang dipakai aplikasi lain — tutup aplikasi " +
                        "MikroTik/WinBox lain di HP ini, lalu pindai ulang."
                } else {
                    "Gagal memindai: ${e.message}"
                }
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) { scan() }

    Column(Modifier.fillMaxSize()) {
        Text(
            "Router MikroTik di jaringan WiFi yang sama (protokol MNDP, sama seperti WinBox). Ketuk router untuk mengisi form masuk.",
            color = Muted, fontSize = 12.sp
        )
        Spacer(Modifier.height(10.dp))
        if (scanning) {
            Text("Memindai jaringan…", fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
        }
        message?.let { Text(it, fontSize = 12.sp, color = Muted); Spacer(Modifier.height(10.dp)) }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(results, key = { it.key }) { d ->
                NeoCard(modifier = Modifier.animateItem(), onClick = { onPick(d) }) {
                    Row {
                        StatusDot(true, Modifier.padding(top = 5.dp, end = 8.dp))
                        Column {
                            Text(d.identity, fontWeight = FontWeight.Black, fontSize = 16.sp)
                            Text("${d.ipAddress} • ${d.macAddress}", color = Muted, fontSize = 12.sp)
                            val meta = listOf(d.board, d.version, d.interfaceName).filter { it.isNotBlank() }.joinToString(" • ")
                            if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        NeoButton(if (scanning) "Memindai…" else "Pindai Ulang", fill = CardFill, enabled = !scanning) { scan() }
    }
}
