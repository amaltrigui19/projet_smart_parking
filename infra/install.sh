#!/usr/bin/env bash
# Installe tout ce qu'il faut sur la VM (Ubuntu 26.04), sans Docker. Relançable sans risque :
# les mots de passe, la clé JWT, les données et les WAR déployés sont conservés.
# Usage (sur la VM) : sudo ./infra/install.sh
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_config
. /etc/os-release
[ "$ID $VERSION_ID" = "ubuntu 26.04" ] || die "prévu pour Ubuntu 26.04, pas $PRETTY_NAME"

for step in 00-system 10-java 20-secrets 30-mongodb 40-mosquitto 50-wildfly 60-https; do
  info "$step"
  bash "$INFRA_DIR/$step.sh"
done
info "Installation terminée. Déployer l'application : ./infra/deploy.sh"
