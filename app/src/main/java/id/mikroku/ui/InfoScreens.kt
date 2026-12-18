package id.mikroku.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.BuildConfig
import id.mikroku.data.CrashLogger
import id.mikroku.data.SettingsStore

@Composable
fun GuideScreen(onBack: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Panduan Koneksi", fontSize = 22.sp, fontWeight = FontWeight.Black)
            NeoIconButton(Fa.ARROW_LEFT) { onBack() }
        }
        Spacer(Modifier.height(14.dp))

        StepCard(
            "1", "Pilih metode koneksi",
            "Cara termudah: metode WinBox (8291) — login terenkripsi seperti aplikasi resmi, tanpa perlu mengaktifkan apa pun di router. " +
                "Metode API/API-SSL juga tersedia, tetapi service-nya harus diaktifkan dulu di router (langkah 2)."
        )
        StepCard(
            "2", "Aktifkan service API di router (khusus metode API)",
            "Buka WinBox → IP → Services. Aktifkan \"api\" (port 8728) atau lebih baik \"api-ssl\" (port 8729). " +
                "Isi kolom Available From dengan subnet LAN kamu (mis. 192.168.88.0/24) supaya API tidak terbuka ke jaringan lain."
        )
        StepCard(
            "3", "Buat user khusus untuk MikroKu",
            "Di WinBox → System → Users, buat grup baru dengan policy: read + winbox + api (tambah write hanya bila nanti memakai fitur ubah). " +
                "Lalu buat user baru di grup itu dengan password kuat. Jangan pakai user admin utama untuk aplikasi."
        )
        StepCard(
            "4", "Khusus API-SSL (8729)",
            "api-ssl butuh sertifikat di router (System → Certificates) yang ditunjuk di IP → Services → api-ssl → Certificate. " +
                "Atau sambung lewat API 8728 lalu jalankan Menu → Alat → Siapkan API-SSL; MikroKu memasang sertifikatnya untukmu. " +
                "Saat pertama kali tersambung via SSL, MikroKu menyimpan sidik jari sertifikat dan akan menolak bila sidik jari berubah."
        )
        StepCard(
            "5", "Tambahkan router di MikroKu",
            "Di tab MASUK, isi alamat IP router (mis. 192.168.88.1), pilih metode koneksi, isi user + password dari langkah 3, lalu ketuk Sambungkan. " +
                "Centang simpan password agar profilnya tersimpan di tab TERSIMPAN."
        )
        StepCard(
            "6", "Akses dari luar jaringan",
            "Jangan pernah membuka port 8291/8728/8729 langsung ke internet. Bila router terjangkau dari VPS milikmu " +
                "(mis. router dial-in VPN ke VPS), aktifkan Remote via SSH di profil router: MikroKu menyambung SSH ke VPS " +
                "lalu meneruskan ke alamat router sebagaimana terlihat dari VPS. Belum punya jalur VPN router-ke-VPS? " +
                "Buka Pandu Remote VPS di Beranda: MikroKu memasang server L2TP/IPsec di VPS milikmu dan membuatkan " +
                "profil Remote-nya. Alternatif lain: hubungkan HP ke jaringan " +
                "rumah lewat VPN lalu pakai alamat IP LAN router seperti biasa."
        )
        Spacer(Modifier.height(10.dp))
        NeoCard(fill = MikroBlue) {
            Text("Catatan keamanan login", fontWeight = FontWeight.Black, fontSize = 14.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                "Sejak RouterOS 6.43, login API mengirim password tanpa enkripsi di dalam koneksi. " +
                    "Di port 8728 artinya password bisa terbaca bila ada yang menyadap LAN. Gunakan WinBox (8291), api-ssl (8729), atau VPN bila jaringan tidak sepenuhnya tepercaya.",
                fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun StepCard(number: String, title: String, body: String) {
    NeoCard(Modifier.padding(bottom = 12.dp)) {
        Text("Langkah $number — $title", fontWeight = FontWeight.Black, fontSize = 15.sp)
        Spacer(Modifier.height(4.dp))
        Text(body, fontSize = 13.sp, color = Muted)
    }
}

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var crashLog by remember { mutableStateOf(CrashLogger.read(context)) }
    var copied by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("Pengaturan", fontSize = 22.sp, fontWeight = FontWeight.Black)
            NeoIconButton(Fa.ARROW_LEFT) { onBack() }
        }
        Spacer(Modifier.height(14.dp))

        NeoCard {
            Text("Tema Aplikasi", fontWeight = FontWeight.Black, fontSize = 15.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((modeValue, label) in listOf(0 to "Sistem", 1 to "Terang", 2 to "Gelap")) {
                    val active = ThemeState.mode == modeValue
                    Box(
                        Modifier
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                            .background(if (active) MikroYellow else CardFill)
                            .border(2.dp, Ink, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                            .clickable {
                                ThemeState.mode = modeValue
                                SettingsStore.setThemeMode(context, modeValue)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(label, fontWeight = FontWeight.Black, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Mode Gelap nyaman untuk pemakaian malam; Sistem mengikuti tema HP.",
                color = Muted, fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(12.dp))

        AppLockCard()
        Spacer(Modifier.height(12.dp))

        NeoCard {
            Text("MikroKu", fontWeight = FontWeight.Black, fontSize = 18.sp)
            Text("Versi ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "Panel admin MikroTik RouterOS v6 dari HP: monitoring, admin penuh setara WinBox harian, " +
                    "transfer file SFTP, QuickSet, sampai backup otomatis ke HP. " +
                    "Tanpa iklan, tanpa analitik, tanpa server tengah — HP tersambung langsung ke router kamu dan kredensial tersimpan terenkripsi di HP.",
                fontSize = 13.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Ikon: Font Awesome Free 6.5.2 (lisensi CC BY 4.0, fontawesome.com). " +
                    "Kode QR: ZXing (Apache License 2.0).",
                color = Muted, fontSize = 11.sp
            )
        }
        Spacer(Modifier.height(12.dp))

        NeoCard {
            Text("Log crash terakhir", fontWeight = FontWeight.Black, fontSize = 15.sp)
            Spacer(Modifier.height(4.dp))
            val log = crashLog
            if (log == null) {
                Text("Tidak ada crash tercatat. Semoga tetap begitu.", color = Muted, fontSize = 13.sp)
            } else {
                Text(log.take(1200), fontSize = 11.sp, color = Muted)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeoButton(if (copied) "Tersalin ✓" else "Salin Log", Modifier.weight(1f)) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("MikroKu crash log", log))
                        copied = true
                    }
                    NeoButton("Hapus Log", Modifier.weight(1f), fill = CardFill) {
                        CrashLogger.clear(context)
                        crashLog = null
                        copied = false
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Kartu Kunci Aplikasi di Pengaturan: pasang/ganti/nonaktifkan PIN master.
 * Membuka kunci bisa pakai PIN atau sidik jari (di layar kunci).
 */
@Composable
private fun AppLockCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(SettingsStore.appLockEnabled(context)) }
    var pin1 by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }

    NeoCard {
        Text("Kunci Aplikasi", fontWeight = FontWeight.Black, fontSize = 15.sp)
        Spacer(Modifier.height(4.dp))
        Text(
            "Status: " + if (enabled) "AKTIF — aplikasi minta PIN/kunci " +
                "perangkat setiap dibuka." else "Tidak aktif.",
            fontSize = 13.sp
        )
        Text(
            "PIN hanya disimpan sebagai hash bergaram di HP. Lupa PIN = " +
                "kunci tidak bisa dibuka dari dalam aplikasi; jaga baik-baik.",
            color = Muted, fontSize = 12.sp
        )
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.OutlinedTextField(
            pin1, { pin1 = it },
            Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (enabled) "PIN baru" else "Buat PIN (min. 4 digit)") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
            )
        )
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.OutlinedTextField(
            pin2, { pin2 = it },
            Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Ulangi PIN") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
            )
        )
        msg?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, fontWeight = FontWeight.Bold, fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NeoButton(if (enabled) "Ganti PIN" else "Aktifkan Kunci", Modifier.weight(1f)) {
                when {
                    pin1.length < 4 -> msg = "PIN minimal 4 digit."
                    pin1 != pin2 -> msg = "PIN dan ulangannya tidak sama."
                    else -> {
                        SettingsStore.setAppLockPin(context, pin1)
                        enabled = true
                        pin1 = ""
                        pin2 = ""
                        msg = "Kunci aplikasi aktif — berlaku mulai aplikasi dibuka lagi."
                    }
                }
            }
            if (enabled) {
                NeoButton("Nonaktifkan", Modifier.weight(1f), fill = CardFill) {
                    if (pin1.isNotBlank() && SettingsStore.verifyAppLockPin(context, pin1)) {
                        SettingsStore.disableAppLock(context)
                        enabled = false
                        pin1 = ""
                        pin2 = ""
                        msg = "Kunci aplikasi dinonaktifkan."
                    } else {
                        msg = "Isi PIN saat ini di kolom pertama untuk menonaktifkan."
                    }
                }
            }
        }
    }
}
