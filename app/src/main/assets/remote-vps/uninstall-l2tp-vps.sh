#!/usr/bin/env bash
# Uninstall L2TP/IPsec server (strongSwan + xl2tpd) yang dipasang
# install-l2tp-vps.sh untuk remote MikroTik RouterOS v6.
# Kebalikan persis script pasang, idempoten: aman diulang walau sebagian
# sudah hilang. Config dibackup dulu ke /root/backup-uninstall-l2tp-<ts>.
# Folder backup lama /root/backup-l2tp-* dan WireGuard tidak disentuh.
# Opsi: REMOVE_PACKAGES=1 sekalian mencopot paket strongswan + xl2tpd
# (ppp tidak dicopot, bisa dipakai hal lain).
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

CRED_FILE=/root/mikrotik-vpn-credentials.txt
REMOVE_PACKAGES="${REMOVE_PACKAGES:-0}"
BACKUP_DIR="/root/backup-uninstall-l2tp-$(date +%Y%m%d%H%M%S)"

CONFIG_FILES="/etc/ipsec.conf /etc/ipsec.secrets /etc/xl2tpd/xl2tpd.conf \
/etc/ppp/options.xl2tpd /etc/ppp/chap-secrets /etc/sysctl.d/99-l2tp-vps.conf \
/usr/local/sbin/mikrotik-l2tp-firewall.sh \
/etc/systemd/system/mikrotik-l2tp-firewall.service $CRED_FILE"

echo "== backup config =="
mkdir -p "$BACKUP_DIR"
for f in $CONFIG_FILES; do
  [ -f "$f" ] && cp -a "$f" "$BACKUP_DIR/"
done
echo "BACKUP_DIR=$BACKUP_DIR"

echo "== stop services =="
for s in xl2tpd strongswan-starter mikrotik-l2tp-firewall; do
  systemctl stop "$s" >/dev/null 2>&1 || true
  systemctl disable "$s" >/dev/null 2>&1 || true
  echo "$s stopped+disabled (or already absent)"
done

echo "== remove firewall rules =="
# Hapus persis aturan yang dipasang script pasang, berulang sampai habis.
# Chain tidak di-flush: aturan lain milik pengguna tetap utuh.
while iptables -C INPUT -p udp --dport 500 -j ACCEPT 2>/dev/null; do
  iptables -D INPUT -p udp --dport 500 -j ACCEPT
done
while iptables -C INPUT -p udp --dport 4500 -j ACCEPT 2>/dev/null; do
  iptables -D INPUT -p udp --dport 4500 -j ACCEPT
done
while iptables -C INPUT -p udp --dport 1701 -m policy --dir in --pol ipsec -j ACCEPT 2>/dev/null; do
  iptables -D INPUT -p udp --dport 1701 -m policy --dir in --pol ipsec -j ACCEPT
done
while iptables -C INPUT -p udp --dport 1701 -j DROP 2>/dev/null; do
  iptables -D INPUT -p udp --dport 1701 -j DROP
done
echo "firewall rules removed"

echo "== remove config =="
for f in $CONFIG_FILES; do
  rm -f "$f"
done
rm -f /tmp/mikroku-install-l2tp-vps.sh
systemctl daemon-reload
# Nilai net.ipv4.ip_forward yang sedang jalan sengaja tidak dimatikan:
# bisa dipakai layanan lain (mis. WireGuard); file sysctl-nya sudah
# dihapus, jadi sesudah reboot kembali ke bawaan sistem.
echo "config removed"

if [ "$REMOVE_PACKAGES" = "1" ]; then
  echo "== apt remove =="
  apt-get remove -y -qq strongswan xl2tpd </dev/null
  echo "packages removed (ppp kept)"
fi

echo "== verify =="
FAIL=0
for s in xl2tpd strongswan-starter; do
  STATE="$(systemctl is-active "$s" 2>/dev/null || true)"
  printf '%s=%s\n' "$s" "${STATE:-unknown}"
  [ "$STATE" = "active" ] && FAIL=1
done
if ss -lun | grep -Eq ':(500|4500|1701)[[:space:]]'; then
  echo "PORTS STILL LISTENING"
  ss -lun | grep -E ':(500|4500|1701)[[:space:]]' || true
  FAIL=1
else
  echo "ports 500/4500/1701 closed"
fi
if [ "$FAIL" != "0" ]; then
  echo "UNINSTALL_INCOMPLETE"
  exit 1
fi
echo "UNINSTALL_OK"
