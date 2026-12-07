#!/usr/bin/env bash
# JDK 25 Temurin (dépôt officiel d'Adoptium) et Maven (paquet Ubuntu), pour compiler les WAR.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root

add_apt_repo adoptium https://packages.adoptium.net/artifactory/api/gpg/key/public \
  3B04D753C9050D9A5D343F39843C48A565F8F04B https://packages.adoptium.net/artifactory/deb resolute main
# Le JDK d'abord : Maven s'en contente et n'installe pas un deuxième Java
apt_install temurin-25-jdk
apt_install maven

java -version
java -version 2>&1 | grep -q '"25[."]' || die "Java 25 n'est pas le Java par défaut (update-alternatives --config java)"
mvn -version
