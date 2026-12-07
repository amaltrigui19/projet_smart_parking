# Partie IoT & IA — Détection des places par caméra

Responsable : Maissa Ben Mrad

Cette partie tourne sur le **Raspberry Pi 4** installé au-dessus du parking.
Elle joue le rôle des « yeux » du système :

```
1. REGARDER     →  2. RECONNAÎTRE   →  3. COMPRENDRE         →  4. PRÉVENIR
caméra             YOLO détecte        quelle place est        message MQTT
                   les voitures        occupée ? anomalies ?   vers le serveur
```

**Privacy by design** : les images sont analysées en mémoire puis supprimées.
Aucune image, aucune vidéo, aucune plaque n'est enregistrée ni envoyée :
seuls de petits messages texte (état des places, événements) quittent le Pi.

## Avancement

| Sprint | Tâche | État |
|---|---|---|
| S1 | Structure du dossier, contrats MQTT et polygones, test YOLO pré-entraîné, photo prise par le Pi | **fait** |
| S2 | Annotation du dataset, **lot 1** (sans maquette : datasets publics et photos de test, voir [Dataset — lot 1](#dataset--lot-1)) | **fait** |
| S2 | Maquette (avec l'équipe) | **pas encore construite** |
| S3 | Lot 1 rangé dans le dossier Google Drive de l'équipe ([Récupérer le lot 1](#récupérer-le-lot-1)) | **fait** |
| S3 | Annotation des lots 2 et 3 (matériel de la maquette toujours absent : solution à décider en équipe) | à faire |
| S4 | Fine-tuning YOLO11n sur les 3 lots, export NCNN, optimisation sur le Pi | à faire |
| S5 | Calcul de l'occupation : recouvrement boîte/polygone (voir [Étape 2](#étape-2--calcul-de-loccupation-sprint-5)) | **fait** |
| S5 | Lissage temporel et réglage des seuils sur la validation (voir [Étape 3](#étape-3--lissage-et-réglage-des-seuils-sprint-5)) | **fait** |
| S5 | Vérification des seuils sur de vraies photos de la maquette | à faire (maquette pas encore construite) |
| S8 | Anomalies (voiture à cheval, zone interdite) | à faire |
| S4–S5 | Client MQTT (TLS, file locale hors ligne) | à faire |
| S6–S8 | Mesures de performance | à faire |
| S9–S10 | Intégration, démo, documentation | à faire |

## Installation (PC ou Raspberry Pi)

```bash
python -m venv venv
source venv/bin/activate        # Windows : venv\Scripts\activate
pip install -r requirements.txt
```

## Étape 0 — Tester YOLO sur des voitures miniatures

1. Mettre 10 à 20 photos de voitures jouets **vues du dessus** dans `photos_test/`.
2. Lancer :
   ```bash
   python test_yolo.py --photos photos_test/
   ```
3. Regarder les images annotées dans `resultats/<type>/` (par exemple `resultats/world/`).

## Étape 1 — Caméra du Raspberry Pi (sprint 1)

Installation du Pi et de la caméra : voir [`../docs/installation-pi.md`](../docs/installation-pi.md).

Prendre une photo (depuis la racine du dépôt) :

```bash
python iot/capture.py                                # une photo dans iot/photos_test/
python iot/capture.py --largeur 1920 --hauteur 1080  # autre résolution
python iot/capture.py --nom maquette.jpg             # nom de fichier choisi
python iot/capture.py --nombre 10 --intervalle 3     # 10 photos, une toutes les 3 s
python iot/capture.py --source opencv --camera 0     # forcer une webcam USB
```

Le script choisit tout seul le module caméra (picamera2) s'il en trouve un, sinon une webcam (OpenCV),
et affiche une **mesure de netteté** pour chaque photo (variance du laplacien : plus elle est élevée,
plus l'image est nette ; la valeur dépend de la scène, elle sert à comparer deux réglages).

Les photos vont dans `iot/photos_test/`, dossier ignoré par Git. Elles servent à régler la caméra et à
constituer le dataset de la maquette. Dans le fonctionnement normal du système, **les images ne sont
jamais enregistrées** (privacy by design).

Tests (sans caméra) :

```bash
cd iot
python -m unittest test_capture -v
```

## Étape 2 — Calcul de l'occupation (sprint 5)

`occupation.py` est l'étage entre le détecteur et MQTT :

```
caméra → YOLO → [boîtes des voitures] → occupation.py → [états des places] → MQTT
```

Le module est **indépendant de YOLO** : ses fonctions prennent de simples boîtes
englobantes. Il se teste donc avec des rectangles écrits à la main, et le détecteur peut
changer (v1, v2, export NCNN sur le Pi) sans toucher à ce fichier.

Pour chaque place de `places.json` (contrat §5.2), le recouvrement entre chaque boîte et le
polygone de la place est mesuré avec `shapely`. Une place est `occupied` dès qu'une boîte la
recouvre au-delà du seuil, `free` sinon.

### Les deux seuils

| Seuil | Option | Défaut | D'où vient le défaut |
|---|---|---|---|
| Confiance de la détection | `--confidence` | `0.40` | meilleur F1 de `yolo_v1` sur la validation ([fiche du modèle](models/yolo_v1/README.md)) |
| Recouvrement boîte / polygone | `--overlap-threshold` | `0.35` | **valeur de départ seulement**, à calibrer sur la maquette |

Les deux sont des **paramètres**, jamais des valeurs en dur : leur réglage définitif se fait
sur la maquette une fois le modèle entraîné sur de vraies photos (sprint 5, Mer-Jeu).

### Les quatre façons de mesurer le recouvrement (`--metric`)

| Valeur | Formule | Quand l'utiliser |
|---|---|---|
| `min` (défaut) | intersection / min(aire de la boîte, aire de la place) | robuste quand la voiture et la place n'ont pas la même taille : une petite voiture miniature entièrement dans une grande place vaut 1,0 |
| `spot` | intersection / aire de la place | « quelle fraction de la place est couverte » |
| `box` | intersection / aire de la boîte | « quelle fraction de la voiture est dans la place » |
| `iou` | intersection / union | le plus strict : les deux formes doivent coïncider |

### Utilisation

```bash
cd iot

# états à partir d'un fichier de boîtes (ni modèle ni caméra nécessaires)
python occupation.py --layout places.exemple.json --detections boites.json

# états à partir d'une photo, en faisant tourner le modèle
python occupation.py --layout places.exemple.json --image photos_test/maquette.jpg \
    --model models/yolo_v1.pt --annotate sorties/controle.jpg

# autres seuils, sortie JSON
python occupation.py --layout places.exemple.json --detections boites.json \
    --confidence 0.5 --overlap-threshold 0.45 --metric spot --json
```

Format du fichier de boîtes : une liste JSON, soit d'objets
`[{"x1": 40, "y1": 60, "x2": 130, "y2": 200, "confidence": 0.9}, ...]`, soit de tableaux
`[[40, 60, 130, 200, 0.9], ...]` (confiance facultative).

Exemple de sortie :

```
P1 — 5 detection(s), metric min, confidence >= 0.4, overlap >= 0.35
spot    state        overlap  box
A1      occupied       1.000  #0
A2      free           0.000  -
A3      occupied       1.000  #1
A4      occupied       0.875  #2

1 free / 3 occupied (of 4)
```

### Ce que le module ne fait pas (volontairement)

- **Pas de lissage temporel** : chaque appel décrit une seule image. Le lissage (un
  changement validé après 3 images identiques) est la partie 2 du sprint 5.
- **Pas de publication MQTT** : c'est `mqtt_client.py` au sprint 6.
- **Pas de détection d'anomalies** : les règles du sprint 8 arrivent plus tard, mais
  `spot_overlaps()` et `forbidden_zone_overlaps()` exposent déjà les chiffres bruts dont
  elles auront besoin. Une voiture à cheval marque d'ailleurs **les deux places** comme
  occupées : c'est exactement la signature que la règle `straddling` lira.

### Validation du fichier `places.json`

Le chargement refuse les fichiers qui feraient des dégâts plus tard : polygone de moins de
3 points, contour qui se croise (sommets cliqués dans le désordre dans l'outil de
calibration), identifiant de place en double, type de place hors contrat, polygone qui sort
de la résolution déclarée. `--no-strict` lève les deux derniers contrôles.

### Tests (sans caméra ni modèle)

```bash
cd iot
python -m unittest test_occupation -v
```

38 tests : voiture bien garée, place vide, voiture à cheval sur deux places, voiture dans
l'allée, détection peu sûre ignorée, seuil de recouvrement effectivement paramétrable,
les quatre métriques, fichiers `places.json` invalides, et la ligne de commande.

## Étape 3 — Lissage et réglage des seuils (sprint 5)

```
YOLO → occupation.py (état brut d'une image) → smoothing.py (changements validés) → MQTT
```

### Lissage (`smoothing.py`)

Une main devant la caméra ou une détection manquée fait clignoter l'état brut. Un changement n'est donc validé qu'après **3 images identiques de suite** (paramétrable).

- Seuls les changements validés sortent, au format du contrat MQTT : `{"spot", "state", "since"}`.
- `since` est l'heure de la **première** des 3 images : le moment où la voiture est arrivée ou partie.
- Le premier état d'une place demande aussi 3 images.
- Place absente d'une image : son compteur repart de zéro, son dernier état validé est gardé.

### Réglages (`occupation_config.json`)

| Réglage | Valeur | Défaut si absent |
|---|---|---|
| `confidence_threshold` | `0.40` | celui d'`occupation.py` (`0.40`) |
| `overlap_threshold` | `0.30` | celui d'`occupation.py` (`0.35`) |
| `consecutive_frames` | `3` | `3` |

Lu par `occupation_config.py` (`load_config()`). Une valeur invalide ou un nom inconnu provoque une erreur. La ligne de commande d'`occupation.py` ne lit pas ce fichier : elle garde ses propres options.

### Choix des seuils (`tune_thresholds.py`)

Mesuré le 7 décembre 2026 avec `yolo_v1.pt`, sur la **validation uniquement** (jamais le test) :

```bash
python iot/tune_thresholds.py        # dataset en place dans iot/dataset/
```

**Confiance** (112 images, 757 voitures) : `0.40` a le meilleur F1.

| Seuil | Justes | Fausses | Manquées | F1 |
|---|---|---|---|---|
| 0.25 | 753 | 18 | 4 | 0.9856 |
| 0.30 | 753 | 15 | 4 | 0.9875 |
| 0.35 | 753 | 10 | 4 | 0.9908 |
| **0.40** | 753 | 10 | 4 | **0.9908** |
| 0.45 | 751 | 9 | 6 | 0.9901 |
| 0.50 | 750 | 8 | 7 | 0.9901 |
| 0.60 | 747 | 8 | 10 | 0.9881 |
| 0.70 | 739 | 3 | 18 | 0.9860 |

**Recouvrement** (57 images du lot 3, 227 places occupées et 211 libres) : de `0.10` à `0.90`, **aucune erreur**. Une place libre ne dépasse jamais 0.07 et une place occupée ne descend jamais sous 0.93. Seules les 9 voitures à cheval départagent les seuils :

| Seuil | 0.20 | 0.25 | **0.30** | 0.35 | 0.40 | 0.45 | 0.50 |
|---|---|---|---|---|---|---|---|
| Voitures à cheval vues sur leurs deux places | 9/9 | 8/9 | **8/9** | 6/9 | 5/9 | 1/9 | 0/9 |

`0.30` est le seuil le plus haut qui en voit encore au moins 80 % : on n'annonce pas libre une place à moitié prise, et la règle `straddling` du sprint 8 a besoin des deux places.

Le plan des places vient du générateur du lot 3, rejoué avec sa graine ; les boîtes rejouées doivent correspondre aux labels du dataset, sinon la mesure est annulée.

> **Limites** : ces 57 images sont synthétiques, vues exactement du dessus, avec l'ancienne géométrie (60 × 40 cm) et des polygones parfaits. 9 voitures à cheval, c'est peu. Les deux seuils sont **à revérifier sur de vraies photos de la maquette**.

### Démo (`demo_smoothing.py`)

```bash
python iot/demo_smoothing.py               # séquence bruitée : 14 changements bruts, 2 validés
python iot/demo_smoothing.py --frames 1    # sans lissage, pour comparer
python iot/demo_smoothing.py --publish     # + envoi MQTT, pile Docker lancée : le plan change en direct
```

Avec `--publish` : TLS, compte `pi`, retain, QoS 1. Le mot de passe est lu dans `MQTT_PASSWORD_PI` (variable d'environnement, sinon `server/.env`). Pour la VM : `--host smartparking-supcom.mooo.com`.

### Tests (ni caméra, ni modèle, ni broker)

```bash
pip install pytest shapely
cd iot
python -m pytest test_smoothing.py -v
```

## Contrat MQTT (contrat en anglais, `docs/contrats.md` §5)

| Topic | Exemple de message | Envoyé quand |
|---|---|---|
| `parking/P1/spots/<id>` | `{"spot":"A3","state":"occupied","since":"2026-11-20T10:02:11Z"}` | une place change d'état (retain, QoS 1) |
| `parking/P1/events` | `{"type":"straddling","spots":["A3","A4"],"ts":"..."}` | début d'une anomalie |
| `parking/P1/events` | `{"type":"forbidden_zone","zone":"allee1","ts":"..."}` | début d'une anomalie |
| `parking/P1/pi/status` | `{"online":true,"fps":0.8,"cpu_temp":61}` | toutes les 60 s |

- `state` : `free` ou `occupied`.
- La règle « véhicule ventouse » (`overstay`) est calculée par le serveur à partir du champ `since`.
- Connexion au broker Mosquitto en TLS (port 8883).

## Contrat des polygones (à valider avec la partie application)

Le fichier `places.json` décrit le contour de chaque place sur l'image de la caméra
(coordonnées en pixels) : `parking`, `resolution`, `spots[id, type, max_duration_min, polygon]`,
`forbidden_zones[id, polygon]`. Il sera généré par l'outil de calibration de l'application ;
`places.exemple.json` sert de modèle en attendant.

## Structure prévue

```
iot/
├── README.md
├── requirements.txt
├── places.exemple.json
├── test_yolo.py          # S1 : test du modèle pré-entraîné
├── capture.py            # S1 : prise de photo (module caméra ou webcam)
├── test_capture.py       # S1 : tests de capture.py
├── annotation/           # S2 : scripts du dataset (pré-annotation, Label Studio, préparation, vérification)
├── dataset/              # S2 : lots au format YOLO — NON versionné, sauf data.yaml.exemple
├── entrainement/         # S4 : notebook Kaggle, évaluation locale
├── models/               # S4 : modèles entraînés (.pt) et leurs fiches
├── occupation.py         # S5 : détections → états des places (recouvrement)
├── test_occupation.py    # S5 : tests d'occupation.py (sans caméra ni modèle)
├── occupation_config.json # S5 : seuils et nombre d'images (lu par occupation_config.py)
├── smoothing.py          # S5 : lissage, changements validés après 3 images
├── test_smoothing.py     # S5 : tests du lissage et des réglages
├── tune_thresholds.py    # S5 : comparaison des seuils sur la validation
├── demo_smoothing.py     # S5 : séquence bruitée, envoi MQTT avec --publish
├── detecteur.py          # caméra + YOLO              (à venir)
├── mqtt_client.py        # envoi + file locale       (à venir)
└── main.py               # boucle principale          (à venir)
```
## Résultats du test S1 — comparaison de 3 modèles pré-entraînés

Test sur 21 images de voitures miniatures vues du dessus (seuil de confiance 0,25) :

| Modèle | Images avec détection | Véhicules détectés | Temps / image (PC) |
|---|---|---|---|
| YOLO11n (COCO) | 5 / 21 | 16 | 0,16 s |
| YOLO11n-OBB (DOTA, aérien) | 1 / 21 | 2 | 0,52 s |
| YOLOv8s-World (texte « toy car ») | 19 / 21 | 52 | 0,35 s |

**Conclusions :**
- Le modèle COCO (photos prises au sol) et le modèle OBB (images satellites, petits objets)
  ne reconnaissent pas les voitures miniatures vues du dessus.
- YOLO-World, guidé par une description en texte, détecte des voitures sur presque toutes
  les images, mais il est trop lourd pour le Raspberry Pi.
- **Plan retenu :** utiliser YOLO-World pour pré-annoter automatiquement les photos de la
  maquette, puis fine-tuner YOLO11n (léger) pour le déploiement sur le Pi (S3–S4).

  - Vérification visuelle : aucune fausse détection ; les oublis concernent les voitures
  sombres sur fond sombre, les voitures inclinées et les voitures coupées au bord de l'image.
  → La maquette utilisera un fond contrasté et un cadrage montrant toutes les places en entier.

## Dataset — lot 1

Sprint 2. Le dataset sert à **fine-tuner YOLO11n** au sprint 4 : une seule classe, `voiture` (identifiant 0), au format YOLO. Le lot 1 est rangé dans le dossier Google Drive de l'équipe ([Récupérer le lot 1](#récupérer-le-lot-1)) ; scripts et procédure des lots suivants : [`annotation/README.md`](annotation/README.md).

> **La maquette n'est pas encore construite.** Le lot 1 se compose donc de datasets publics et de nos photos de test. La chaîne de travail est celle prévue pour la maquette (pré-annotation YOLO-World, correction humaine dans Label Studio, export YOLO, vérification) : seule la source des images changera.

### Contenu (vérifié par `verifier_dataset.py` : aucune erreur)

| Source (préfixe) | Images | Voitures | Voitures / image | Taille des voitures* | Origine |
|---|---|---|---|---|---|
| `toycar_` | 73 | 76 | 1,0 | grandes | toy-car-detection (Roboflow, v4), annotations existantes vérifiées |
| `carpk_` | 80 | 5 059 | 63,2 | petites et moyennes | Échantillon de « CARPK 2 » (graine 42) : 74 CARPK + 6 PUCPR+ |
| `photos_` | 21 | 77 | 3,7 | moyennes et grandes | Nos photos de test, pré-annotées par YOLO-World puis corrigées à la main dans Label Studio |
| **Total** | **174** | **5 212** | 30,0 | | |

\* Taille de la boîte si l'image est ramenée à 640 × 640 : petite < 32 × 32 px, moyenne < 96 × 96 px, grande au-delà.

**Points de vigilance :**
- **Vues de toy-car-detection** (73 images classées une par une) : **21 vues du dessus**, **22 vues en plongée** (de biais, d'en haut) et **30 vues de côté ou de face**. Notre caméra regarde du dessus : ce dataset sert surtout à la variété (couleurs, formes de voitures miniatures).
- **Échelle** : CARPK montre beaucoup de petites voitures réelles, toy-car une grande voiture par image. Sur la maquette, les voitures seront de taille moyenne : **les photos de la maquette (lots 2 et 3) restent indispensables**.
- **Nettoyage de toy-car-detection** :
  - export augmenté × 3 : une seule variante gardée par image d'origine ;
  - polygones convertis en rectangles ;
  - classe `objects` supprimée (elle doublait une voiture déjà annotée, recouvrement de 99 %) ;
  - 5 boîtes en double fusionnées ;
  - 31 images sans voiture ignorées (pièces, écrans, visage d'une personne) ;
  - 3 images exclues : 2 captures d'écran avec des boîtes déjà dessinées, 1 photo avec un visage ;
  - 1 oubli corrigé à la main : la camionnette rouge de `toy-car-21`.
- **Photos de test** : les 4 fichiers AVIF de `photos_test/` ne sont pas lisibles par OpenCV et ont été ignorés (21 photos sur 25).

### Sources, licences et citations

| Dataset | Licence | Conditions |
|---|---|---|
| **toy-car-detection** (workspace Roboflow `parkitnowprototype`) | **CC BY 4.0** | Utilisation et modification libres, à condition de citer l'auteur |
| **CARPK** et **PUCPR+** (Hsieh et al., ICCV 2017), via le projet Roboflow « CARPK 2 » (`anis-elahi`) | Réservé à la recherche | **Usage académique uniquement**, selon les auteurs (https://lafi.github.io/LPN/). Une partie des images PUCPR+ vient de PKLot ; les droits restent à leurs propriétaires. La mention CC BY 4.0 affichée sur Roboflow vient de la personne qui a déposé le dataset, pas des auteurs. Le fork Roboflow utilisé pour le téléchargement a été supprimé. |
| **Photos de test** (`iot/photos_test/`) | Droits d'auteur (images trouvées sur Internet, dont certaines avec filigrane) | Usage personnel de test uniquement ; jamais publiées, jamais envoyées sur Roboflow |

**Images jamais versionnées** : aucune image ni aucun label de `iot/dataset/` n'est dans Git (voir `.gitignore`). Seuls sont versionnés les scripts et `data.yaml.exemple` ; les lots sont dans le dossier Google Drive de l'équipe.

Citations :

```bibtex
@misc{toy-car-detection-f5tno_dataset,
  title        = {toy-car-detection Dataset},
  type         = {Open Source Dataset},
  author       = {ParkItNowPrototype},
  howpublished = {\url{https://universe.roboflow.com/parkitnowprototype/toy-car-detection-f5tno}},
  journal      = {Roboflow Universe},
  publisher    = {Roboflow},
  year         = {2025},
  note         = {version 4, licence CC BY 4.0, consulté le 10 novembre 2026}
}

@inproceedings{Hsieh_2017_ICCV,
  author       = {Meng-Ru Hsieh and Yen-Liang Lin and Winston H. Hsu},
  booktitle    = {The IEEE International Conference on Computer Vision (ICCV)},
  title        = {Drone-based Object Counting by Spatially Regularized Regional Proposal Networks},
  year         = {2017},
  organization = {IEEE}
}
```

### Récupérer le lot 1

Le lot 1 n'est plus reconstruit : il est rangé, vérifié, dans le dossier Google Drive de l'équipe **« Smart Parking - Dataset IoT »** (accès réservé à l'équipe). Télécharger l'archive du lot 1, l'extraire dans `iot/dataset/`, puis vérifier (depuis la racine du dépôt) :

```
python iot/annotation/verifier_dataset.py --dossier iot/dataset/lot1 --apercu 12
```

Résultat attendu : `TOTAL 174 images, 5212 voitures`, puis `Aucune erreur : le lot est prêt.` Règles du dossier partagé : [`annotation/README.md`, section 2](annotation/README.md#2-dossier-partagé-du-dataset-google-drive).

Emplacement, **non versionné** :

```
iot/dataset/
├── data.yaml.exemple        # seul fichier versionné : modèle de configuration YOLO (copié en data.yaml au sprint 4)
├── lot1/                    # LE LOT 1 : images/ + labels/ (toycar_*, carpk_*, photos_*)
├── pre_annotations/         # sortie de pre_annoter.py + fichier d'import Label Studio (lots suivants)
├── exports/                 # exports JSON de Label Studio
├── corrections/             # images corrigées, au format YOLO
└── apercu/                  # images de contrôle avec les boîtes dessinées
```

### Quand la maquette sera prête (lots 2 et 3)

1. **Photos** : sur le Pi, avec le cadrage définitif de la caméra fixe (contrat §4.4), prendre des séries variées. Faire varier l'éclairage, le nombre de voitures, les places vides et pleines, les voitures à cheval, les voitures en zone interdite et les couleurs (pas de voiture noire) :
   ```
   python iot/capture.py --sortie iot/dataset/maquette/brut --largeur 640 --hauteur 480 --nombre 30 --intervalle 5
   ```
   Déplacer les voitures entre deux photos. Viser environ 150 photos pour les lots 2 et 3.
2. **Pré-annoter** (même script, autre dossier d'entrée) :
   ```
   python iot/annotation/pre_annoter.py --entree iot/dataset/maquette/brut --sortie iot/dataset/pre_annotations/maquette --format label-studio
   ```
3. **Corriger** dans Label Studio : nouveau projet, stockage *Local files* sur `…\iot\dataset\pre_annotations\maquette\images`, import du JSON, puis export JSON (`annotation/README.md`, section 3).
4. **Ajouter** au lot 2 :
   ```
   python iot/annotation/label_studio.py depuis-ls --export iot/dataset/exports/maquette.label-studio.json --sortie iot/dataset/corrections/maquette
   python iot/annotation/preparer_datasets.py --source iot/dataset/corrections/maquette --nom maquette --sortie iot/dataset/lot2 --seuil-doublons 0
   python iot/annotation/verifier_dataset.py --dossier iot/dataset/lot2 --apercu 12
   ```
5. Au sprint 4 : répartir les lots en `entrainement/` et `validation/`, puis copier `dataset/data.yaml.exemple` en `dataset/data.yaml`.

Les photos de la maquette nous appartiennent : elles pourront être partagées dans l'équipe, mais **elles ne vont pas non plus dans Git** (taille du dépôt).
