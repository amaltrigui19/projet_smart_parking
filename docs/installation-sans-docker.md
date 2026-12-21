# Installation sans Docker (exigence de l'encadrant)

L'encadrant demande que la VM n'utilise pas Docker : WildFly, MongoDB et Mosquitto sont installés
directement sur Ubuntu, en services `systemd`. Ce document décrit **ce qui se construit** (partie
Amal, `middleware/`) et **ce qui se déploie**. L'installation de la VM elle-même (Ubuntu 26.04,
paquets, TLS, certificat) est la partie de Maissa ; la chaîne de déploiement est celle d'Eya.

> État : la construction Maven ci-dessous est faite et vérifiable dès maintenant. L'installation sur
> la VM et le déploiement sans Docker suivent, dans les PR de Maissa et d'Eya.

## 1. Ce que produit la compilation

Une seule commande, depuis `middleware/` :

```bash
mvn clean package
```

Elle produit **deux archives**, et plus rien d'autre n'est nécessaire :

| Fichier | Contexte dans WildFly | Contenu |
|---|---|---|
| `middleware/api/target/api.war` | `/api` | l'API REST, le WebSocket, la sécurité JWT |
| `middleware/web/target/ROOT.war` | `/` | les deux PWA : front office sur `/`, back office sur `/admin/`, commun sur `/shared/` |

C'est le changement de ce sprint : `ROOT.war` était auparavant assemblé par des instructions `COPY`
du `Dockerfile`, donc **impossible à produire sans Docker**. Il vient maintenant du module Maven
`middleware/web`, qui prend les fichiers dans `frontend/` sans les recopier.

Vérifier le contenu des archives sans rien déployer :

```bash
unzip -l middleware/web/target/ROOT.war | head -20
unzip -l middleware/api/target/api.war | head -20
```

`ROOT.war` doit contenir `index.html` à la racine, `admin/dashboard.html`, `shared/js/session.js` et
`WEB-INF/web.xml`. Il ne doit **pas** contenir `tools/` (outils de test) ni le moindre fichier `.py` :
`frontend/shared/icons/generate_icons.py` est un outil de génération, exclu par le `pom.xml` du module.

## 2. Versions exigées

| Quoi | Version | Vérifier |
|---|---|---|
| Ubuntu | 26.04 | `lsb_release -a` |
| Java | 25 | `java -version` |
| WildFly | 42.0.1.Final | `ls /opt/wildfly` ou la bannière au démarrage |
| MongoDB | — | `mongod --version` |
| Mosquitto | — | `mosquitto -h` |

Java 25 est exigé **à la compilation et à l'exécution** : un WAR compilé en 25 ne démarre pas sur un
JDK 21 (`UnsupportedClassVersionError`). Le JDK de la VM et celui de la CI doivent donc rester
alignés sur `maven.compiler.release` du `pom.xml`.

## 3. Déploiement sur un WildFly natif

Une fois WildFly installé en service `systemd`, déployer revient à déposer les deux archives dans le
dossier de déploiement et à laisser le scanner de WildFly faire le reste :

```bash
# Sur la VM, en supposant WildFly dans /opt/wildfly
sudo install -o wildfly -g wildfly -m 644 api.war  /opt/wildfly/standalone/deployments/
sudo install -o wildfly -g wildfly -m 644 ROOT.war /opt/wildfly/standalone/deployments/
```

WildFly écrit un fichier `.deployed` à côté de chaque archive quand le déploiement a réussi, et un
`.failed` sinon. Vérification :

```bash
ls /opt/wildfly/standalone/deployments/
sudo journalctl -u wildfly -n 50 --no-pager
curl -sS http://localhost:8080/api/health
```

La page d'accueil par défaut de WildFly occupe le contexte `/` et doit être retirée une fois, sinon
elle entre en conflit avec `ROOT.war` :

```bash
/opt/wildfly/bin/jboss-cli.sh --connect \
  '/subsystem=undertow/server=default-server/host=default-host/location=\/:remove'
```

## 4. Configuration

Aucun paramètre n'est écrit en dur dans le code : tout passe par **MicroProfile Config**, donc par
des variables d'environnement du service `systemd` (ou `standalone.xml`). Les noms sont ceux des
`@ConfigProperty` du code ; la liste est dans [`middleware/README.md`](../middleware/README.md).

Les secrets (mot de passe MongoDB, clés JWT, mot de passe MQTT) ne sont **jamais** dans Git : ils
vivent dans le fichier d'environnement du service, lisible par le seul utilisateur `wildfly`.

## 5. Ce qui disparaît

| Fichier | Devenir |
|---|---|
| `middleware/Dockerfile` | à supprimer (Eya) ; il ne sert plus qu'à la CI et aux essais locaux, et il n'assemble plus rien lui-même |
| `server/docker-compose.yml` | à supprimer (Eya) ; remplacé par les services `systemd` |
| `.github/workflows/deploy.yml` | fait : SSH, `git merge --ff-only`, puis `infra/deploy.sh` (plus de Docker ni de GHCR) |

Rien de tout cela ne concerne la compilation : `mvn clean package` produit déjà exactement ce qu'il
faut pour une VM sans Docker.
