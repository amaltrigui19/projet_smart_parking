#!/usr/bin/env bash
# Démo du sprint 5 : publie l'état d'une place comme le ferait le Raspberry Pi (contrat §5.1),
# sur parking/P1/spots/<id>, en retain et QoS 1, avec le compte MQTT « pi ».
# Le serveur met à jour MongoDB et pousse le changement sur le WebSocket /api/ws/spots.
#
# Nécessite mosquitto_pub (paquet mosquitto-clients), installé localement ou déjà présent sur la
# VM (infra/40-mosquitto.sh l'installe).
#
# Usage :
#   ./server/scripts/publish-spot.sh A3 occupied
#   ./server/scripts/publish-spot.sh A3 free
#   ./server/scripts/publish-spot.sh A3 occupied 2026-12-01T10:02:11Z   # since imposé (sinon : maintenant)
#
# Variables d'environnement :
#   MQTT_HOST          hôte du broker (défaut : localhost)
#   MQTT_PORT          port TLS (défaut : 8883)
#   MQTT_PASSWORD_PI   mot de passe du compte « pi » (obligatoire)
#   MQTT_CA_FILE       autorité de certification à vérifier (optionnel ; sur la VM :
#                      /etc/smartparking/mqtt-ca.pem, écrit par infra/40-mosquitto.sh)
set -euo pipefail

SPOT=${1:-}; STATE=${2:-}
SINCE=${3:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}
PARKING=${PARKING:-P1}
HOST=${MQTT_HOST:-localhost}
PORT=${MQTT_PORT:-8883}

if [[ ! $SPOT =~ ^[A-Za-z0-9_-]+$ ]] || [[ ! $STATE =~ ^(free|occupied)$ ]]; then
  echo "Usage : $0 <place> <free|occupied> [since ISO 8601]   (ex. : $0 A3 occupied)" >&2
  exit 2
fi
if [[ ! $SINCE =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]]; then
  echo "since doit être une date UTC, ex. 2026-12-01T10:02:11Z" >&2
  exit 2
fi
: "${MQTT_PASSWORD_PI:?MQTT_PASSWORD_PI manquant (mot de passe du compte « pi »)}"

TOPIC="parking/$PARKING/spots/$SPOT"
MESSAGE="{\"spot\":\"$SPOT\",\"state\":\"$STATE\",\"since\":\"$SINCE\"}"

CA_OPTION=(); [ -n "${MQTT_CA_FILE:-}" ] && CA_OPTION=(--cafile "$MQTT_CA_FILE")

mosquitto_pub -h "$HOST" -p "$PORT" "${CA_OPTION[@]}" -u pi -P "$MQTT_PASSWORD_PI" -q 1 -r -t "$TOPIC" -m "$MESSAGE"

echo "Publié sur $TOPIC : $MESSAGE"
