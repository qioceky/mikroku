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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.mikroku.api.MikrotikClient
import id.mikroku.data.SessionManager
import id.mikroku.winbox.WinboxClient
import kotlinx.coroutines.launch

/** Satu kolom pada form tambah/edit. */
data class CrudField(
    /** Nama atribut RouterOS, mis. "address", "max-limit". */
    val key: String,
    val label: String,
    val initial: String = "",
    val hint: String = "",
    val required: Boolean = false,
    /** Pilihan cepat (chips) di bawah kolom; nilai tetap bisa diketik bebas. */
    val options: List<String> = emptyList(),
    /** Saat edit: nilai kosong berarti JANGAN diubah (mis. password). */
    val skipBlankOnEdit: Boolean = false,
    /** Kolom password: teks disamarkan + ada tombol Lihat/Tutup. */
    val isPassword: Boolean = false
)

/** Spesifikasi satu form tambah/edit beserta cara mengirimnya ke router. */
class CrudFormSpec(
    val title: String,
    val isEdit: Boolean,
    val fields: List<CrudField>,
    /** Kirim nilai form (sudah disaring) ke router; lempar exception bila gagal. */
    val submit: suspend (MikrotikClient, Map<String, String>) -> Unit,
    /**
     * Jalur tulis WinBox (v1.7.0). Bila null pada profil WinBox, simpan
     * memakai jalur API dan melempar pesan jujur WINBOX_UNSUPPORTED.
     */
    val submitWinbox: (suspend (WinboxClient, Map<String, String>) -> Unit)? = null
)

/**
 * Layar form generik untuk tambah/edit entri (v0.4).
 * Pengiriman memakai runNoRetry: aksi tulis tidak diulang otomatis.
 */
@Composable
fun CrudFormScreen(
    spec: CrudFormSpec,
    manager: SessionManager,
    onDone: () -> Unit,
    onCancel: () -> Unit
) {
    val values = remember(spec) {
        mutableStateMapOf<String, String>().apply {
            spec.fields.forEach { put(it.key, it.initial) }
        }
    }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun save() {
        if (saving) return
        val missing = spec.fields.firstOrNull { it.required && (values[it.key] ?: "").isBlank() }
        if (missing != null) {
            error = "Kolom \"${missing.label}\" wajib diisi."
            return
        }
        // Saat edit, kolom skipBlankOnEdit yang kosong dibuang dari payload
        // (artinya: jangan diubah). Kolom lain tetap dikirim walau kosong
        // (artinya: kosongkan di router).
        val effective: Map<String, String> = if (spec.isEdit) {
            values.filter { (k, v) ->
                v.isNotBlank() ||
                    spec.fields.firstOrNull { it.key == k }?.skipBlankOnEdit != true
            }
        } else {
            values.toMap()
        }
        scope.launch {
            saving = true
            error = null
            try {
                // Tulis SEKALI tanpa pengulangan otomatis (runNoRetry /
                // runWinboxNoRetry): hasil tulis yang putus di tengah
                // ambigu — mengulang bisa menggandakan data.
                if (manager.isWinbox) {
                    val wb = spec.submitWinbox
                    if (wb != null) manager.runWinboxNoRetry { wb(it, effective) }
                    else manager.runNoRetry { spec.submit(it, effective) }
                } else {
                    manager.runNoRetry { spec.submit(it, effective) }
                }
                onDone()
            } catch (e: Exception) {
                error = friendlyError(e)
            }
            saving = false
        }
    }

    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            NeoIconButton(Fa.ARROW_LEFT) { onCancel() }
            Text(spec.title, fontWeight = FontWeight.Black, fontSize = 16.sp, modifier = Modifier.padding(start = 10.dp))
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(spec.fields, key = { it.key }) { field ->
                var shown by remember(field.key) { mutableStateOf(false) }
                Column {
                    OutlinedTextField(
                        values[field.key] ?: "",
                        { values[field.key] = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(field.label + if (field.required) " *" else "") },
                        supportingText = { if (field.hint.isNotBlank()) Text(field.hint) },
                        visualTransformation = if (field.isPassword && !shown)
                            androidx.compose.ui.text.input.PasswordVisualTransformation()
                        else androidx.compose.ui.text.input.VisualTransformation.None,
                        // Tombol Lihat/Tutup hanya bila kolom ADA isinya — pada
                        // kolom kosong (mis. password User RouterOS yang memang
                        // tidak bisa dibaca dari router) tombol itu menyesatkan.
                        trailingIcon = if (field.isPassword && (values[field.key] ?: "").isNotEmpty()) {
                            {
                                Text(
                                    if (shown) "Tutup" else "Lihat",
                                    fontWeight = FontWeight.Bold, fontSize = 12.sp,
                                    modifier = Modifier
                                        .clickable { shown = !shown }
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        } else null
                    )
                    if (field.options.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (opt in field.options) {
                                val active = (values[field.key] ?: "") == opt
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (active) MikroYellow else CardFill)
                                        .border(2.dp, Ink, RoundedCornerShape(8.dp))
                                        .clickable { values[field.key] = opt }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(opt, fontWeight = FontWeight.Black, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
            item {
                error?.let {
                    Text(it, color = MikroRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    NeoButton("Batal", Modifier.weight(1f), fill = CardFill) { onCancel() }
                    NeoButton(
                        if (saving) "Menyimpan…" else "Simpan",
                        Modifier.weight(1f),
                        enabled = !saving
                    ) { save() }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
