# Frontends Smart Parking

Deux applications web progressives **séparées** (HTML, CSS, JavaScript, modules ES, sans build), comme demandé après la revue du prof :

| | Front office | Back office |
|---|---|---|
| Pour qui | Conducteurs | Opérateurs du parking |
| Adresse | `/` (`https://smartparking-supcom.duckdns.org/`) | `/admin/` (`https://smartparking-supcom.duckdns.org/admin/`) |
| Dossier | `front-office/` | `back-office/` |
| Comptes acceptés | `DRIVER` uniquement (inscription possible) | `OPERATOR` uniquement, connexion propre, pas d'inscription |
| Contenu | accueil, connexion et inscription, espace conducteur, plan en temps réel, réservation ; puis paiement et guidage | tableau de bord, plan en temps réel, calibration, configuration, comptes et autorisations ; puis alertes, statistiques |
| Service worker | `/service-worker.js` (portée `/`, ignore `/admin/`) | `/admin/service-worker.js` (portée `/admin/`) |
| Session | `sessionStorage`, clés `sp.driver.*` | `sessionStorage`, clés `sp.operator.*` |

Un compte de l'autre rôle est refusé à la connexion (« Ce compte n'a pas accès au back office », ou renvoi vers `/admin/` pour un opérateur sur le front office). La **vraie** protection reste le serveur : chaque route vérifie le rôle du JWT (`@RolesAllowed`).

Tous les noms techniques sont en anglais (fichiers, fonctions, champs JSON, classes CSS) ; les textes affichés restent en français.

## Structure

```
frontend/
├── front-office/                 # servi sur /
│   ├── index.html                # accueil
│   ├── login.html                # connexion et inscription (js/login.js)
│   ├── dashboard.html            # espace conducteur
│   ├── live-map.html             # plan en temps réel
│   ├── reservations.html         # réservation (js/reservations.js, js/reservations-model.js, css/reservations.css)
│   ├── payment.html              # paiement simulé (js/payment.js, js/payment-model.js, css/payment.css)
│   ├── history.html              # historique des réservations et des paiements (js/history.js)
│   ├── offline.html, manifest.json, service-worker.js
│   └── js/home.js, js/login.js
├── back-office/                  # servi sur /admin/
│   ├── index.html                # connexion opérateur (js/login.js)
│   ├── dashboard.html            # tableau de bord (js/dashboard.js, js/dashboard-model.js, css/dashboard.css)
│   ├── live-map.html             # plan en temps réel
│   ├── calibration.html          # dessin des polygones (js/calibration.js, js/spot-validation.js, css/calibration.css)
│   ├── config.html               # configuration : places, zones, tarif et délais (js/config.js, js/config-model.js)
│   ├── users.html                # comptes et autorisations (js/users.js, js/users-model.js)
│   ├── js/admin-ui.js, css/management.css   # communs à config.html et users.html
│   └── offline.html, manifest.json, service-worker.js
├── shared/                       # servi sur /shared/, utilisé par les deux applications
│   ├── js/session.js             # session : JWT, rôle de l'application, appels à l'API, connexion, déconnexion
│   ├── js/protected-page.js      # pages réservées : contrôle du rôle, nom, bouton de déconnexion
│   ├── js/pwa.js                 # service worker de l'application, bouton « Installer », état du réseau
│   ├── js/realtime.js            # état des places en temps réel (GET /api/spots + WebSocket), sans dessin
│   ├── js/live-map.js            # plan SVG provisoire branché sur realtime.js
│   ├── js/map-drawing.js         # dessin SVG provisoire, commun au plan et à la réservation
│   ├── css/base.css, css/parking-map.css
│   └── icons/                    # icônes 192, 512, maskable (générées par GenerateIconsCli)
└── tools/                        # module Maven de test, jamais déployé (Java, pas de Node ni de Python)
    ├── pom.xml                   # module autonome (frontend-tools-tests), GraalVM JS + JUnit 5
    ├── src/main/java/…frontendtools/
    │   ├── FakeServer.java, FakeServerMain.java   # fausse API + temps réel (remplace fake_api.py/fake_realtime.py)
    │   ├── AdminRoutes.java                       # routes de configuration et de comptes de la fausse API
    │   ├── ReservationRoutes.java                 # routes de réservation de la fausse API
    │   ├── ValidateSpotsCli.java                  # vérifie un places.json sur le disque (remplace validate_spots.py)
    │   ├── ReadPolygonsCli.java                   # relit les polygones enregistrés sur un serveur (remplace read_polygons.py)
    │   ├── GenerateIconsCli.java                  # génère les icônes (remplace generate_icons.py)
    │   └── Json.java, Auth.java, Parking.java, HttpConnection.java, WebSocketFrame.java, WsClient.java, SpotValidation.java
    └── src/test/java/…frontendtools/  # tests JUnit (lancés par la CI) ; FrontendScripts charge les vrais .js du
        │                               # frontend dans un moteur GraalVM JS embarqué (sans Node.js)
        ├── SpotValidationTest.java, DashboardModelTest.java, RealtimeTest.java,
        │   ConfigModelTest.java, UsersModelTest.java                          # testent les fichiers JS du frontend
        └── FakeServerTest.java, AdminRoutesTest.java                            # testent FakeServer (HTTP + WebSocket)
```

Chaque page dit à quelle application elle appartient : `<html data-app="front-office">` ou `data-app="back-office"`. `shared/js/session.js` en déduit le rôle accepté, les clés de session et la page de connexion.

## Lancer en local (sans le vrai serveur)

```bash
cd frontend/tools
mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.FakeServerMain  # Ctrl+C pour arrêter
```

- Front office : http://localhost:8000/ → *Se connecter* avec `conducteur@exemple.tn` / `conducteur123` (ou créer un compte).
- Back office : http://localhost:8000/admin/ → `operateur@exemple.tn` / `operateur123`.

La fausse API sert les dossiers comme WildFly (`/`, `/admin/`, `/shared/`) et implémente `register`, `login`, `me`, `GET` et `PUT /api/config/polygons`, `GET /api/spots`, `GET /api/parking`, la configuration (`/api/config/layout`, `/spots/{id}`, `/settings`), les comptes (`/api/users`), les réservations (`/api/reservations`, paiement simulé compris) et le WebSocket `/api/ws/spots` (un changement aléatoire toutes les 2 s). La configuration et les comptes sont gardés en mémoire : un redémarrage les remet à zéro. Bibliothèque standard du JDK uniquement (pas de framework HTTP, pas de Node.js). Jetons de test acceptés en plus : `operator` et `driver`.

Avec le vrai serveur (`server/`, `docs/installation-serveur.md`) : https://localhost/ et https://localhost/admin/.

## Tests automatiques

```bash
cd frontend/tools
mvn -q test
```

Un seul module Maven (`frontend/tools`, JDK 25) couvre tout : `SpotValidationTest`, `DashboardModelTest`, `ConfigModelTest`, `UsersModelTest` et `RealtimeTest` exécutent les **vrais** fichiers `.js` du frontend dans un moteur GraalVM JS embarqué dans la JVM (sans installer Node.js) ; `FakeServerTest` teste `FakeServer` (fichiers statiques, auth, polygones, `GET /api/spots`, WebSocket) avec un vrai client HTTP/WebSocket sur un port éphémère ; `AdminRoutesTest` teste la configuration et les comptes, et vérifie que chaque fichier de `SHELL` (service worker du back office) existe.

Ils tournent aussi dans la CI (`.github/workflows/ci.yml`), avec une vérification de syntaxe de tous les fichiers JavaScript.

À la main : DevTools > Application (manifeste sans erreur, service worker « activated » pour `/` et pour `/admin/`), puis Network > Offline et recharger (la page hors ligne de chaque application s'affiche).

## Modifier une coquille

Un fichier ajouté ou modifié dans la coquille d'une application doit être ajouté à `SHELL` dans **son** `service-worker.js`, avec `CACHE_VERSION` incrémenté. Chaque service worker ne supprime que ses propres caches (`sp-front-*` ou `sp-back-*`). Les appels à l'API (`/api/...`) ne sont jamais mis en cache.

## Session et appels à l'API (`shared/js/session.js`)

- `login(email, password)` : `POST /api/auth/login`, réponse `{access_token, type, expires_in, user}` (contrat §2.5). La session n'est ouverte que si `user.role` est le rôle de l'application.
- `register(name, email, password)` : `POST /api/auth/register` (front office seulement), puis connexion.
- `callApi(path, {method, body})` : ajoute `Authorization: Bearer <jwt>` ; sur un `401`, la session est effacée et la page revient à la connexion de l'application, avec « Votre session a expiré ».
- Le jeton est gardé dans `sessionStorage` (jamais `localStorage`, jamais dans une URL, contrat §1.2).

## Calibration des places (back office, `/admin/calibration.html`)

Page de l'opérateur pour indiquer au Pi où se trouvent les places sur l'image de la caméra. On dessine chaque place et chaque zone interdite sur la photo de référence ; la page enregistre `places.json` sur le serveur (`PUT /api/config/polygons`, contrat §2.10) au format du contrat des polygones (§5.2 : `parking`, `resolution`, `spots[id, type, max_duration_min, polygon]`, `forbidden_zones[id, polygon]`). Elle peut aussi l'exporter. À refaire à chaque fois que la caméra ou la maquette bouge.

1. Au chargement, la page récupère les polygones déjà enregistrés (`GET /api/config/polygons`) ; s'il n'y en a pas, on part d'un plan vide.
2. **Choisir la photo** : photo de référence prise par le Pi, en 640 × 480 (une autre résolution affiche un avertissement).
3. Pour chaque place : cliquer sur ses 4 coins, puis **Fermer le polygone**. Le formulaire propose le nom et le type suivants selon le plan (A1 `accessible` … B4 `electric`). Seules les places du plan (A1 à B4) sont acceptées, comme sur le serveur.
4. Zone interdite : même chose, en cochant « une zone interdite » (nom proposé : `allee1`).
5. **Modifier** / **Supprimer** dans la liste ; « Modifier le tracé » pour retoucher les points.
6. **Enregistrer sur le serveur** : vérification locale avec les mêmes règles que le serveur (`back-office/js/spot-validation.js`), puis envoi du fichier complet. En cas de refus (`400 invalid_config`), la liste des problèmes renvoyée par le serveur est affichée.

Raccourcis : Entrée ferme le polygone, Retour arrière annule le dernier point, Échap efface le tracé.

Relire ou vérifier un fichier (depuis `frontend/tools`) :

```bash
mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ReadPolygonsCli                       # fausse API
mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ReadPolygonsCli -Dexec.args="--url https://localhost --token <jwt-operateur>"
mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ValidateSpotsCli -Dexec.args="chemin/vers/places.json"
```

Limites : le plan (A1 à B4) est écrit dans `calibration.js` et dans les outils (plus tard : `GET /api/config/layout`) ; un coin ne se déplace pas à la souris (« Modifier le tracé » ou redessiner). Ne pas versionner `places.json` ni les photos de test.

## Plan en temps réel (`live-map.html`, les deux applications)

Contrat : `docs/contrats.md` §1.4 (WebSocket) et §2.6 (`GET /api/spots`).

`shared/js/realtime.js` est un **module réutilisable, sans dessin** :

1. il ouvre `ws(s)://<hôte>/api/ws/spots?token=<jwt>` ;
2. dès que le WebSocket est ouvert, il charge l'**état complet** (`GET /api/spots`), puis applique les messages `{ "spot": "A3", "state": "occupied", "since": "…Z" }` ; ceux reçus pendant le chargement sont gardés puis appliqués, sauf s'ils sont plus anciens ;
3. si le WebSocket se coupe, il se **reconnecte tout seul** (1 s, 2 s, 5 s, puis toutes les 10 s) et recharge l'état complet ; au retour du réseau, il réessaie tout de suite ;
4. statuts : `connecting`, `connected`, `reconnecting`, `offline` ;
5. `401` (jeton absent ou expiré, `GET /api/spots` en 401, WebSocket fermé avec `4401` ou `1008`) : session effacée, retour à la connexion ;
6. un message avec un champ `type` (événements, statut du Pi : proposition du §2.6) est transmis à `onOtherMessage`.

Convention pour le plan SVG définitif (généré à partir de `GET /api/parking`) : chaque place porte **`data-spot="<id>"`** ; le module y met **une seule classe** parmi `free`, `occupied` et `reserved` (plus `data-state`). Les couleurs sont dans `shared/css/parking-map.css`.

```js
import { connectMap, showStatus } from '/shared/js/realtime.js';

const realtime = connectMap(document.querySelector('#map svg'), {
  onStatus: showStatus(document.querySelector('#realtime-status')),
  onChange(spot, state, info) { /* facultatif */ },
  onFullState(spots) { /* facultatif : Map id -> { id, state, since, type, max_duration_min } */ },
});
// realtime.spots (Map), realtime.status, realtime.stop()
```

Test à la main avec `FakeServerMain` : se connecter, ouvrir le plan, voir une place changer toutes les 2 s ; arrêter le serveur (« Reconnexion… », plan grisé), le relancer (« Temps réel : connecté », sans recharger la page).

Limites : le dessin de `shared/js/live-map.js` est **provisoire** (remplacé par le plan généré depuis `GET /api/parking`) ; le module `realtime.js`, lui, reste.

## Réservation (front office, `/reservations.html`)

Contrat : `docs/contrats.md` §2.8, story US-04. La page montre « mes réservations » puis les places libres (plan et liste), mis à jour en temps réel.

- Réserver : bouton « Réserver » de la liste, ou un clic sur la place libre du plan (avec confirmation).
- Une seule réservation à la fois. Les places PMR et électriques demandent une autorisation valide (`GET /api/auth/me`). Le serveur revérifie tout.
- Une réservation active affiche le temps restant pour arriver et peut être annulée (avec confirmation).
- Les règles sans DOM sont dans `js/reservations-model.js` (testé par `ReservationsModelTest`).

**État du serveur :** les routes `/api/reservations` ne sont pas encore sur `main`. En attendant, la page se teste avec `FakeServerMain` ; sur le vrai serveur, elle affiche « La réservation n'est pas encore disponible ».

Dans la fausse API, une place réservée ne change plus au hasard (l'arrivée de la voiture se simule dans les tests) ; le délai est `reservation_timeout_min` (15 min, réglable sur la page de configuration).

## Paiement simulé et historique (front office, `/payment.html`, `/history.html`)

Contrat : `docs/contrats.md` §2.8 (sprint 7). Le paiement est **simulé** : aucune donnée bancaire n'est demandée ni enregistrée, le corps envoyé est seulement `{"method":"simulated"}` et c'est le **serveur** qui calcule le montant.

- `/payment.html?id=r_7c21` : récapitulatif (place, arrivée, départ, durée), bouton « Payer (simulé) », puis le **reçu** (montant, date, numéro). Tant que la voiture est encore sur la place, la durée continue de compter.
- Payable seulement après l'arrivée (`in_progress` ou `completed`). Les autres états affichent pourquoi il n'y a rien à payer.
- `/history.html` : toutes mes réservations (filtres : toutes, à payer, payées, annulées et expirées), avec la durée, le montant et le numéro de reçu, plus les totaux. Un bouton « Payer (simulé) » mène à l'écran de paiement ; le même bouton apparaît sur `/reservations.html`.
- Le conducteur ne lit pas le tarif (`GET /api/config/settings` est réservé à l'exploitant) : avant le paiement, la page annonce que le montant est calculé par le serveur, et ne devine aucun prix. `estimateAmount()` existe dans le modèle pour le jour où le tarif sera lisible côté conducteur.
- Les règles sans DOM sont dans `js/payment-model.js` (testé par `PaymentModelTest`) : états payables, durée, quarts d'heure arrondis vers le haut (un au minimum), montants et filtres de l'historique.

**État du serveur :** `POST /api/reservations/{id}/payment` n'est pas encore sur `main` (sprint 7, partie serveur). En attendant, les deux pages se testent avec `FakeServerMain`, qui implémente le paiement au format du contrat.

## Tableau de bord exploitant (`/admin/dashboard.html`)

Contrat : `docs/contrats.md` §2.9. La page montre, en direct : les compteurs libres / occupées /
réservées, le total, le taux d'occupation, le tableau des places avec leur durée dans l'état courant,
le statut du Raspberry Pi et les anomalies reçues.

**`GET /api/dashboard` n'est pas encore implémenté côté serveur.** Les chiffres sont donc calculés
dans le navigateur à partir de `GET /api/spots` et du WebSocket, comme le prévoit le §2.4 tant que la
partie réelle manque. Le jour où la route arrive, seul `buildDashboard()` change.

Deux fichiers, séparés exprès :

| Fichier | Rôle |
|---|---|
| `back-office/js/dashboard-model.js` | **tous les calculs, sans DOM** : résumé par état, taux d'occupation, durées, dépassement de durée, tri naturel des places (A2 avant A10), journal des alertes, lecture du statut du Pi. Testé dans Node. |
| `back-office/js/dashboard.js` | câblage : abonnement à `realtime.js`, écriture dans la page. |

Messages du WebSocket portant un champ `type` (§2.6, ajout validé au sprint 5), reçus par
`onOtherMessage` et destinés aux exploitants seuls :

- `{ "type": "event", "event": { … } }` → une ligne dans « Alertes » ;
- `{ "type": "pi_status", "online": true, "fps": …, "cpu_temp": … }` → le panneau « Raspberry Pi ».

Trois choix qui se voient à l'écran :

- tant qu'aucun message `pi_status` n'est arrivé, le Pi est « **statut inconnu** », pas « hors ligne » :
  une pastille rouge avant le premier message serait une fausse alerte ;
- sur un parking vide, le taux d'occupation vaut « – » et non « 0 % » : aucune place n'est pas la même
  chose que rien d'occupé ;
- la couleur ne porte jamais seule l'information : l'état est aussi écrit en toutes lettres à côté de
  la pastille.

Essai à la main : lancer `FakeServerMain` (voir « Lancer en local » plus haut), se connecter sur `/admin/` avec
`operateur@exemple.tn` / `operateur123`. Le faux serveur envoie aussi, **aux exploitants seulement**,
un `pi_status` toutes les 5 modifications et une anomalie de temps en temps. Arrêter le serveur :
les chiffres grisent (« Reconnexion… ») ; le relancer : tout repart sans recharger la page.

## Configuration du parking (`/admin/config.html`)

Contrat : `docs/contrats.md` §2.10 et §4.3. Trois parties :

| Partie | Lecture | Enregistrement |
|---|---|---|
| Places : type et durée maximale (clic sur le plan ou « Modifier » dans le tableau) | `GET /api/config/layout` + `GET /api/spots` | `PATCH /api/config/spots/{id}` |
| Zones interdites : nom et rectangle en cm (ajouter, modifier, supprimer) | `GET /api/config/layout` | `PUT /api/config/layout` (plan complet) |
| Tarif et délais | `GET /api/config/settings` | `PATCH /api/config/settings` |

- Les `PATCH` n'envoient que les champs modifiés.
- Une zone a **deux descriptions**, reliées par son nom : le rectangle en centimètres (cette page) et le contour en pixels vu par la caméra (calibration). Changer l'une ne change pas l'autre.
- Pour montrer une alerte `overstay` pendant la démo : mettre la durée maximale d'une place à 2 minutes.
- Si le serveur n'a pas encore `/api/config/layout`, le plan est lu avec `GET /api/parking` et les zones passent en lecture seule.

## Comptes et autorisations (`/admin/users.html`)

Contrat : `docs/contrats.md` §2.11. Liste des comptes avec recherche et filtres (faits dans le navigateur), création d'un compte (conducteur ou opérateur), changement de nom et de rôle, désactivation, autorisations PMR et électriques avec une date de fin facultative.

- Un opérateur ne peut ni désactiver son propre compte, ni changer son propre rôle : les champs sont bloqués, et le serveur le refuse aussi (`409 action_not_allowed`).
- Désactiver un compte, donner le rôle opérateur et retirer une autorisation demandent une confirmation.
- Il n'y a pas de suppression de compte ni de changement de mot de passe : le contrat n'a pas de route pour cela.

**Comportements provisoires** de la fausse API, non précisés par le contrat et à valider avec Amal (marqués `PROVISOIRE` dans `AdminRoutes.java`) :

- `PATCH /api/config/spots/{id}` : valeur invalide → `400 invalid_config` ; la réponse `200` est la place au format de `GET /api/spots` ; gardé en mémoire seulement.
- `PATCH /api/users/{id}` : seuls `name`, `role` et `active` ; `email` ou `password` → `400 invalid_request`. Compte désactivé : connexion → `403 account_disabled`, jetons en cours → `401`.
- Autorisations : fin déjà passée → `400 invalid_request` ; une autorisation expirée n'en bloque pas une nouvelle ; doublon non expiré (même compte, même type) → `409 permission_already_exists` ; permis aussi pour un compte `OPERATOR`.

**État du serveur :** ces routes (§2.10 sauf les polygones, et §2.11) ne sont pas encore sur `main`. En attendant, les deux pages se testent avec `FakeServerMain` ; sur le vrai serveur, elles affichent « fonction pas encore disponible ».

Essai à la main : se connecter sur `/admin/` avec `operateur@exemple.tn`, ouvrir « Comptes et autorisations », désactiver `conducteur@exemple.tn`, puis essayer de se connecter avec ce compte sur `/login.html` (« Ce compte est désactivé »).

## Régénérer les icônes

```bash
cd frontend/tools
mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.GenerateIconsCli
```
