# Installation native de la VM (sans Docker)

Responsable : Maissa. Exigence de l'encadrant : ni Docker, ni Nginx, ni Node.js sur la VM.

**Phase 1 (faite)** : les services sont installés et n'écoutent que sur `127.0.0.1`.
**Phase 2 (faite)** : HTTPS public servi par WildFly avec un certificat Let's Encrypt (`60-https.sh`), Mosquitto public sur 8883 pour le Pi, code dans `/opt/smartparking` pour le déploiement automatique.
**Reste** : migration des données de l'ancienne VM (voir à la fin).

## Ce qui est installé

| Service | Version | Source | Écoute |
|---|---|---|---|
| Java (Temurin JDK) | 25 | dépôt APT d'Adoptium | — |
| Maven | 3.9 | Ubuntu | — |
| WildFly (`/opt/wildfly`) | 42.0.1.Final | release GitHub, SHA-256 vérifié | **public : 443 (HTTPS)** ; `127.0.0.1` : 8080, 9990 (administration) |
| MongoDB | 9.0 | dépôt APT de MongoDB | `127.0.0.1:27017`, authentification obligatoire |
| Mosquitto | 2.0 | Ubuntu | **public : 8883 (TLS)** ; `127.0.0.1:1883` en clair |
| certbot | 4.0 | Ubuntu | port 80, seulement pendant une demande de certificat |

- **HTTPS** : WildFly sert lui-même le site et l'API sur le port 443 (TLS 1.3 et 1.2), sans Nginx. Le service a seulement le droit d'ouvrir un port inférieur à 1024 (`CAP_NET_BIND_SERVICE`) : Java ne tourne pas en root. Le HTTP reste sur `127.0.0.1:8080` pour `deploy.sh` et les tunnels SSH. Il n'y a pas de redirection de `http://` : le port 80 reste libre pour certbot.
- **Mosquitto (8883)** : avec le certificat Let's Encrypt, il est public, pour le Raspberry Pi, avec le compte `pi`. Le serveur Java s'y connecte par `localhost` mais vérifie le nom du domaine (`MQTT_TLS_HOSTNAME`). Avant `60-https.sh`, 8883 reste sur `127.0.0.1` avec un certificat auto-signé pour `localhost`. Comptes `pi` et `server`, droits du contrat §5.3.
- **Mémoire** (VM de 2 Go) : swap de 2 Go, 512 Mo de tas pour WildFly, 256 Mo de cache pour MongoDB.

## Fichiers sur la VM

| Fichier | Contenu | Droits |
|---|---|---|
| `/etc/smartparking/secrets.env` | tous les mots de passe, générés sur la VM | 600, root |
| `/etc/smartparking/wildfly.env` | variables MicroProfile Config (`EnvironmentFile` de systemd) | 600, root |
| `/etc/smartparking/jwt/keys/<kid>.pem` | clé privée des JWT | 600, wildfly |
| `/etc/mosquitto/smartparking.*` | mots de passe hachés, droits, certificat local | 640, root:mosquitto |
| `/etc/mosquitto/smartparking.le.*.pem` | copie du certificat Let's Encrypt pour Mosquitto | 640, root:mosquitto |
| `/etc/smartparking/https.p12` | certificat Let's Encrypt pour WildFly (mot de passe : `HTTPS_KEYSTORE_PASSWORD`) | 640, root:wildfly |
| `/etc/letsencrypt/` | certificat, compte Let's Encrypt (sans email), hook `renewal-hooks/deploy/smartparking.sh` | root |

Ces fichiers ne quittent jamais la VM et ne vont jamais dans Git.

## Installer, relancer

Sur la VM (Ubuntu 26.04) :

```bash
sudo install -d -o ubuntu -g ubuntu /opt/smartparking
git clone --branch main https://github.com/amaltrigui19/projet_smart_parking.git /opt/smartparking
cd /opt/smartparking
cp infra/config.env.exemple infra/config.env      # puis adapter DOMAIN et OPERATOR_EMAIL
sudo bash infra/install.sh                        # installe tout, HTTPS compris
bash infra/deploy.sh                              # compile avec Maven, puis déploie api.war et ROOT.war
```

Avant `install.sh` : le DNS de `DOMAIN` doit pointer vers la VM, et le groupe de sécurité AWS doit ouvrir **80 et 443** (certificat, site) et **8883** (Raspberry Pi).

`/opt/smartparking` est le dossier utilisé par le déploiement automatique (`.github/workflows/deploy.yml`) : il doit rester sur `main` et sans modification des fichiers suivis par Git, sinon `git merge --ff-only` s'arrête. `infra/config.env` est ignoré par Git.

Les deux scripts sont **relançables** : mots de passe, clé JWT, données et WAR déployés sont conservés. Les services redémarrent (environ 30 s de coupure). Chaque étape se relance aussi seule, par exemple `sudo bash infra/40-mosquitto.sh`.

| Script | Rôle |
|---|---|
| `install.sh` | lance les étapes `00` à `60` dans l'ordre |
| `00-system.sh`, `10-java.sh` | swap et outils ; JDK 25 et Maven |
| `20-secrets.sh` | mots de passe et clé JWT |
| `30-mongodb.sh`, `40-mosquitto.sh`, `50-wildfly.sh` | les trois services |
| `60-https.sh` | certificat Let's Encrypt, HTTPS de WildFly sur 443, Mosquitto public sur 8883 |
| `deploy.sh` | compile et déploie ; `seed.sh` charge le plan du parking si la base est vide |
| `test.sh` | test de bout en bout depuis un PC ; `test-vm.sh` en est la partie exécutée sur la VM |

## Tester

Depuis n'importe quel PC :

```bash
curl https://<DOMAIN>/api/health                  # {"status":"ok", … "mongo":"ok","mqtt":"ok"}
```

Renouvellement du certificat (automatique, par le timer `certbot.timer`) : à la fin, le hook reconstruit `https.p12` et la copie pour Mosquitto, puis redémarre les deux services (environ 30 s de coupure, tous les 60 jours environ). Le tester sans rien changer :

```bash
sudo certbot renew --dry-run                      # doit finir par « (success) »
```

Test complet depuis un PC (Git Bash ou Linux), à la racine du dépôt :

```bash
./infra/test.sh <clé SSH> ubuntu@<IP de la VM>    # doit finir par « Tout fonctionne. »
```

Le script ouvre un tunnel SSH, vérifie les pages, `/api/health`, register et login, puis publie un message MQTT et contrôle que la place A3 change d'état. Il suppose le code dans `~/smart-parking` : sur la nouvelle VM, ajouter `REMOTE_DIR=/opt/smartparking`.

Voir le site dans un navigateur : garder ce tunnel ouvert, puis aller sur http://localhost:8080.

```bash
ssh -i <clé SSH> -L 8080:127.0.0.1:8080 ubuntu@<IP de la VM>
```

En cas de problème, sur la VM :

```bash
systemctl status wildfly mongod mosquitto
sudo journalctl -u wildfly -n 80 --no-pager
```

## Clé du déploiement automatique

GitHub Actions se connecte avec une clé **dédiée**, différente des clés personnelles. Sur un PC (jamais sur la VM ni dans Git) :

```bash
ssh-keygen -t ed25519 -N "" -C github-deploy -f id_deploy        # id_deploy reste sur le PC
ssh ubuntu@<DOMAIN> 'cat >> ~/.ssh/authorized_keys' < id_deploy.pub   # >> : ne jamais écraser
ssh-keyscan -t ed25519 <DOMAIN>                                  # empreinte de la VM
```

Secrets GitHub (Settings → Secrets and variables → Actions) : `VM_HOST` = le domaine, `VM_USER` = `ubuntu`, `VM_SSH_KEY` = le contenu de `id_deploy`, `VM_SSH_KNOWN_HOSTS` = la ligne donnée par `ssh-keyscan`. Pour retirer l'accès : supprimer la ligne `github-deploy` de `~/.ssh/authorized_keys`.

## Donner l'accès à une camarade

Elle envoie sa clé **publique** (`.pub`, jamais la clé privée). Sur la VM :

```bash
echo 'ssh-ed25519 AAAA... prenom' >> ~/.ssh/authorized_keys
```

Cet accès donne aussi `sudo`, donc la lecture des mots de passe de la VM.

## Changer de nom de domaine

1. Chez le fournisseur DNS : enregistrement `A` vers l'IP de la VM (et, si le fournisseur le permet, `CAA` `0 issue "letsencrypt.org"`).
2. Sur la VM : modifier `DOMAIN` dans `/opt/smartparking/infra/config.env`, puis `sudo bash infra/60-https.sh` : nouveau certificat, nouveau `MQTT_TLS_HOSTNAME`, redémarrage de Mosquitto et de WildFly.
3. Hors de ce dossier : les secrets GitHub `VM_HOST` et `VM_SSH_KNOWN_HOSTS` (`ssh-keyscan` avec le nouveau nom), l'adresse du broker sur le Raspberry Pi.

`MQTT_HOST` reste `localhost` (WildFly et Mosquitto sont sur la même machine) ; `MQTT_TLS_HOSTNAME` vaut `DOMAIN`, car c'est le nom écrit dans le certificat.

## Reste à faire

- Migration des données de l'ancienne VM : MongoDB 8.0 vers 9.0, par `mongodump` et `mongorestore`.
- IP fixe : sans elle, l'IP publique change si la VM est **arrêtée** puis relancée (pas lors d'un simple redémarrage).
