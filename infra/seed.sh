#!/usr/bin/env bash
# Base vide : charge le plan du parking (server/mongo/seed.js). Les données existantes ne sont pas touchées.
# Crée aussi les index qui manquent (server/mongo/index.js).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
require_root
load_secrets
export MONGO_APP_PASSWORD
export MONGO_SCRIPTS="$INFRA_DIR/../server/mongo"

mongosh --quiet --nodb --file /dev/stdin <<'JS'
db = connect("mongodb://smartparking:" + process.env.MONGO_APP_PASSWORD + "@127.0.0.1:27017/smartparking?authSource=admin");
if (db.spots.countDocuments() === 0) load(process.env.MONGO_SCRIPTS + "/seed.js");
else print("Places déjà présentes : plan non rechargé");
load(process.env.MONGO_SCRIPTS + "/index.js");
JS
