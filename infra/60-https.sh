#!/usr/bin/env bash
# HTTPS public servi par WildFly, sans Nginx : certificat Let's Encrypt pour DOMAIN (config.env).
#   - certbot en mode autonome sur le port 80 (libre : WildFly ne l'utilise pas) ;
#   - WildFly : HTTPS sur 0.0.0.0:443 (TLS 1.3 et 1.2), HTTP reste sur 127.0.0.1:8080 (deploy.sh) ;
#   - Mosquitto : 8883 public avec le même certificat, pour le Raspberry Pi (voir 40-mosquitto.sh).
# Renouvellement automatique (timer de certbot) : le hook reconstruit les fichiers et redémarre les services.
# Prérequis : DNS de DOMAIN vers la VM, ports 80 et 443 ouverts dans le groupe de sécurité AWS.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_config
load_secrets
: "${HTTPS_KEYSTORE_PASSWORD:?manquant : relancer 20-secrets.sh}"
[ "$DOMAIN" != parking.example.org ] || die "DOMAIN est encore la valeur d'exemple dans infra/config.env"

apt_install certbot

# Hook autonome (aucun lien vers ce dépôt) : il tourne aussi à chaque renouvellement.
# Fichiers d'abord écrits sous un autre nom : un service ne lit jamais un fichier à moitié écrit.
hook=/etc/letsencrypt/renewal-hooks/deploy/smartparking.sh
install -d -m 755 "$(dirname "$hook")"
cat > "$hook" <<HOOK
#!/usr/bin/env bash
# Écrit par infra/60-https.sh : ne pas modifier à la main.
# Après chaque certificat Let's Encrypt : keystore de WildFly et copie pour Mosquitto.
set -euo pipefail
set -a   # openssl lit le mot de passe dans l'environnement, jamais sur la ligne de commande
. $SECRETS
set +a
live=/etc/letsencrypt/live/$DOMAIN
umask 077
openssl pkcs12 -export -in "\$live/fullchain.pem" -inkey "\$live/privkey.pem" -name https \\
  -passout env:HTTPS_KEYSTORE_PASSWORD -out $ETC/https.p12.new
chown root:wildfly $ETC/https.p12.new
chmod 640 $ETC/https.p12.new
mv $ETC/https.p12.new $ETC/https.p12
for f in cert:fullchain key:privkey; do
  install -o root -g mosquitto -m 640 "\$live/\${f#*:}.pem" "/etc/mosquitto/smartparking.le.\${f%%:*}.pem"
done
# Pas lors de la première installation (60-https.sh redémarre lui-même) : seulement au renouvellement.
if [ -n "\${RENEWED_LINEAGE:-}" ]; then
  systemctl restart mosquitto
  systemctl restart wildfly
fi
HOOK
chmod 700 "$hook"

if [ ! -f "/etc/letsencrypt/live/$DOMAIN/fullchain.pem" ]; then
  # Sans adresse email : aucune donnée personnelle chez Let's Encrypt (pas d'avis d'expiration, le
  # renouvellement est automatique).
  certbot certonly --standalone --non-interactive --agree-tos --register-unsafely-without-email \
    --preferred-challenges http -d "$DOMAIN"
fi
bash "$hook"

# Mosquitto voit maintenant le certificat : 8883 passe en public (40-mosquitto.sh).
bash "$INFRA_DIR/40-mosquitto.sh"

# WildFly arrêté : configuration hors ligne (embed-server), comme dans 50-wildfly.sh
systemctl stop wildfly
JAVA_HOME=$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")
tmp=$(mktemp -d)
trap 'rm -rf "${tmp:?}"' EXIT
chown wildfly "$tmp"
# Le mot de passe du keystore est dans standalone.xml (lisible par wildfly) : sans le fichier
# https.p12 (640, root:wildfly), il ne sert à rien.
cat > "$tmp/https.cli" <<CLI
embed-server --std-out=discard
if (outcome != success) of /subsystem=elytron/key-store=letsencryptKS:read-resource
  /subsystem=elytron/key-store=letsencryptKS:add(path=$ETC/https.p12, type=PKCS12, credential-reference={clear-text="$HTTPS_KEYSTORE_PASSWORD"})
end-if
if (outcome != success) of /subsystem=elytron/key-manager=letsencryptKM:read-resource
  /subsystem=elytron/key-manager=letsencryptKM:add(key-store=letsencryptKS, credential-reference={clear-text="$HTTPS_KEYSTORE_PASSWORD"})
end-if
if (outcome != success) of /subsystem=elytron/server-ssl-context=letsencryptSSC:read-resource
  /subsystem=elytron/server-ssl-context=letsencryptSSC:add(key-manager=letsencryptKM, protocols=["TLSv1.3", "TLSv1.2"])
end-if
if (outcome != success) of /interface=public-https:read-resource
  /interface=public-https:add(any-address=true)
end-if
# Elytron n'active TLS 1.3 que si ses suites sont nommées
/subsystem=elytron/server-ssl-context=letsencryptSSC:write-attribute(name=cipher-suite-names, value="TLS_AES_256_GCM_SHA384:TLS_AES_128_GCM_SHA256:TLS_CHACHA20_POLY1305_SHA256")
/subsystem=undertow/server=default-server/https-listener=https:write-attribute(name=ssl-context, value=letsencryptSSC)
/socket-binding-group=standard-sockets/socket-binding=https:write-attribute(name=interface, value=public-https)
/socket-binding-group=standard-sockets/socket-binding=https:write-attribute(name=port, value=443)
stop-embedded-server
CLI
chown wildfly "$tmp/https.cli"
(cd /tmp && runuser -u wildfly -- env JAVA_HOME="$JAVA_HOME" JAVA_OPTS="-Duser.home=/tmp" \
  "$WILDFLY_HOME/bin/jboss-cli.sh" --file="$tmp/https.cli")

# 50-wildfly.sh récrit wildfly.env (MQTT_TLS_HOSTNAME = DOMAIN) et le service (droit d'ouvrir le
# port 443), puis démarre WildFly.
bash "$INFRA_DIR/50-wildfly.sh"
wait_port 443
info "HTTPS prêt : https://$DOMAIN/ (renouvellement : certbot renew --dry-run)"
