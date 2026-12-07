#!/usr/bin/env bash
# Test de bout en bout depuis un PC (Git Bash ou Linux), par un tunnel SSH.
# Usage : ./infra/test.sh <clé SSH> ubuntu@<IP de la VM>
# Le compte créé est supprimé à la fin, et la place A3 retrouve son état.
set -euo pipefail
[ $# -eq 2 ] || { echo "Usage : $0 <clé SSH> ubuntu@<IP de la VM>" >&2; exit 2; }
key=$1
vm=$2
port=${LOCAL_PORT:-18080}
base=http://127.0.0.1:$port
remote=${REMOTE_DIR:-smart-parking}/infra/test-vm.sh
email=test-$(date +%s)@example.org
password=Test$RANDOM$RANDOM
failed=0

on_vm() { ssh -n -i "$key" "$vm" sudo bash "$remote" "$@"; }
check() {  # <nom> <attendu> <obtenu>
  if [ "$2" = "$3" ]; then echo "[OK]    $1"; else echo "[ECHEC] $1 : attendu $2, obtenu $3"; failed=1; fi
}
status() { curl -s -m 15 -o /dev/null -w '%{http_code}' "$@" || true; }
json_post() { status -H 'Content-Type: application/json' -d "$2" "$base$1"; }
field() { sed -n "s/.*\"$1\" *: *\"\([^\"]*\)\".*/\1/p"; }
spot_state() { curl -s -m 15 -H "Authorization: Bearer $token" "$base/api/spots/A3" | field state; }

ssh -i "$key" -N -o ExitOnForwardFailure=yes -L "127.0.0.1:$port:127.0.0.1:8080" "$vm" &
tunnel=$!
trap 'kill $tunnel 2>/dev/null || true' EXIT
for _ in $(seq 20); do
  kill -0 $tunnel 2>/dev/null || { echo "Tunnel SSH impossible" >&2; exit 1; }
  [ "$(status "$base/")" = 000 ] || break
  sleep 1
done

check "page d'accueil (ROOT.war)" 200 "$(status "$base/")"
check "back office (/admin/)" 200 "$(status -L "$base/admin/")"
check "GET /api/health (MongoDB et MQTT joignables)" 200 "$(status "$base/api/health")"
check "JWKS" 200 "$(status "$base/api/.well-known/jwks.json")"
check "register" 201 "$(json_post /api/auth/register "{\"name\":\"Test\",\"email\":\"$email\",\"password\":\"$password\"}")"
check "login, mauvais mot de passe" 401 "$(json_post /api/auth/login "{\"email\":\"$email\",\"password\":\"Faux12345\"}")"
token=$(curl -s -m 15 -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"$password\"}" \
  "$base/api/auth/login" | field access_token)
check "login" oui "$([ -n "$token" ] && echo oui || echo non)"
check "GET /api/auth/me avec le jeton" 200 "$(status -H "Authorization: Bearer $token" "$base/api/auth/me")"
check "GET /api/auth/me sans jeton" 401 "$(status "$base/api/auth/me")"

before=$(spot_state)
if [ "$before" = occupied ]; then other=free; else other=occupied; fi
on_vm publish A3 "$other"
sleep 2
check "message MQTT reçu : A3 passe de ${before:-inconnu} à $other" "$other" "$(spot_state)"
on_vm publish A3 "$([ "$other" = free ] && echo occupied || echo free)"
on_vm delete-user "$email"

if [ $failed -ne 0 ]; then echo "Au moins un test a échoué." >&2; exit 1; fi
echo "Tout fonctionne."
