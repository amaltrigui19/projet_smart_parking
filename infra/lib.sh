# Fonctions communes, chargées par les autres scripts (source lib.sh).
INFRA_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
ETC=/etc/smartparking
SECRETS=$ETC/secrets.env
WILDFLY_HOME=/opt/wildfly

info() { echo "==> $*"; }
die() { echo "ERREUR : $*" >&2; exit 1; }

require_root() { [ "$(id -u)" -eq 0 ] || die "à lancer avec sudo"; }

load_config() {
  [ -f "$INFRA_DIR/config.env" ] || die "infra/config.env manquant : cp infra/config.env.exemple infra/config.env"
  . "$INFRA_DIR/config.env"
  : "${DOMAIN:?DOMAIN manquant dans config.env}" "${OPERATOR_EMAIL:?OPERATOR_EMAIL manquant dans config.env}"
}

load_secrets() {
  [ -f "$SECRETS" ] || die "$SECRETS manquant : lancer d'abord 20-secrets.sh"
  . "$SECRETS"
}

# add_apt_repo <nom> <url de la clé> <empreinte attendue> <url du dépôt> <suite> <composant>
# La clé n'est acceptée que si son empreinte est celle attendue.
add_apt_repo() {
  local key=/etc/apt/keyrings/$1.asc tmp
  tmp=$(mktemp)
  curl -fsSL --retry 3 "$2" -o "$tmp"
  gpg --show-keys --with-colons "$tmp" 2>/dev/null | grep -q "^fpr:.*:$3:" || die "clé de signature inattendue : $2"
  install -D -m 644 "$tmp" "$key"
  rm -f "${tmp:?}"
  echo "deb [arch=$(dpkg --print-architecture) signed-by=$key] $4 $5 $6" > "/etc/apt/sources.list.d/$1.list"
  apt-get update -q
}

apt_install() { DEBIAN_FRONTEND=noninteractive apt-get install -y -q "$@"; }

# wait_port <port> : attend (60 s au plus) qu'un service écoute sur 127.0.0.1
wait_port() {
  for _ in $(seq 60); do
    (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null && return 0
    sleep 1
  done
  die "rien n'écoute sur 127.0.0.1:$1"
}
