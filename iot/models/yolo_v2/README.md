# Modèle YOLO v2 (sprint 4)

Fichier : [`../yolo_v2.pt`](../yolo_v2.pt). Détecteur YOLO11n à une seule classe, `voiture` (identifiant 0).
Entraîné sur Kaggle (GPU) avec [`iot/entrainement/entrainer_yolo_v1.ipynb`](../../entrainement/entrainer_yolo_v1.ipynb), le 17 décembre 2026.

## Ce qui change par rapport à la v1

La v1 n'avait pas encore de vraies photos de la maquette : le lot 3 était entièrement **dessiné** (600 images synthétiques). Pour la v2, ces 242 vraies photos de la maquette (caméra fixe du téléphone, voir [`iot/annotation/README.md`](../../annotation/README.md)) remplacent le lot 3 synthétique.

## Entraînement

| Paramètre | Valeur |
|---|---|
| Modèle de départ | `yolo11n.pt` (pré-entraîné sur COCO) |
| Epochs | 50 (maximum), `patience=10` : pas d'arrêt anticipé, les 50 ont tourné |
| Taille d'image | 640 |
| Batch | 16 |
| Graine | 42 |
| Ultralytics | 8.4.245 (Kaggle) |

**Dataset** : les lots 1, 2 et 3 réunis, soit **695 images et 6 967 voitures**, découpés en 70 / 15 / 15 :

| Partie | Images | Voitures |
|---|---|---|
| Entraînement | 495 | 4 947 |
| Validation | 89 | 585 |
| Test | 111 | 1 435 |

Par source : 300 images synthétiques du lot 2 (`synth_`, vraies voitures découpées collées sur fond dessiné), **242 vraies photos de la maquette** (`maquette_`), 80 CARPK et 73 toy-car-detection. Le lot 1 ne contient ici que `carpk_` et `toycar_` (153 images) : les 21 anciennes `photos_` n'ont pas été reconstruites localement pour cet entraînement.

## Métriques

| Partie | mAP50 | mAP50-95 | Précision | Rappel |
|---|---|---|---|---|
| Validation | 0,989 | 0,833 | 0,993 | 0,983 |
| Test (évalué une seule fois) | 0,977 | 0,756 | 0,978 | 0,953 |

Validation, par seuil de confiance (une détection est juste si IoU ≥ 0,5), mesurée avec `evaluer_modele.py` (89 images, 585 voitures) :

| Seuil | Justes | Fausses | Manquées | Précision | Rappel | F1 |
|---|---|---|---|---|---|---|
| 0,25 | 579 | 12 | 6 | 0,980 | 0,990 | 0,985 |
| **0,40** | 579 | 6 | 6 | 0,990 | 0,990 | **0,990** |
| 0,50 | 577 | 5 | 8 | 0,991 | 0,986 | 0,989 |
| 0,60 | 575 | 4 | 10 | 0,993 | 0,983 | 0,988 |
| 0,70 | 573 | 3 | 12 | 0,995 | 0,979 | 0,987 |

**Même seuil optimal que la v1 (0,40)** : pas besoin de changer `confidence_threshold` dans `occupation_config.json`.

## Comparaison v1 → v2

| | v1 (tout synthétique pour le lot 3) | v2 (242 vraies photos) |
|---|---|---|
| Images d'entraînement total | 774 | 695 |
| Part de synthétique pur (lot 3 dessiné) | 600 / 774 (78 %) | 0 |
| mAP50 validation | 0,995 | 0,989 |
| mAP50-95 validation | 0,899 | 0,833 |
| mAP50-95 test | 0,784 | 0,756 |

**Les scores baissent légèrement, et c'est attendu, pas un recul** : la v1 était dominée (78 %) par des images synthétiques « faciles » (voitures dessinées nettes, fond uniforme), ce qui gonflait ses métriques. La v2 contient de vraies photos avec éclairage variable, plis sur le papier, fond en carton — plus difficile, donc plus représentatif de ce que verra vraiment la caméra du Pi. C'est exactement la mise en garde du README de la v1 : *« rien ne garantit les performances dans les conditions de la démo »* — la v2 commence à répondre à cette question avec de vraies données.

## Lecture des courbes ([`results.svg`](results.svg))

- Les pertes d'entraînement et de validation baissent régulièrement sur les 50 epochs, sans remontée de la validation : pas de surapprentissage.
- Le modèle progresse encore à l'epoch 50 : le mAP50-95 de validation passe de 0,768 (epoch 20) à 0,833 (epoch 50, le meilleur) — comme pour la v1, 50 epochs ne suffisent pas encore à atteindre un plateau.

## Limites

- **Une seule série de prises de vue** pour les 242 photos réelles : variété d'éclairage et d'arrière-plan encore limitée (toujours le même carton, la même pièce).
- **Le fond (feuille imprimée) a des plis et des taches visibles** sur toutes les photos réelles : bruit de fond constant, qui ne devrait pas gêner la détection (aucune boîte ne porte dessus) mais reste à surveiller si les scores de confiance sur fond réel s'avèrent plus bas qu'attendu en démo.
- **Lot 1 incomplet localement** : les 21 `photos_` du sprint 2 n'étaient pas reconstruites ici ; à ajouter si on relance un entraînement.
- **Toujours pas de photo prise avec la caméra du Raspberry Pi** (câble caméra cassé, voir le journal du projet) : ces photos viennent du téléphone, fixé sur trépied. L'angle, la hauteur et l'optique diffèrent probablement un peu de la caméra finale.

## Pistes pour la v3

- Réparer ou remplacer le câble de la caméra du Pi, et ajouter de vraies photos prises avec elle (conditions finales exactes).
- Reconstruire le lot 1 complet (avec les 21 `photos_`) avant le prochain entraînement.
- Varier l'éclairage et la position de la feuille (plusieurs séances de prise de vue, pas une seule).
- Revalider le seuil de recouvrement (`overlap_threshold`, sprint 5) avec ce modèle sur les vraies photos annotées, comme recommandé dans `iot/README.md`.

> ⚠️ **Le jeu de test ne doit pas servir à régler la v3.** Comme pour la v1, tous les choix de la v3 (epochs, seuils, données) se font sur la **validation**. Le test ne sert qu'à l'évaluation finale.

## Fichiers

| Fichier | Contenu |
|---|---|
| `results.csv`, `results.svg` | Pertes et métriques à chaque epoch |
| `confusion_matrix.svg` | Matrice de confusion sur la validation |
| `metriques.json` | Hyperparamètres et métriques (validation et test), écrits par le notebook |

Pour évaluer le modèle en local (sur la validation uniquement) :

```powershell
python iot/entrainement/evaluer_modele.py --modele iot/models/yolo_v2.pt
```
