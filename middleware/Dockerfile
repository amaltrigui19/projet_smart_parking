# Contexte de construction : le dossier middleware/ (parent + modules iam, core, api, web).
# Versions d'images fixées (pas de « latest ») : la même image est reconstruite à l'identique.
#
# Ce fichier est appelé à disparaître : l'encadrant demande une installation native sur la VM,
# sans Docker (voir docs/installation-sans-docker.md). Il ne sert plus qu'à la CI et aux essais
# en local, et il n'assemble plus rien lui-même : Maven produit les deux WAR, Docker les copie.

# Étape 1 : compiler api.war et ROOT.war avec Maven et lancer les tests JUnit.
# Si un test échoue, la construction s'arrête et aucune image n'est produite.
# Le frontend entre dans ROOT.war par le module web/ (maven-war-plugin), pas par des COPY ici :
# le même « mvn package » fonctionne donc sans Docker, sur la VM comme sur un PC.
# Le contexte principal est middleware/ ; frontend/ est à côté dans le dépôt, il arrive donc par
# un contexte nommé, placé là où le module web/ l'attend (../../frontend depuis middleware/web) :
#   docker build --build-context frontend=frontend middleware
# (docker-compose.yml : additional_contexts ; GitHub Actions : build-contexts).
FROM maven:3.9-eclipse-temurin-26 AS construction
WORKDIR /src
COPY --from=frontend . /frontend
COPY . .
RUN mvn -q -B -ntp clean package

# Base commune : WildFly 42.0.1 sur JDK 25 (exigences de l'encadrant).
# 42.0.1.Final corrige aussi la faille CVE-2026-114938 (« Java4Shell »).
#
# Le tag d'image vaut « <tag git du dépôt wildfly-container>-jdk<version> » (leur workflow de
# publication : type=ref,event=tag,suffix=-jdk…). Pour 42.0.1 ce tag git est « 42.0.1.Final »,
# SANS suffixe de reconstruction : d'où 42.0.1.Final-jdk25, et non 42.0.1.Final-1-jdk25.
# Le « -1 » de l'ancienne image venait du tag git 42.0.0.Final-1, une reconstruction de la
# même version de WildFly. Les variantes publiées sont jdk21 et jdk25, sur UBI 10.
#
# La page d'accueil par défaut de WildFly occupe « / » : on la retire pour laisser la place à ROOT.war.
FROM quay.io/wildfly/wildfly:42.0.1.Final-jdk25 AS wildfly-base
ARG DEPLOYMENTS=/opt/jboss/wildfly/standalone/deployments
RUN /opt/jboss/wildfly/bin/jboss-cli.sh --commands="embed-server,/subsystem=undertow/server=default-server/host=default-host/location=\/:remove,stop-embedded-server" \
 && rm -rf /opt/jboss/wildfly/standalone/configuration/standalone_xml_history/current

# Variante utilisée par GitHub Actions : les WAR sont déjà compilés et testés sur le runner
# (cache Maven de actions/setup-java), ce qui évite de tout retélécharger depuis Maven Central
# à chaque build (erreurs 429 « Too Many Requests »). Ils arrivent par des contextes nommés :
#   docker build --target war-precompile \
#     --build-context war=middleware/api/target --build-context rootwar=middleware/web/target middleware
# Cette étape n'est pas construite par défaut (docker compose, build manuel).
FROM wildfly-base AS war-precompile
COPY --from=war api.war /opt/jboss/wildfly/standalone/deployments/api.war
COPY --from=rootwar ROOT.war /opt/jboss/wildfly/standalone/deployments/ROOT.war

# Étape 2 (cible par défaut) : WildFly avec le frontend sous / et l'API sous /api
FROM wildfly-base
COPY --from=construction /src/api/target/api.war /opt/jboss/wildfly/standalone/deployments/api.war
COPY --from=construction /src/web/target/ROOT.war /opt/jboss/wildfly/standalone/deployments/ROOT.war
