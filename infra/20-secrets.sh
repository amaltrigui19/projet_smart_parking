#!/usr/bin/env bash
# Mots de passe et clé de signature des JWT, générés sur la VM et jamais affichés.
# Ce qui existe déjà est conservé.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
umask 077

getent passwd wildfly > /dev/null || useradd --system --user-group --home-dir "$WILDFLY_HOME" --no-create-home --shell /usr/sbin/nologin wildfly
install -d -m 755 "$ETC"
touch "$SECRETS"
chmod 600 "$SECRETS"
for name in MONGO_ADMIN_PASSWORD MONGO_APP_PASSWORD MQTT_PASSWORD_PI MQTT_PASSWORD_SERVER OPERATOR_PASSWORD HTTPS_KEYSTORE_PASSWORD; do
  grep -q "^$name=." "$SECRETS" || echo "$name=$(openssl rand -hex 24)" >> "$SECRETS"
done

# Le nom du fichier est le « kid » de la clé (rotation : middleware/iam/README.md)
keys=$ETC/jwt/keys
install -d -m 700 -o wildfly -g wildfly "$ETC/jwt" "$keys"
if ! ls "$keys"/*.pem > /dev/null 2>&1; then
  kid=$(date -u +%Y-%m)
  openssl genpkey -quiet -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$keys/$kid.tmp"
  chown wildfly:wildfly "$keys/$kid.tmp"
  mv "$keys/$kid.tmp" "$keys/$kid.pem"
  info "Clé JWT créée (kid = $kid)"
fi
info "Secrets en place dans $ETC"
