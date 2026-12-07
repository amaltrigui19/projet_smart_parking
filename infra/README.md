# Installation native de la VM (sans Docker)

Responsable : Maissa. Exigence de l'encadrant : ni Docker, ni Nginx, ni Node.js sur la VM.

**Phase 1 (faite)** : les services sont installés et n'écoutent que sur `127.0.0.1`. On y accède par un tunnel SSH.
**Phase 2 (à venir)** : HTTPS géré par WildFly, certificat Let's Encrypt, ports publics, migration des données.

## Ce qui est installé

| Service | Version | Source | Écoute |
|---|---|---|---|
| Java (Temurin JDK) | 25 | dépôt APT d'Adoptium | — |
| Maven | 3.9 | Ubuntu | — |
| WildFly (`/opt/wildfly`) | 42.0.1.Final | release GitHub, SHA-256 vérifié | `127.0.0.1` : 8080, 8443, 9990 (administration) |
| MongoDB | 9.0 | dépôt APT de MongoDB | `127.0.0.1:27017`, authentification obligatoire |
| Mosquitto | 2.0 | Ubuntu | `127.0.0.1:1883` en clair, `127.0.0.1:8883` en TLS |

- **Mosquitto en TLS local (8883)** : le serveur Java ne se connecte qu'en TLS, et `/api/health` teste ce port. Le certificat est auto-signé pour `localhost`. Comptes `pi` et `server`, droits du contrat §5.3.
- **Mémoire** (VM de 2 Go) : swap de 2 Go, 512 Mo de tas pour WildFly, 256 Mo de cache pour MongoDB.

## Fichiers sur la VM

| Fichier | Contenu | Droits |
|---|---|---|
| `/etc/smartparking/secrets.env` | tous les mots de passe, générés sur la VM | 600, root |
| `/etc/smartparking/wildfly.env` | variables MicroProfile Config (`EnvironmentFile` de systemd) | 600, root |
| `/etc/smartparking/jwt/keys/<kid>.pem` | clé privée des JWT | 600, wildfly |
| `/etc/mosquitto/smartparking.*` | mots de passe hachés, droits, certificat local | 640, root:mosquitto |

Ces fichiers ne quittent jamais la VM et ne vont jamais dans Git.

## Installer, relancer

Sur la VM (Ubuntu 26.04) :

```bash
git clone https://github.com/amaltrigui19/projet_smart_parking.git smart-parking
cd smart-parking
cp infra/config.env.exemple infra/config.env      # puis adapter DOMAIN et OPERATOR_EMAIL
sudo bash infra/install.sh                        # installe tout
bash infra/deploy.sh                              # compile avec Maven, puis déploie api.war et ROOT.war
```

Les deux scripts sont **relançables** : mots de passe, clé JWT, données et WAR déployés sont conservés. Les services redémarrent (environ 30 s de coupure). Chaque étape se relance aussi seule, par exemple `sudo bash infra/40-mosquitto.sh`.

| Script | Rôle |
|---|---|
| `install.sh` | lance les étapes `00` à `50` dans l'ordre |
| `00-system.sh`, `10-java.sh` | swap et outils ; JDK 25 et Maven |
| `20-secrets.sh` | mots de passe et clé JWT |
| `30-mongodb.sh`, `40-mosquitto.sh`, `50-wildfly.sh` | les trois services |
| `deploy.sh` | compile et déploie ; `seed.sh` charge le plan du parking si la base est vide |
| `test.sh` | test de bout en bout depuis un PC ; `test-vm.sh` en est la partie exécutée sur la VM |

## Tester

Depuis un PC (Git Bash ou Linux), à la racine du dépôt :

```bash
./infra/test.sh <clé SSH> ubuntu@<IP de la VM>    # doit finir par « Tout fonctionne. »
```

Le script ouvre un tunnel SSH, vérifie les pages, `/api/health`, register et login, puis publie un message MQTT et contrôle que la place A3 change d'état. Il suppose le code dans `~/smart-parking` (sinon : `REMOTE_DIR=...`).

Voir le site dans un navigateur : garder ce tunnel ouvert, puis aller sur http://localhost:8080.

```bash
ssh -i <clé SSH> -L 8080:127.0.0.1:8080 ubuntu@<IP de la VM>
```

En cas de problème, sur la VM :

```bash
systemctl status wildfly mongod mosquitto
sudo journalctl -u wildfly -n 80 --no-pager
```

## Donner l'accès à une camarade

Elle envoie sa clé **publique** (`.pub`, jamais la clé privée). Sur la VM :

```bash
echo 'ssh-ed25519 AAAA... prenom' >> ~/.ssh/authorized_keys
```

Cet accès donne aussi `sudo`, donc la lecture des mots de passe de la VM.

## Changer de nom de domaine

**En phase 1**, rien ne dépend du domaine : tout passe par `localhost`. Il suffit de garder `DOMAIN` à jour.

1. Chez le fournisseur DNS : enregistrement `A` vers l'IP de la VM, et `CAA` `0 issue "letsencrypt.org"`.
2. Sur la VM : modifier `DOMAIN` dans `infra/config.env`.
3. **En phase 2** : le script HTTPS lira `DOMAIN` pour demander le nouveau certificat ; il suffira de le relancer.
4. Hors de ce dossier : le secret GitHub `VM_HOST` et `.github/workflows/deploy.yml` (Eya), l'adresse du broker sur le Raspberry Pi.

`MQTT_HOST` et `MQTT_TLS_HOSTNAME` restent à `localhost` : WildFly et Mosquitto sont sur la même machine.

## Reste à faire (phase 2)

- HTTPS dans WildFly (TLS 1.3), certificat Let's Encrypt, ports 80 et 443.
- Port 8883 public avec le vrai certificat, pour le Raspberry Pi.
- Migration des données de l'ancienne VM : MongoDB 8.0 vers 9.0, par `mongodump` et `mongorestore`.
- IP fixe : sans elle, l'IP publique change si la VM est **arrêtée** puis relancée (pas lors d'un simple redémarrage).
