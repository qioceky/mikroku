package id.mikroku.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.api.MikrotikClient
import id.mikroku.data.ConnMethod
import id.mikroku.data.MonitorRepo
import id.mikroku.data.RouterProfile
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.launch

@Composable
fun RouterEditScreen(
    initial: RouterProfile?,
    existingGroups: List<String> = emptyList(),
    onBack: () -> Unit,
    onSave: (RouterProfile) -> Unit,
    onDelete: (RouterProfile) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var method by remember { mutableStateOf(initial?.connMethod ?: ConnMethod.API) }
    var portText by remember {
        mutableStateOf(
            (initial?.port ?: MikrotikClient.DEFAULT_PORT_PLAIN).toString()
        )
    }
    var username by remember { mutableStateOf(initial?.username ?: "admin") }
    var password by remember { mutableStateOf(initial?.password ?: "") }
    var note by remember { mutableStateOf(initial?.note ?: "") }
    var group by remember { mutableStateOf(initial?.group ?: "") }
    var sshTunnel by remember { mutableStateOf(initial?.sshTunnel ?: false) }
    var sshHost by remember { mutableStateOf(initial?.sshHost ?: "") }
    var sshPortText by remember { mutableStateOf((initial?.sshPort ?: 22).toString()) }
    var sshUsername by remember { mutableStateOf(initial?.sshUsername ?: "root") }
    var sshPassword by remember { mutableStateOf(initial?.sshPassword ?: "") }
    var showQr by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var clearFingerprints by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun buildProfile(): RouterProfile? {
        val port = portText.toIntOrNull() ?: return null
        if (name.isBlank() || host.isBlank() || username.isBlank()) return null
        if (sshTunnel && (sshHost.isBlank() || sshUsername.isBlank())) return null
        return RouterProfile(
            id = initial?.id ?: java.util.UUID.randomUUID().toString(),
            name = name.trim(),
            host = host.trim(),
            port = port,
            useSsl = method == ConnMethod.API_SSL,
            method = method.name,
            username = username.trim(),
            password = password,
            note = note.trim(),
            group = group.trim().trim('/'),
            // Ganti mode/host membuat sidik jari lama tidak berlaku; tombol
            // "Hapus sidik jari" di bawah juga mengosongkannya (untuk router
            // yang diganti/diinstal ulang di alamat yang sama).
            certFingerprint = if (!clearFingerprints && initial != null &&
                initial.host == host.trim() && initial.connMethod == method
            ) initial.certFingerprint else null,
            sshFingerprint = if (!clearFingerprints && initial != null &&
                initial.host == host.trim()
            ) initial.sshFingerprint else null,
            sshTunnel = sshTunnel,
            sshHost = sshHost.trim(),
            sshPort = sshPortText.toIntOrNull() ?: 22,
            sshUsername = sshUsername.trim(),
            sshPassword = sshPassword,
            sshTunnelFingerprint = if (!clearFingerprints && initial != null &&
                initial.sshHost == sshHost.trim()
            ) initial.sshTunnelFingerprint else null
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (initial == null) "Tambah Router" else "Ubah Router", fontSize = 22.sp, fontWeight = FontWeight.Black)
            NeoIconButton(Fa.ARROW_LEFT) { onBack() }
        }
        Spacer(Modifier.height(14.dp))

        Field("Nama router", name) { name = it }
        Field("Alamat router", host) { host = it }
        Text("Metode koneksi", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
        Spacer(Modifier.height(6.dp))
        KindChips(
            options = listOf(
                "API" to "API 8728",
                "API_SSL" to "API-SSL 8729",
                "WINBOX" to "WinBox 8291"
            ),
            selected = method.name,
            onSelect = { key ->
                method = ConnMethod.valueOf(key)
                portText = when (method) {
                    ConnMethod.WINBOX -> WinboxClient.DEFAULT_PORT.toString()
                    ConnMethod.API_SSL -> MikrotikClient.DEFAULT_PORT_SSL.toString()
                    ConnMethod.API -> MikrotikClient.DEFAULT_PORT_PLAIN.toString()
                }
            }
        )
        Spacer(Modifier.height(10.dp))
        if (method == ConnMethod.API) {
            NeoCard(fill = MikroBlue) {
                Text(
                    "Mode API polos (8728): sejak RouterOS 6.43 password login terkirim tanpa enkripsi. " +
                        "Aman untuk LAN rumah/kantor tepercaya atau lewat VPN — JANGAN buka port 8728 ke internet.",
                    fontSize = 12.sp
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        if (method == ConnMethod.WINBOX) {
            NeoCard(fill = MikroBlue) {
                Text(
                    "Mode WinBox (8291): login terenkripsi EC-SRP5, tanpa perlu mengaktifkan service API " +
                        "di router. Hampir semua layar tersedia termasuk ubah/tambah/hapus; yang belum lewat WinBox: hotspot, PPP, mangle, pool, queue, scheduler, script.",
                    fontSize = 12.sp
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        Field("Port", portText) { portText = it.filter { c -> c.isDigit() } }
        Field("User router", username) { username = it }
        Column {
            Text("Password router", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                visualTransformation = PasswordVisualTransformation()
            )
            Spacer(Modifier.height(8.dp))
        }
        Field("Catatan (opsional)", note) { note = it }
        Field("Grup (opsional — '/' untuk sub-grup, mis. Sekolah/Kelas)", group) { group = it }
        if (existingGroups.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (g in existingGroups.take(4)) {
                    SmallHeaderButton(g) { group = g }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = sshTunnel, onCheckedChange = { sshTunnel = it })
            Text("Remote via SSH (lewat VPS)", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        if (sshTunnel) {
            NeoCard(fill = MikroBlue) {
                Text(
                    "MikroKu menyambung SSH ke VPS lalu meneruskan ke alamat router di atas " +
                        "sebagaimana terlihat dari VPS (mis. IP tunnel 10.10.10.2:8291). " +
                        "Untuk mengakses router dari luar jaringan lokal tanpa membuka " +
                        "port router ke internet.",
                    fontSize = 12.sp
                )
            }
            Spacer(Modifier.height(10.dp))
            Field("Alamat VPS", sshHost) { sshHost = it }
            Field("Port SSH", sshPortText) { sshPortText = it.filter { c -> c.isDigit() } }
            Field("User SSH", sshUsername) { sshUsername = it }
            Column {
                Text("Password SSH", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
                OutlinedTextField(
                    value = sshPassword,
                    onValueChange = { sshPassword = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                Spacer(Modifier.height(8.dp))
            }
        }
        Spacer(Modifier.height(2.dp))

        if (initial != null) {
            NeoButton("Tampilkan QR Profil Ini", fill = CardFill) { showQr = true }
            Spacer(Modifier.height(10.dp))
        }
        if (showQr && initial != null) {
            val qrBitmap = remember(initial.id) { id.mikroku.data.RouterQr.qrBitmap(initial) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showQr = false },
                title = { Text("QR: ${initial.name}", fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        androidx.compose.foundation.Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "QR profil router",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Pindai dari MikroKu di HP lain (tab MASUK → Isi dari QR). " +
                                "QR berisi nama, alamat, port, dan user router — " +
                                "password TIDAK pernah ikut.",
                            fontSize = 12.sp
                        )
                    }
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = { showQr = false }) {
                        Text("Tutup", fontWeight = FontWeight.Bold)
                    }
                }
            )
        }

        if (initial != null && (initial.certFingerprint != null || initial.sshFingerprint != null ||
                initial.sshTunnelFingerprint != null)
        ) {
            NeoCard {
                Text(
                    "Sidik jari keamanan tersimpan untuk router ini " +
                        "(sertifikat API-SSL, kunci SSH router & VPS). Bila router/VPS diganti " +
                        "atau diinstal ulang, hapus sidik jarinya agar koneksi berikutnya " +
                        "mempelajarinya ulang.",
                    fontSize = 12.sp, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                if (clearFingerprints) {
                    Text(
                        "Sidik jari akan dihapus saat kamu menekan Simpan.",
                        fontSize = 12.sp, color = MikroRed, fontWeight = FontWeight.Bold
                    )
                } else {
                    NeoButton("Hapus Sidik Jari", fill = CardFill) { clearFingerprints = true }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        status?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NeoButton(if (testing) "Menguji…" else "Tes Koneksi", Modifier.weight(1f), fill = CardFill, enabled = !testing) {
                val profile = buildProfile()
                if (profile == null) {
                    status = "Lengkapi nama, alamat, port, dan user router (dan alamat/user VPS bila Remote via SSH aktif)."
                    return@NeoButton
                }
                testing = true
                status = null
                scope.launch {
                    try {
                        MonitorRepo.testConnection(profile)
                        status = "Berhasil tersambung dan login ke ${profile.host}."
                    } catch (e: Exception) {
                        status = "Gagal: ${e.message}"
                    }
                    testing = false
                }
            }
            NeoButton("Simpan", Modifier.weight(1f)) {
                val profile = buildProfile()
                if (profile == null) {
                    status = "Lengkapi nama, alamat, port, dan user router (dan alamat/user VPS bila Remote via SSH aktif)."
                } else onSave(profile)
            }
        }

        if (initial != null) {
            Spacer(Modifier.height(18.dp))
            if (!confirmDelete) {
                NeoButton("Hapus Router Ini", fill = MikroRed, textColor = androidx.compose.ui.graphics.Color.White) {
                    confirmDelete = true
                }
            } else {
                NeoCard(fill = MikroRed) {
                    Text("Yakin hapus router ini dari aplikasi? (Konfigurasi di router tidak terpengaruh)", color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeoButton("Batal", Modifier.weight(1f), fill = CardFill) { confirmDelete = false }
                    NeoButton("Ya, Hapus", Modifier.weight(1f), fill = MikroRed, textColor = androidx.compose.ui.graphics.Color.White) { onDelete(initial) }
                }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    Column {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Muted)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
    }
}
