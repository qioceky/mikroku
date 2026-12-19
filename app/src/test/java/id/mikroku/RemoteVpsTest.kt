package id.mikroku

import id.mikroku.data.RemoteVpsRepo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Perintah MikroTik Pandu Remote VPS: terisi benar + versi tersamar bersih. */
class RemoteVpsTest {

    private val creds = RemoteVpsRepo.VpsCredentials(
        ipsecPsk = "psk-rahasia-123",
        vpnUser = "mikrotik",
        vpnPassword = "password-rahasia-456",
        vpsIp = "203.0.113.10",
        routerTunnelIp = "10.10.10.2"
    )

    @Test
    fun perintahTerisiPlaceholder() {
        val cmd = creds.mikrotikCommand("203.0.113.10")
        assertTrue(cmd.contains("/interface l2tp-client add name=l2tp-vps"))
        assertTrue(cmd.contains("connect-to=203.0.113.10"))
        assertTrue(cmd.contains("user=mikrotik"))
        assertTrue(cmd.contains("password=\"password-rahasia-456\""))
        assertTrue(cmd.contains("ipsec-secret=\"psk-rahasia-123\""))
        assertTrue(cmd.contains("use-ipsec=yes"))
        assertTrue(cmd.contains("add-default-route=no"))
        assertTrue(cmd.contains("allow=mschap2"))
        assertFalse(cmd.contains("<VPS_IP>"))
        assertFalse(cmd.contains("<VPN_PASSWORD>"))
        assertFalse(cmd.contains("<IPSEC_PSK>"))
    }

    @Test
    fun penandaUninstallSukses() {
        val markers = RemoteVpsRepo.parseUninstallMarkers(
            listOf(
                "== backup config ==",
                "BACKUP_DIR=/root/backup-uninstall-l2tp-20261219120000",
                "== verify ==",
                "xl2tpd=inactive",
                "strongswan-starter=inactive",
                "ports 500/4500/1701 closed",
                "UNINSTALL_OK"
            )
        )
        assertTrue(markers.ok)
        assertTrue(markers.backupDir == "/root/backup-uninstall-l2tp-20261219120000")
    }

    @Test
    fun penandaUninstallBelumTuntas() {
        val markers = RemoteVpsRepo.parseUninstallMarkers(
            listOf("== verify ==", "PORTS STILL LISTENING", "UNINSTALL_INCOMPLETE")
        )
        assertFalse(markers.ok)
        assertTrue(markers.backupDir == null)
    }

    @Test
    fun versiTersamarTanpaRahasia() {
        val masked = creds.mikrotikCommandMasked("203.0.113.10")
        assertFalse(masked.contains("psk-rahasia-123"))
        assertFalse(masked.contains("password-rahasia-456"))
        assertTrue(masked.contains("connect-to=203.0.113.10"))
    }
}
