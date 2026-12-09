package id.mikroku.data

import id.mikroku.api.MikrotikClient
import id.mikroku.winbox.WinboxClient
import org.json.JSONObject
import java.util.UUID

/** Metode koneksi ke router: API biner polos, API-SSL, atau WinBox (8291). */
enum class ConnMethod { API, API_SSL, WINBOX }

/** Satu router yang disimpan pengguna. Password hanya ada di penyimpanan terenkripsi. */
data class RouterProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int,
    val useSsl: Boolean,
    val username: String,
    val password: String,
    /** Metode koneksi ("API"/"API_SSL"/"WINBOX"); kosong = turunkan dari useSsl (profil lama). */
    val method: String = "",
    val note: String = "",
    /**
     * Grup profil sebagai path bertingkat, mis. "Sekolah" atau
     * "Sekolah/Kelas" (pemisah "/"). Kosong = tanpa grup (tingkat atas).
     */
    val group: String = "",
    /** Sidik jari sertifikat api-ssl (TOFU); null bila belum pernah konek SSL. */
    val certFingerprint: String? = null,
    /** Sidik jari kunci host SSH untuk SFTP (TOFU); null bila belum pernah transfer. */
    val sshFingerprint: String? = null,
    /**
     * Remote via SSH: MikroKu menyambung SSH ke VPS dulu, lalu meneruskan
     * (local port forward) ke [host]:[port] sebagaimana terlihat dari VPS
     * (mis. IP tunnel router 10.10.10.2:8291). Tanpa ini, [host] dihubungi
     * langsung dari HP.
     */
    val sshTunnel: Boolean = false,
    /** Alamat VPS untuk tunnel SSH. */
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUsername: String = "root",
    val sshPassword: String = "",
    /** Sidik jari kunci host VPS (TOFU); null bila belum pernah konek. */
    val sshTunnelFingerprint: String? = null
) {
    /** True bila koneksi ke router harus lewat tunnel SSH ke VPS. */
    val viaSshTunnel: Boolean get() = sshTunnel && sshHost.isNotBlank()
    /** Metode koneksi efektif; profil lama tanpa field method diturunkan dari useSsl. */
    val connMethod: ConnMethod
        get() = when (method) {
            "WINBOX" -> ConnMethod.WINBOX
            "API_SSL" -> ConnMethod.API_SSL
            "API" -> ConnMethod.API
            else -> if (useSsl) ConnMethod.API_SSL else ConnMethod.API
        }

    val defaultPort: Int
        get() = when (connMethod) {
            ConnMethod.WINBOX -> WinboxClient.DEFAULT_PORT
            ConnMethod.API_SSL -> MikrotikClient.DEFAULT_PORT_SSL
            ConnMethod.API -> MikrotikClient.DEFAULT_PORT_PLAIN
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("host", host)
        put("port", port)
        put("useSsl", useSsl)
        put("method", connMethod.name)
        put("username", username)
        put("password", password)
        put("note", note)
        put("group", group)
        if (certFingerprint != null) put("certFingerprint", certFingerprint)
        if (sshFingerprint != null) put("sshFingerprint", sshFingerprint)
        put("sshTunnel", sshTunnel)
        put("sshHost", sshHost)
        put("sshPort", sshPort)
        put("sshUsername", sshUsername)
        put("sshPassword", sshPassword)
        if (sshTunnelFingerprint != null) put("sshTunnelFingerprint", sshTunnelFingerprint)
    }

    companion object {
        fun fromJson(o: JSONObject): RouterProfile = RouterProfile(
            id = o.optString("id", UUID.randomUUID().toString()),
            name = o.optString("name", "Router"),
            host = o.optString("host", ""),
            port = o.optInt("port", MikrotikClient.DEFAULT_PORT_PLAIN),
            useSsl = o.optBoolean("useSsl", false),
            method = o.optString("method", ""),
            username = o.optString("username", "admin"),
            password = o.optString("password", ""),
            note = o.optString("note", ""),
            group = o.optString("group", ""),
            certFingerprint = if (o.has("certFingerprint")) o.optString("certFingerprint") else null,
            sshFingerprint = if (o.has("sshFingerprint")) o.optString("sshFingerprint") else null,
            sshTunnel = o.optBoolean("sshTunnel", false),
            sshHost = o.optString("sshHost", ""),
            sshPort = o.optInt("sshPort", 22),
            sshUsername = o.optString("sshUsername", "root"),
            sshPassword = o.optString("sshPassword", ""),
            sshTunnelFingerprint = if (o.has("sshTunnelFingerprint")) o.optString("sshTunnelFingerprint") else null
        )
    }
}
