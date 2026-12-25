#!/usr/bin/env bash
# Mosquitto (paquet Ubuntu), sans connexion anonyme :
#   1883  en clair, sur 127.0.0.1 seulement, pour les essais sur la VM ou par tunnel SSH
#   8883  en TLS : le serveur Java ne parle qu'en TLS, et /api/health teste ce port.
#         Avec le certificat Let's Encrypt (copié par le hook de 60-https.sh) : public, pour le Pi.
#         Sinon : 127.0.0.1 seulement, certificat auto-signé pour localhost.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_secrets

apt_install mosquitto mosquitto-clients
# Fichiers directement dans /etc/mosquitto/ : AppArmor interdit à Mosquitto les autres sous-dossiers
base=/etc/mosquitto/smartparking

if [ ! -f "$base.cert.pem" ]; then
  (umask 077
   openssl req -x509 -quiet -newkey rsa:2048 -nodes -days 3650 -subj "/CN=localhost" \
     -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" -keyout "$base.key.pem" -out "$base.cert.new")
  mv "$base.cert.new" "$base.cert.pem"
fi
chown root:mosquitto "$base.key.pem" "$base.cert.pem"
chmod 640 "$base.key.pem" "$base.cert.pem"
install -m 644 "$base.cert.pem" "$ETC/mqtt-ca.pem"   # vérifié par WildFly

# Mots de passe écrits puis hachés sur place (-U) : rien sur la ligne de commande
(umask 077
 printf 'pi:%s\nserver:%s\n' "$MQTT_PASSWORD_PI" "$MQTT_PASSWORD_SERVER" > "$base.passwd.new"
 mosquitto_passwd -U "$base.passwd.new")
chown root:mosquitto "$base.passwd.new"
chmod 640 "$base.passwd.new"
mv "$base.passwd.new" "$base.passwd"

cat > "$base.acl" <<'ACL'
# Droits par compte (docs/contrats.md §5.3)
user pi
topic write parking/P1/spots/#
topic write parking/P1/events
topic write parking/P1/pi/status
topic read parking/P1/config

user server
topic read parking/P1/#
topic write parking/P1/config
ACL
chown root:mosquitto "$base.acl"
chmod 640 "$base.acl"

if [ -f /etc/mosquitto/smartparking.le.cert.pem ]; then
  tls="listener 8883
certfile /etc/mosquitto/smartparking.le.cert.pem
keyfile /etc/mosquitto/smartparking.le.key.pem"
else
  tls="listener 8883 127.0.0.1
certfile $base.cert.pem
keyfile $base.key.pem"
fi

cat > /etc/mosquitto/conf.d/smartparking.conf <<CONF
# Écrit par infra/40-mosquitto.sh : ne pas modifier à la main
allow_anonymous false
password_file $base.passwd
acl_file $base.acl

listener 1883 127.0.0.1

$tls
CONF
systemctl enable -q mosquitto
systemctl reset-failed mosquitto   # après plusieurs échecs, systemd refuserait de redémarrer
systemctl restart mosquitto
wait_port 1883
wait_port 8883
info "Mosquitto prêt"
