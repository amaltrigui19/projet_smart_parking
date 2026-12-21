#!/usr/bin/env bash
# WildFly 42.0.1.Final dans /opt/wildfly, service systemd. HTTP sur 127.0.0.1 ; HTTPS public
# sur le port 443 une fois 60-https.sh passé (le service a le droit d'ouvrir un port < 1024).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_config
load_secrets

VERSION=42.0.1.Final
SHA256=c481c58b9e090fa34e3e06ebe5fea56b8dd2793fc7afc76757818b5e01a6cdc5
URL=https://github.com/wildfly/wildfly/releases/download/$VERSION/wildfly-$VERSION.tar.gz

tmp=$(mktemp -d /opt/wildfly-install.XXXXXX)
trap 'rm -rf "${tmp:?}"' EXIT
chmod 755 "$tmp"

if [ ! -d "$WILDFLY_HOME" ]; then
  curl -fsSL --retry 3 "$URL" -o "$tmp/wildfly.tar.gz"
  echo "$SHA256  $tmp/wildfly.tar.gz" | sha256sum -c --quiet || die "archive WildFly corrompue"
  tar xzf "$tmp/wildfly.tar.gz" -C "$tmp" --no-same-owner
  echo "$VERSION" > "$tmp/wildfly-$VERSION/.smartparking-version"
  # Le programme reste à root ; WildFly n'écrit que dans standalone/
  chown -R wildfly:wildfly "$tmp/wildfly-$VERSION/standalone"
  mv "$tmp/wildfly-$VERSION" "$WILDFLY_HOME"
fi
[ "$(cat "$WILDFLY_HOME/.smartparking-version" 2>/dev/null)" = "$VERSION" ] \
  || die "$WILDFLY_HOME contient une autre version de WildFly : la déplacer d'abord"

JAVA_HOME=$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")

# Mosquitto présente le certificat Let's Encrypt (60-https.sh) : WildFly vérifie le nom du domaine,
# même s'il se connecte par localhost. Sinon, le certificat local est fait pour « localhost ».
mqtt_name=localhost
[ -f /etc/mosquitto/smartparking.le.cert.pem ] && mqtt_name=$DOMAIN

# Variables lues par MicroProfile Config. systemd lit ce fichier en root : 600 suffit.
(umask 077; cat > "$ETC/wildfly.env.new" <<ENV
MONGO_HOST=localhost
MONGO_USER=smartparking
MONGO_PASSWORD=$MONGO_APP_PASSWORD
MONGO_DATABASE=smartparking
MQTT_HOST=localhost
MQTT_PASSWORD_SERVER=$MQTT_PASSWORD_SERVER
MQTT_TLS_HOSTNAME=$mqtt_name
MQTT_TLS_CA_FILE=$ETC/mqtt-ca.pem
JWT_KEYS_DIR=$ETC/jwt/keys
OPERATOR_EMAIL=$OPERATOR_EMAIL
OPERATOR_PASSWORD=$OPERATOR_PASSWORD
ENV
)
mv "$ETC/wildfly.env.new" "$ETC/wildfly.env"

cat > /etc/systemd/system/wildfly.service <<UNIT
# Écrit par infra/50-wildfly.sh : ne pas modifier à la main
[Unit]
Description=WildFly $VERSION (Smart Parking)
After=network-online.target mongod.service mosquitto.service
Wants=network-online.target mongod.service mosquitto.service

[Service]
User=wildfly
Group=wildfly
EnvironmentFile=$ETC/wildfly.env
Environment=JAVA_HOME=$JAVA_HOME
Environment="JBOSS_JAVA_SIZING=-Xms64m -Xmx512m"
Environment=LAUNCH_JBOSS_IN_BACKGROUND=1
# Port 443 (HTTPS, 60-https.sh) sans lancer Java en root : seul ce droit-là est donné
AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
ExecStart=$WILDFLY_HOME/bin/standalone.sh -b 127.0.0.1 -bmanagement 127.0.0.1
SuccessExitStatus=143
Restart=on-failure
RestartSec=10
TimeoutStopSec=60
NoNewPrivileges=true
PrivateTmp=true
ProtectHome=true

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable -q wildfly
systemctl stop wildfly

# La page d'accueil de WildFly occupe « / » : on la retire (serveur arrêté) pour laisser la place à ROOT.war
cat > "$tmp/remove-welcome.cli" <<'CLI'
embed-server --std-out=discard
if (outcome == success) of /subsystem=undertow/server=default-server/host=default-host/location=\/:read-resource
  /subsystem=undertow/server=default-server/host=default-host/location=\/:remove
end-if
stop-embedded-server
CLI
(cd /tmp && runuser -u wildfly -- env JAVA_HOME="$JAVA_HOME" JAVA_OPTS="-Duser.home=/tmp" \
  "$WILDFLY_HOME/bin/jboss-cli.sh" --file="$tmp/remove-welcome.cli")
! grep -q 'handler="welcome-content"' "$WILDFLY_HOME/standalone/configuration/standalone.xml" \
  || die "la page d'accueil de WildFly est toujours là"

systemctl start wildfly
wait_port 8080
info "WildFly $VERSION prêt"
