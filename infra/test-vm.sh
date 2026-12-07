#!/usr/bin/env bash
# Partie du test qui a besoin des mots de passe : elle tourne sur la VM. Appelé par test.sh.
#   sudo test-vm.sh publish <place> <free|occupied>   message MQTT de test, comme le Pi (sans retain)
#   sudo test-vm.sh delete-user <email>               supprime le compte créé par le test
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_secrets

case "${1:-}" in
  publish)
    # Identifiants lus dans un fichier temporaire, pas sur la ligne de commande
    conf=$(mktemp -d)
    trap 'rm -rf "${conf:?}"' EXIT
    printf -- '-u pi\n-P %s\n' "$MQTT_PASSWORD_PI" > "$conf/mosquitto_pub"
    XDG_CONFIG_HOME=$conf mosquitto_pub -h 127.0.0.1 -p 1883 -q 1 -t "parking/P1/spots/$2" \
      -m "{\"spot\":\"$2\",\"state\":\"$3\",\"since\":\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}"
    ;;
  delete-user)
    [[ "$2" =~ ^test-[0-9]+@example\.org$ ]] || die "seuls les comptes de test sont supprimés"
    export MONGO_APP_PASSWORD TEST_EMAIL="$2"
    mongosh --quiet --nodb --file /dev/stdin <<'JS'
db = connect("mongodb://smartparking:" + process.env.MONGO_APP_PASSWORD + "@127.0.0.1:27017/smartparking?authSource=admin");
print("Comptes de test supprimés : " + db.users.deleteOne({ email: process.env.TEST_EMAIL }).deletedCount);
JS
    ;;
  *) die "usage : test-vm.sh publish <place> <free|occupied> | delete-user <email>" ;;
esac
