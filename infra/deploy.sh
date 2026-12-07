#!/usr/bin/env bash
# Compile api.war et ROOT.war avec Maven (tests compris), puis les déploie dans WildFly.
# Usage (sur la VM, sans sudo) : ./infra/deploy.sh
set -euo pipefail
. "$(dirname "$0")/lib.sh"
[ "$(id -u)" -ne 0 ] || die "à lancer sans sudo : le script le demande seulement pour déployer"
repo=$(dirname "$INFRA_DIR")
deployments=$WILDFLY_HOME/standalone/deployments

info "Compilation"
MAVEN_OPTS="-Xmx384m" mvn -B -ntp -f "$repo/middleware/pom.xml" clean package

info "Plan du parking et index MongoDB"
sudo bash "$INFRA_DIR/seed.sh"

info "Déploiement"
sudo systemctl stop wildfly
for war in api/target/api.war web/target/ROOT.war; do
  name=$(basename "$war")
  # Marqueurs du déploiement précédent
  sudo rm -f "${deployments:?}/${name:?}".{deployed,failed,undeployed,pending,isdeploying}
  sudo install -o wildfly -g wildfly -m 644 "$repo/middleware/$war" "$deployments/"
done
sudo systemctl start wildfly

for name in api.war ROOT.war; do
  for _ in $(seq 120); do
    if sudo test -e "$deployments/$name.deployed" || sudo test -e "$deployments/$name.failed"; then break; fi
    sleep 1
  done
  sudo test -e "$deployments/$name.deployed" || die "$name n'est pas déployé : sudo journalctl -u wildfly -n 80"
  info "$name déployé"
done
curl -sS http://127.0.0.1:8080/api/health
echo
