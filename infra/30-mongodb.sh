#!/usr/bin/env bash
# MongoDB 9.0 (dépôt officiel) : 127.0.0.1 seulement, authentification activée.
# Comptes : « admin » (administration) et « smartparking » (l'application, sur sa base seulement).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_secrets

add_apt_repo mongodb-org-9.0 https://pgp.mongodb.com/server-9.asc \
  B3B42B6C39E5CDDEC0A27E3CF366D55B602E502D https://repo.mongodb.org/apt/ubuntu resolute/mongodb-org/9.0 multiverse
apt_install mongodb-org

cat > /etc/mongod.conf <<'CONF'
# Écrit par infra/30-mongodb.sh : ne pas modifier à la main
storage:
  dbPath: /var/lib/mongodb
  wiredTiger:
    engineConfig:
      cacheSizeGB: 0.25
systemLog:
  destination: file
  logAppend: true
  path: /var/log/mongodb/mongod.log
net:
  port: 27017
  bindIp: 127.0.0.1
processManagement:
  timeZoneInfo: /usr/share/zoneinfo
security:
  authorization: enabled
CONF
systemctl enable -q mongod
systemctl restart mongod
wait_port 27017

# Les mots de passe passent par l'environnement, pas par la ligne de commande (visible avec ps)
export MONGO_ADMIN_PASSWORD MONGO_APP_PASSWORD
mongosh --quiet --nodb --file /dev/stdin <<'JS'
const { MONGO_ADMIN_PASSWORD: adminPwd, MONGO_APP_PASSWORD: appPwd } = process.env;
const admin = connect("mongodb://127.0.0.1:27017/admin");
try {
  admin.auth("admin", adminPwd);
} catch (e) {
  // Première installation : MongoDB laisse créer le tout premier compte depuis la machine elle-même.
  // Si des comptes existent déjà, cette commande est refusée et le script s'arrête.
  admin.createUser({ user: "admin", pwd: adminPwd, roles: ["root"] });
  admin.auth("admin", adminPwd);
}
const roles = [{ role: "readWrite", db: "smartparking" }];
if (admin.getUser("smartparking")) admin.updateUser("smartparking", { pwd: appPwd, roles });
else admin.createUser({ user: "smartparking", pwd: appPwd, roles });
print("MongoDB " + admin.version() + " : comptes admin et smartparking prêts");
JS
