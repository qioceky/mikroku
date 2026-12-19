package id.mikroku.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.data.MonitorRepo
import id.mikroku.data.RouterProfile
import id.mikroku.data.RouterStore
import id.mikroku.data.SettingsStore
import kotlinx.coroutines.launch

sealed interface Screen {
    data object Home : Screen
    data class EditRouter(val profile: RouterProfile?) : Screen
    data class Detail(val profile: RouterProfile) : Screen
    data object Guide : Screen
    data object RemoteVps : Screen
    data object About : Screen
}

@Composable
fun MikroKuApp() {
    val context = LocalContext.current
    val store = remember { RouterStore(context) }

    // Tema: pilihan user (Sistem/Terang/Gelap) menentukan palet aktif.
    LaunchedEffect(Unit) { ThemeState.mode = SettingsStore.themeMode(context) }
    val themeMode = ThemeState.mode
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    androidx.compose.runtime.SideEffect {
        mikroDark = when (themeMode) {
            1 -> false
            2 -> true
            else -> systemDark
        }
    }
    var routers by remember { mutableStateOf(store.load()) }
    // Bila penyimpanan router gagal dibaca, beri tahu user secara terbuka —
    // jangan sampai daftar tersimpan tampak "kosong" tanpa penjelasan.
    var storeError by remember { mutableStateOf(store.lastLoadError) }
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    // Kunci Aplikasi: bila aktif, daftar router tidak tampil sebelum dibuka
    // (per proses aplikasi — membuka kunci berlaku sampai aplikasi ditutup).
    var unlocked by remember { mutableStateOf(!SettingsStore.appLockEnabled(context)) }
    val statuses = remember { mutableStateMapOf<String, Boolean>() }
    val statusCheckedAt = remember { mutableStateMapOf<String, Long>() }
    val scope = rememberCoroutineScope()
    var prefill by remember { mutableStateOf<RouterProfile?>(null) }
    var prefillRequest by remember { mutableStateOf(0) }

    fun persist(updated: List<RouterProfile>) {
        routers = updated
        store.save(updated)
    }

    fun upsert(profile: RouterProfile) {
        persist(
            if (routers.any { it.id == profile.id }) routers.map { if (it.id == profile.id) profile else it }
            else routers + profile
        )
    }

    fun checkStatuses(force: Boolean = false) {
        // Cek status = login penuh ke tiap router. Tanpa jeda, tiap kembali
        // ke Home memicu login ke SEMUA router (log router penuh, router mati
        // memakan timeout) — beri jeda 90 detik kecuali dipaksa (tombol Segarkan).
        val now = System.currentTimeMillis()
        routers.forEach { profile ->
            if (profile.password.isBlank()) {
                statuses[profile.id] = false
                return@forEach
            }
            if (!force && now - (statusCheckedAt[profile.id] ?: 0L) < 90_000) return@forEach
            statusCheckedAt[profile.id] = now
            scope.launch {
                val (fp, tunnelFp) = try {
                    MonitorRepo.testConnection(profile)
                } catch (e: Exception) {
                    statuses[profile.id] = false
                    return@launch
                }
                statuses[profile.id] = true
                val learnCert = fp != null && profile.certFingerprint == null
                val learnTunnel = tunnelFp != null && profile.sshTunnelFingerprint == null
                if (learnCert || learnTunnel) {
                    persist(routers.map {
                        if (it.id == profile.id) it.copy(
                            certFingerprint = if (learnCert) fp else it.certFingerprint,
                            sshTunnelFingerprint = if (learnTunnel) tunnelFp else it.sshTunnelFingerprint
                        ) else it
                    })
                }
            }
        }
    }

    MikroKuTheme {
        // safeDrawingPadding: konten tidak lagi tertutup status bar / bar
        // navigasi (Android 15 menggambar edge-to-edge secara bawaan).
        Box(Modifier.fillMaxSize().background(Paper).safeDrawingPadding()) {
            if (!unlocked) {
                LockScreen(onUnlocked = { unlocked = true })
            } else {
            AnimatedContent(
                targetState = screen,
                transitionSpec = {
                    // Maju (membuka layar) geser dari kanan; kembali sebaliknya.
                    val forward = screenDepth(targetState) >= screenDepth(initialState)
                    (fadeIn(tween(190)) + slideInHorizontally(tween(230)) { w ->
                        if (forward) w / 6 else -w / 6
                    }).togetherWith(
                        fadeOut(tween(150)) + slideOutHorizontally(tween(190)) { w ->
                            if (forward) -w / 6 else w / 6
                        }
                    )
                },
                label = "transisiLayar"
            ) { s ->
            when (s) {
                is Screen.Home -> {
                    LaunchedEffect(routers.size) { checkStatuses() }
                    HomeScreen(
                        routers = routers,
                        statuses = statuses,
                        prefill = prefill,
                        prefillRequest = prefillRequest,
                        onConnect = { session, saveAs ->
                            if (saveAs != null) upsert(saveAs)
                            screen = Screen.Detail(session)
                        },
                        onSaveOnly = { upsert(it) },
                        onOpenSaved = { profile ->
                            if (profile.password.isBlank()) {
                                // Password memang tidak disimpan — minta lewat form masuk.
                                prefill = profile
                                prefillRequest++
                            } else {
                                screen = Screen.Detail(profile)
                            }
                        },
                        onEditSaved = { screen = Screen.EditRouter(it) },
                        onRefreshSaved = { statuses.clear(); checkStatuses(force = true) },
                        onGuide = { screen = Screen.Guide },
                        onRemoteVps = { screen = Screen.RemoteVps },
                        onAbout = { screen = Screen.About }
                    )
                }
                is Screen.EditRouter -> RouterEditScreen(
                    initial = s.profile,
                    existingGroups = routers.map { it.group }
                        .filter { it.isNotBlank() }.distinct().sorted(),
                    onBack = { screen = Screen.Home },
                    onSave = { saved ->
                        upsert(saved)
                        screen = Screen.Home
                    },
                    onDelete = { toDelete ->
                        persist(routers.filter { it.id != toDelete.id })
                        screen = Screen.Home
                    }
                )
                is Screen.Detail -> RouterDetailScreen(
                    profile = s.profile,
                    onBack = { screen = Screen.Home },
                    onFingerprintLearned = { fp ->
                        if (routers.any { it.id == s.profile.id }) {
                            persist(routers.map { if (it.id == s.profile.id) it.copy(certFingerprint = fp) else it })
                        }
                    },
                    onSshFingerprintLearned = { fp ->
                        if (routers.any { it.id == s.profile.id }) {
                            persist(routers.map { if (it.id == s.profile.id) it.copy(sshFingerprint = fp) else it })
                        }
                    },
                    onSshTunnelFingerprintLearned = { fp ->
                        if (routers.any { it.id == s.profile.id }) {
                            persist(routers.map { if (it.id == s.profile.id) it.copy(sshTunnelFingerprint = fp) else it })
                        }
                    }
                )
                is Screen.Guide -> GuideScreen(onBack = { screen = Screen.Home })
                is Screen.RemoteVps -> RemoteVpsScreen(
                    routers = routers,
                    onBack = { screen = Screen.Home },
                    onDeleteRemoteProfile = { sshHost ->
                        val updated = routers.filterNot {
                            it.viaSshTunnel && it.sshHost == sshHost
                        }
                        if (updated.size != routers.size) {
                            persist(updated)
                            true
                        } else {
                            false
                        }
                    },
                    onCreateRemoteProfile = { profile ->
                        val existing = routers.firstOrNull {
                            it.viaSshTunnel && it.host == profile.host &&
                                it.sshHost == profile.sshHost
                        }
                        if (existing != null) {
                            // Sudah ada: jangan duplikat; sidik jari yang baru
                            // dipelajari tetap disimpan bila belum ada.
                            if (existing.sshTunnelFingerprint == null &&
                                profile.sshTunnelFingerprint != null
                            ) {
                                persist(routers.map {
                                    if (it.id == existing.id) {
                                        it.copy(sshTunnelFingerprint = profile.sshTunnelFingerprint)
                                    } else {
                                        it
                                    }
                                })
                            }
                            false
                        } else {
                            upsert(profile)
                            true
                        }
                    }
                )
                is Screen.About -> AboutScreen(onBack = { screen = Screen.Home })
            }
            }
            storeError?.let { err ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { storeError = null },
                    title = { Text("Penyimpanan router bermasalah", fontWeight = FontWeight.Bold) },
                    text = { Text(err, fontSize = 13.sp) },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = { storeError = null }) {
                            Text("Mengerti", fontWeight = FontWeight.Bold)
                        }
                    }
                )
            }
            }
        }
    }
}

@Composable
fun SmallHeaderButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(CardFill, RoundedCornerShape(10.dp))
            .border(2.dp, Ink, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun RouterCard(
    profile: RouterProfile,
    online: Boolean?,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier
) {
    NeoCard(modifier = modifier, onClick = onOpen) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Row {
                StatusDot(online, Modifier.padding(top = 5.dp, end = 8.dp))
                Column {
                    Text(profile.name, fontWeight = FontWeight.Black, fontSize = 16.sp)
                    Text(
                        "${profile.host}:${profile.port} • ${when (profile.connMethod) { id.mikroku.data.ConnMethod.WINBOX -> "WinBox"; id.mikroku.data.ConnMethod.API_SSL -> "API-SSL"; id.mikroku.data.ConnMethod.API -> "API" }}${if (profile.viaSshTunnel) " via SSH" else ""} • ${profile.username}",
                        color = Muted, fontSize = 12.sp
                    )
                    if (profile.note.isNotBlank()) {
                        Text(profile.note, color = Muted, fontSize = 12.sp)
                    }
                    if (profile.password.isBlank()) {
                        Text("Password tidak disimpan — ketuk untuk login", color = Muted, fontSize = 12.sp)
                    }
                }
            }
            Text(
                when (online) {
                    true -> "Online"
                    false -> "Offline"
                    null -> "…"
                },
                fontWeight = FontWeight.Bold, fontSize = 12.sp,
                color = when (online) {
                    true -> MikroGreen
                    false -> MikroRed
                    null -> Muted
                }
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ketuk kartu untuk membuka dashboard • ", color = Muted, fontSize = 11.sp)
            Text(
                "Ubah",
                color = Ink, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable { onEdit() }
            )
        }
        if (profile.connMethod == id.mikroku.data.ConnMethod.API) {
            Spacer(Modifier.height(4.dp))
            Text(
                "Mode API polos (8728): password terkirim tanpa enkripsi — hanya untuk LAN tepercaya/VPN.",
                color = MikroRed, fontSize = 11.sp
            )
        }
    }
}

/** Kedalaman layar untuk arah transisi: Beranda paling luar. */
private fun screenDepth(s: Screen): Int = when (s) {
    is Screen.Home -> 0
    else -> 1
}
