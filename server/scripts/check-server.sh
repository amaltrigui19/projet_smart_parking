#!/usr/bin/env bash
# Vérifie que le serveur fonctionne : HTTPS, API, JWKS, MQTT en TLS, MongoDB.
# Usage : ./server/scripts/check-server.sh              (local : https://localhost, certificat mkcert)
#         ./server/scripts/check-server.sh <domaine>    (VM, depuis la VM ou depuis le PC)
#
# Variables d'environnement (obligatoires) : MQTT_PASSWORD_PI, MQTT_PASSWORD_SERVER, MONGO_USER,
# MONGO_PASSWORD. Sur la VM, déjà dans /etc/smartparking/secrets.env :
#   set -a; . /etc/smartparking/secrets.env; set +a
# puis (les noms y diffèrent légèrement) : MONGO_USER=smartparking MONGO_PASSWORD=$MONGO_APP_PASSWORD
#
# Nécessite curl, mosquitto_pub/mosquitto_sub (paquet mosquitto-clients) et mongosh.
set -uo pipefail
export MSYS_NO_PATHCONV=1

HOST=${1:-localhost}

: "${MQTT_PASSWORD_PI:?MQTT_PASSWORD_PI manquant}"
: "${MQTT_PASSWORD_SERVER:?MQTT_PASSWORD_SERVER manquant}"
: "${MONGO_USER:?MONGO_USER manquant}"
: "${MONGO_PASSWORD:?MONGO_PASSWORD manquant}"

# curl sans MSYS_NO_PATHCONV (sinon le curl de Windows ne comprend pas /dev/null)
request() { env -u MSYS_NO_PATHCONV curl "$@"; }
CURL_CA=()
# curl de Windows (Schannel) : ne pas chercher la liste de révocation d'une CA locale (mkcert)
request --version | grep -q Schannel && CURL_CA+=(--ssl-no-revoke)

failed=0
ok()   { echo "  [OK]    $1"; }
ko()   { echo "  [ECHEC] $1"; failed=1; }

echo "1. HTTPS : front office https://$HOST/ et back office https://$HOST/admin/"
code=$(request -s -o /dev/null -w '%{http_code}' "${CURL_CA[@]}" "https://$HOST/")
[ "$code" = "200" ] && ok "front office : $code" || ko "front office : code $code"
code=$(request -s -o /dev/null -w '%{http_code}' "${CURL_CA[@]}" "https://$HOST/admin/")
[ "$code" = "200" ] && ok "back office : $code" || ko "back office : code $code"

echo "2. Redirection HTTP -> HTTPS"
loc=$(request -s -o /dev/null -w '%{redirect_url}' "http://$HOST/")
[[ "$loc" == https://* ]] && ok "http:// redirige vers $loc" || ko "pas de redirection ($loc)"

echo "3. API WildFly : GET /api/health"
body=$(request -s "${CURL_CA[@]}" "https://$HOST/api/health")
[[ "$body" == *'"status":"ok"'* ]] && ok "$body" || ko "réponse : $body"

echo "4. IAM : GET /.well-known/jwks.json"
body=$(request -s "${CURL_CA[@]}" "https://$HOST/.well-known/jwks.json")
if [[ "$body" == *'"kid"'* && "$body" == *'"kty":"RSA"'* && "$body" != *'"d":'* ]]; then
  ok "clés publiques publiées (sans partie privée)"
else
  ko "JWKS : $body"
fi

command -v mosquitto_pub >/dev/null || echo "  (installer les clients : sudo apt install -y mosquitto-clients)"
MQTT_CA=(); [ -n "${MQTT_CA_FILE:-}" ] && MQTT_CA=(--cafile "$MQTT_CA_FILE")

echo "5. MQTT en TLS (port 8883) : publication par 'pi', réception par 'server'"
MESSAGE='{"online":true,"fps":0,"cpu_temp":0}'
received_file=$(mktemp)
mosquitto_sub -h "$HOST" -p 8883 "${MQTT_CA[@]}" -u server -P "$MQTT_PASSWORD_SERVER" \
  -t parking/P1/pi/status -C 1 -W 10 > "$received_file" 2>&1 &
sleep 2
mosquitto_pub -h "$HOST" -p 8883 "${MQTT_CA[@]}" -u pi -P "$MQTT_PASSWORD_PI" \
  -t parking/P1/pi/status -m "$MESSAGE"
wait
received=$(tr -d '\r' < "$received_file"); rm -f "$received_file"
[ "$received" = "$MESSAGE" ] && ok "message reçu : $received" || ko "message non reçu ($received)"

echo "6. MQTT : connexion anonyme refusée"
if mosquitto_pub -h "$HOST" -p 8883 "${MQTT_CA[@]}" -t parking/P1/pi/status -m x 2>/dev/null; then
  ko "une connexion sans mot de passe a été acceptée"
else
  ok "connexion sans mot de passe refusée"
fi

echo "7. MongoDB"
command -v mongosh >/dev/null || echo "  (installer mongosh : https://www.mongodb.com/docs/mongodb-shell/install/)"
r=$(mongosh --quiet "mongodb://$MONGO_USER:$MONGO_PASSWORD@$HOST:27017/smartparking?authSource=admin" \
  --eval "db.adminCommand('ping').ok" 2>/dev/null | tr -d '\r')
[ "$r" = "1" ] && ok "ping MongoDB avec authentification" || ko "MongoDB ne répond pas ($r)"

echo
[ $failed -eq 0 ] && echo "Tout fonctionne." || echo "Au moins une vérification a échoué."
exit $failed
