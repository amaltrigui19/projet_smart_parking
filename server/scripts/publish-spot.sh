#!/usr/bin/env bash
# Démo du sprint 5 : publie l'état d'une place comme le ferait le Raspberry Pi (contrat §5.1),
# sur parking/P1/spots/<id>, en retain et QoS 1, avec le compte MQTT « pi ».
# Le serveur met à jour MongoDB et pousse le changement sur le WebSocket /api/ws/spots.
#
# mosquitto_pub est lancé DANS le conteneur mqtt : rien à installer sur le PC, et le mot de passe
# du compte pi (MQTT_PASSWORD_PI, déjà dans l'environnement du conteneur) n'est jamais affiché.
#
# Usage (depuis la racine du dépôt, pile lancée : cd server && docker compose up -d) :
#   ./server/scripts/publish-spot.sh A3 occupied
#   ./server/scripts/publish-spot.sh A3 free
#   ./server/scripts/publish-spot.sh A3 occupied 2026-12-01T10:02:11Z   # since imposé (sinon : maintenant)
set -euo pipefail
cd "$(dirname "$0")/.."      # dossier server/

SPOT=${1:-}; STATE=${2:-}
SINCE=${3:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}
PARKING=${PARKING:-P1}

if [[ ! $SPOT =~ ^[A-Za-z0-9_-]+$ ]] || [[ ! $STATE =~ ^(free|occupied)$ ]]; then
  echo "Usage : $0 <place> <free|occupied> [since ISO 8601]   (ex. : $0 A3 occupied)" >&2
  exit 2
fi
if [[ ! $SINCE =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]]; then
  echo "since doit être une date UTC, ex. 2026-12-01T10:02:11Z" >&2
  exit 2
fi

TOPIC="parking/$PARKING/spots/$SPOT"
MESSAGE="{\"spot\":\"$SPOT\",\"state\":\"$STATE\",\"since\":\"$SINCE\"}"

# TLS : en local, certificat de la CA locale (il contient « localhost ») ;
# sur la VM, certificat Let's Encrypt vérifié avec les autorités du conteneur, sous le nom du domaine.
if [ -f certs/ca.pem ]; then
  HOST=localhost; CA_OPTION="--cafile /mosquitto/certs/ca.pem"
else
  HOST=$(grep -E '^DOMAIN=' .env 2>/dev/null | cut -d= -f2- | tr -d '\r"' || true)
  [ -n "$HOST" ] || { echo "DOMAIN manquant dans server/.env" >&2; exit 1; }
  CA_OPTION="--capath /etc/ssl/certs"
fi

MSYS_NO_PATHCONV=1 docker compose exec -T \
  -e HOST="$HOST" -e CA_OPTION="$CA_OPTION" -e TOPIC="$TOPIC" -e MESSAGE="$MESSAGE" mqtt \
  sh -c 'mosquitto_pub -h "$HOST" -p 8883 $CA_OPTION -u pi -P "$MQTT_PASSWORD_PI" -q 1 -r -t "$TOPIC" -m "$MESSAGE"'

echo "Publié sur $TOPIC : $MESSAGE"
