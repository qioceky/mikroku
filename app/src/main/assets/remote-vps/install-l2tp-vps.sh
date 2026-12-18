#!/usr/bin/env bash
# Install L2TP/IPsec server (strongSwan + xl2tpd) for MikroTik RouterOS v6 remote.
# Secrets are generated on the VPS and stored root-only; never printed.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive

CRED_FILE=/root/mikrotik-vpn-credentials.txt
VPS_IP="${VPS_IP:-$(hostname -I | awk '{print $1}')}"
CHECK_SERVICES="${CHECK_SERVICES:-}"
BACKUP_DIR="/root/backup-l2tp-$(date +%Y%m%d%H%M%S)"

echo "== apt install =="
apt-get update -qq </dev/null
apt-get install -y -qq strongswan xl2tpd ppp </dev/null

echo "== credentials =="
if [ -f "$CRED_FILE" ]; then
  # shellcheck disable=SC1090
  . "$CRED_FILE"
  echo "reuse existing credentials file"
else
  umask 077
  IPSEC_PSK="$(openssl rand -hex 24)"
  VPN_PASSWORD="$(openssl rand -hex 16)"
  cat > "$CRED_FILE" <<EOF
IPSEC_PSK=$IPSEC_PSK
VPN_USER=mikrotik
VPN_PASSWORD=$VPN_PASSWORD
VPS_IP=$VPS_IP
MIKROTIK_TUNNEL_IP=10.10.10.2
VPS_TUNNEL_IP=10.10.10.1
EOF
  chmod 600 "$CRED_FILE"
  echo "generated new credentials file (root-only)"
fi

echo "== backup existing config =="
mkdir -p "$BACKUP_DIR"
for f in /etc/ipsec.conf /etc/ipsec.secrets /etc/xl2tpd/xl2tpd.conf \
         /etc/ppp/options.xl2tpd /etc/ppp/chap-secrets; do
  [ -f "$f" ] && cp -a "$f" "$BACKUP_DIR/"
done
echo "backup: $BACKUP_DIR"

echo "== write config =="
cat > /etc/ipsec.conf <<'EOF'
config setup
    uniqueids=no

conn L2TP-PSK
    authby=secret
    keyexchange=ikev1
    type=transport
    left=%any
    leftprotoport=17/1701
    right=%any
    rightprotoport=17/%any
    ike=aes128-sha1-modp1024,aes256-sha1-modp2048,3des-sha1-modp1024!
    esp=aes256-sha1-modp1024,aes128-sha1-modp1024,3des-sha1-modp1024!
    rekey=no
    dpddelay=30s
    dpdtimeout=120s
    dpdaction=clear
    auto=add
EOF

printf ': PSK "%s"\n' "$IPSEC_PSK" > /etc/ipsec.secrets

cat > /etc/xl2tpd/xl2tpd.conf <<'EOF'
[global]
port = 1701
ipsec saref = no
access control = no

[lns default]
ip range = 10.10.10.2-10.10.10.20
local ip = 10.10.10.1
require authentication = yes
refuse pap = yes
refuse chap = yes
name = l2tp-vps
ppp debug = no
pppoptfile = /etc/ppp/options.xl2tpd
length bit = yes
EOF

cat > /etc/ppp/options.xl2tpd <<'EOF'
require-mschap-v2
ms-dns 1.1.1.1
asyncmap 0
auth
lock
hide-password
name l2tp-vps
proxyarp
lcp-echo-interval 30
lcp-echo-failure 4
mtu 1400
mru 1400
EOF

printf 'mikrotik l2tp-vps "%s" 10.10.10.2\n' "$VPN_PASSWORD" > /etc/ppp/chap-secrets
chmod 600 /etc/ipsec.secrets /etc/ppp/chap-secrets "$CRED_FILE"
unset IPSEC_PSK VPN_PASSWORD

cat > /etc/sysctl.d/99-l2tp-vps.conf <<'EOF'
net.ipv4.ip_forward=1
EOF
sysctl -q -p /etc/sysctl.d/99-l2tp-vps.conf

echo "== firewall (persistent via systemd oneshot) =="
cat > /usr/local/sbin/mikrotik-l2tp-firewall.sh <<'EOF'
#!/bin/sh
# UDP 500/4500 open for IKE/NAT-T; UDP 1701 only for IPsec-encapsulated packets.
iptables -C INPUT -p udp --dport 500 -j ACCEPT 2>/dev/null || \
  iptables -I INPUT 1 -p udp --dport 500 -j ACCEPT
iptables -C INPUT -p udp --dport 4500 -j ACCEPT 2>/dev/null || \
  iptables -I INPUT 1 -p udp --dport 4500 -j ACCEPT
iptables -C INPUT -p udp --dport 1701 -m policy --dir in --pol ipsec -j ACCEPT 2>/dev/null || \
  iptables -I INPUT 1 -p udp --dport 1701 -m policy --dir in --pol ipsec -j ACCEPT
iptables -C INPUT -p udp --dport 1701 -j DROP 2>/dev/null || \
  iptables -I INPUT 4 -p udp --dport 1701 -j DROP
EOF
chmod 750 /usr/local/sbin/mikrotik-l2tp-firewall.sh

cat > /etc/systemd/system/mikrotik-l2tp-firewall.service <<'EOF'
[Unit]
Description=Firewall rules for MikroTik L2TP/IPsec
After=network-pre.target
Before=xl2tpd.service strongswan-starter.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/mikrotik-l2tp-firewall.sh

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable mikrotik-l2tp-firewall.service >/dev/null 2>&1
systemctl restart mikrotik-l2tp-firewall.service

echo "== services =="
systemctl enable xl2tpd strongswan-starter >/dev/null 2>&1
systemctl restart xl2tpd
systemctl restart strongswan-starter
sleep 3

echo "== verify =="
for s in mikrotik-l2tp-firewall xl2tpd strongswan-starter; do
  printf '%s=%s\n' "$s" "$(systemctl is-active "$s")"
done
ss -lunp | grep -E ':(500|4500|1701)[[:space:]]' || echo "PORTS MISSING"
ipsec status 2>/dev/null | head -5 || true
echo "-- optional existing-service check (CHECK_SERVICES) --"
for s in $CHECK_SERVICES; do
  printf '%s=%s\n' "$s" "$(systemctl is-active "$s" 2>/dev/null || echo unknown)"
done
ls -l "$CRED_FILE"
echo "INSTALL_OK"
