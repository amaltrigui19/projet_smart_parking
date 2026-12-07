#!/usr/bin/env bash
# Outils de base et swap de 2 Go (la VM n'a que 2 Go de mémoire).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root

apt-get update -q
apt_install curl ca-certificates gnupg openssl

if [ ! -f /swapfile ]; then
  # Fichier préparé sous un autre nom : une interruption ne laisse pas un swap à moitié créé
  fallocate -l 2G /swapfile.new
  chmod 600 /swapfile.new
  mkswap /swapfile.new > /dev/null
  mv /swapfile.new /swapfile
fi
grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
swapon --show=NAME --noheadings | grep -qx /swapfile || swapon /swapfile
swapon --show
