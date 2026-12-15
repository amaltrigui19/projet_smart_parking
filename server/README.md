# Serveur Smart Parking (outils, zone d'Eya)

Aucun Docker ici (exigence de l'encadrant, voir `Smart_Parking_nouvelles_exigences_repartition.pdf`) :
WildFly, MongoDB et Mosquitto tournent en natif, installés par `infra/` (zone de Maissa, voir
[`infra/README.md`](../infra/README.md)). Ce dossier ne contient plus que des scripts qui
fonctionnent contre un serveur déjà lancé (local ou VM), et les scripts mongosh réutilisés par
`infra/seed.sh`.

```
server/
├── mongo/      # seed.js, index.js, examples.js, check-schema.js, read-back.js
│               # (seed.js et index.js sont aussi appelés directement par infra/seed.sh)
└── scripts/
    ├── generate-jwt-keys.sh         # clé de signature des JWT (rotation), voir middleware/iam/README.md
    ├── check-server.sh              # vérifie HTTPS, API, JWKS, MQTT en TLS, MongoDB
    ├── test-auth.sh, test-polygons.sh   # tests d'intégration de l'IAM et du contrat des polygones
    └── publish-spot.sh              # démo : publie l'état d'une place comme le ferait le Pi
```

## Développement et test en local, sans Docker

Chaque service (WildFly, MongoDB, Mosquitto) tourne nativement sur la machine de dev, comme
décrit par `infra/` pour la VM (ou, plus simple pour l'instant, en se connectant à la VM partagée
par tunnel SSH — voir `infra/README.md`, section *Tester*).

**HTTPS en local** : [mkcert](https://github.com/FiloSottile/mkcert) donne un certificat pour
`localhost` déjà approuvé par le système (contrairement à un certificat auto-signé maison, qui
déclenchait un avertissement du navigateur) :

```bash
mkcert -install                 # une seule fois : installe l'autorité locale de mkcert
mkcert localhost 127.0.0.1      # crée localhost.pem et localhost-key.pem dans le dossier courant
```

Pointer la configuration HTTPS de WildFly (Undertow) vers ces deux fichiers — voir
`middleware/iam/README.md` et `infra/README.md` (phase 2, TLS dans WildFly). Les scripts
ci-dessous n'ont ensuite besoin d'aucune option de certificat : `mkcert -install` suffit à ce que
`curl`, `mongosh` et les navigateurs locaux fassent confiance au certificat.

## Scripts

Tous acceptent une adresse en argument (`https://localhost` par défaut, ou le domaine de la VM),
et lisent leurs mots de passe dans des variables d'environnement plutôt que dans un fichier `.env`
(sur la VM, ils sont déjà dans `/etc/smartparking/secrets.env`, voir `infra/README.md`) :

```bash
MQTT_PASSWORD_PI=... MQTT_PASSWORD_SERVER=... MONGO_USER=... MONGO_PASSWORD=... \
  ./server/scripts/check-server.sh

OPERATOR_EMAIL=... OPERATOR_PASSWORD=... ./server/scripts/test-auth.sh
OPERATOR_EMAIL=... OPERATOR_PASSWORD=... MONGO_USER=... MONGO_PASSWORD=... ./server/scripts/test-polygons.sh

MQTT_PASSWORD_PI=... ./server/scripts/publish-spot.sh A3 occupied
```

Nécessaires selon le script : `curl`, `python`, `mongosh`, et les clients `mosquitto_pub`/`mosquitto_sub`
(paquet `mosquitto-clients`).

## CI/CD (GitHub Actions)

Deux workflows dans `.github/workflows/` :

| Workflow | Quand | Ce qu'il fait |
|---|---|---|
| `ci.yml` (**CI**) | chaque pull request, chaque push sur `main` | `mvn clean verify` (compilation + tests JUnit de `iam`, `core`, `api`), tests Java du frontend (GraalVM JS, sans Node.js), construction des WAR et vérification qu'un vrai WildFly 42.0.1 (téléchargé, sans Docker) sert bien le frontend |
| `deploy.yml` (**Deploy**) | après une CI verte sur `main` (ou à la main : Actions → Deploy → *Run workflow*) | se connecte en SSH à la VM et lance `infra/deploy.sh`, qui compile avec Maven et déploie dans le WildFly natif (service systemd) |

Déroulé d'un déploiement :

1. Le workflow se connecte en SSH à la VM (secrets `VM_HOST`, `VM_USER`, `VM_SSH_KEY`, `VM_SSH_KNOWN_HOSTS`).
2. Sur la VM, `/opt/smartparking` est mis à jour sur ce commit (`git merge --ff-only` : si quelqu'un a modifié un fichier suivi sur la VM, le déploiement s'arrête au lieu d'écraser).
3. `infra/deploy.sh` compile `api.war` et `ROOT.war` avec Maven (tests compris : un test rouge arrête le déploiement), recharge le plan du parking si la base est vide, arrête WildFly, installe les deux WAR, puis le relance.
4. Le workflow vérifie `https://<VM_HOST>/api/health` depuis Internet.

### Mise en place (une seule fois)

**Sur la VM** : créer une clé SSH réservée au déploiement (pas la clé AWS personnelle).

```bash
ssh-keygen -t ed25519 -N '' -C github-deploy -f ~/github-deploy
cat ~/github-deploy.pub >> ~/.ssh/authorized_keys
cat ~/github-deploy          # contenu à copier dans le secret VM_SSH_KEY, puis :
rm ~/github-deploy ~/github-deploy.pub
```

**Sur le PC** : l'empreinte du serveur, pour le secret `VM_SSH_KNOWN_HOSTS` :

```bash
ssh-keyscan -t ed25519 <domaine ou IP de la VM>
```

**Sur GitHub** (propriétaire du dépôt) : *Settings → Secrets and variables → Actions → New repository secret*.

| Secret | Valeur |
|---|---|
| `VM_HOST` | domaine ou IP de la VM |
| `VM_USER` | `ubuntu` |
| `VM_SSH_KEY` | la clé privée `github-deploy` (tout le fichier, lignes `BEGIN` et `END` comprises) |
| `VM_SSH_KNOWN_HOSTS` | la ligne donnée par `ssh-keyscan` |

Puis *Settings → Branches → Add rule* sur `main` : **Require status checks to pass**, cocher les jobs de la CI (ils n'apparaissent qu'après une première exécution).

À vérifier : le port **22** du groupe de sécurité AWS doit accepter `0.0.0.0/0` : les machines de GitHub n'ont pas d'adresse fixe. L'accès reste protégé par la clé. L'utilisateur `VM_USER` doit pouvoir lancer `infra/deploy.sh` (il y appelle `sudo systemctl` et `sudo bash infra/seed.sh`, voir `infra/README.md`).

### Revenir à une version précédente

Sur la VM :

```bash
cd /opt/smartparking
git checkout <ancien-commit>
bash infra/deploy.sh
git checkout main
```
