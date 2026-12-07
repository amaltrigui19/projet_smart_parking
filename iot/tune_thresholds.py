"""
Sprint 5 — Régler les seuils d'occupation sur la VALIDATION (jamais sur le test).

1. Confiance : toutes les images de validation. Détections justes, fausses et manquées par seuil
   (IoU >= 0,5), avec les fonctions d'entrainement/evaluer_modele.py.
2. Recouvrement : les images de validation du lot 3, les seules dont on connaît le plan. Ce lot est
   synthétique et généré avec une graine fixe : on rejoue son générateur (la version qui a produit le
   lot, lue dans l'historique Git) pour retrouver les polygones des places et les places occupées.
   Les boîtes rejouées sont comparées aux labels du dataset : au moindre écart, l'étape est annulée.
   Les états sont ensuite calculés par occupation.py à partir des détections du modèle.

Les voitures à cheval sont comptées à part : dire laquelle des deux places est « occupée » est un choix.
Colonne « cheval » : voitures vues sur les DEUX places, ce que lira la règle `straddling` du sprint 8.

Règle de choix : le meilleur F1. À égalité, le seuil le plus haut (moins de fausses détections sur de
vraies images) ; pour le recouvrement, le plus haut qui voit encore 80 % des voitures à cheval sur leurs
deux places, pour ne pas annoncer libre une place à moitié prise.

Utilisation (depuis la racine du dépôt, dataset en place) :
    python iot/tune_thresholds.py
    python iot/tune_thresholds.py --confidences 0.3 0.4 0.5 --overlaps 0.3 0.4 0.5
Le script n'écrit rien : reporter les valeurs retenues dans occupation_config.json.
"""

from __future__ import annotations

import argparse
import random
import subprocess
import sys
import types
from dataclasses import dataclass
from pathlib import Path

from shapely.geometry import Polygon

IOT = Path(__file__).resolve().parent
sys.path.insert(0, str(IOT / "entrainement"))

from evaluer_modele import CLES, DATA_PAR_DEFAUT, compter, dossier_images, verites  # noqa: E402
from occupation import Layout, Spot, compute_spot_states, detections_from_yolo  # noqa: E402

# Version du générateur qui a produit le lot 3 (maquette de 60 x 40 cm, avant le passage à 45 x 30)
LOT3_GENERATOR = "c56b5b5:iot/annotation/generer_synthetique.py"
LOT3_SEED = 3
LOT3_IMAGES = 300
LABEL_TOLERANCE_PX = 1.5   # arrondis possibles d'une version d'OpenCV à l'autre
STRADDLING_SHARE = 0.8     # part des voitures à cheval à voir sur leurs deux places


@dataclass
class Scene:
    """Vérité terrain d'une image : plan en pixels, places occupées, paires de places à cheval."""

    layout: Layout
    occupied: set[str]
    straddled: list[tuple[str, str]]


def scores(tp: int, fp: int, fn: int) -> tuple[float, float, float]:
    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
    return precision, recall, f1


def best_thresholds(f1_by_threshold: dict[float, float]) -> list[float]:
    """Les seuils à égalité au meilleur F1."""
    best = max(f1_by_threshold.values())
    return [threshold for threshold, f1 in f1_by_threshold.items() if f1 == best]


# --- Vérité terrain des places (lot 3) -------------------------------------------------------


def scene_from_cars(generator, matrix, cars) -> Scene:
    spots = [
        Spot(spot_id, Polygon(generator.vers_pixels(matrix, generator.coins_rect(*rect))))
        for spot_id, rect in generator.PLACES_CM.items()
    ]
    occupied, straddled = set(), []
    for (x_cm, y_cm), _angle, case in cars:
        # Places de la rangée, de la plus proche de la voiture à la plus éloignée
        near = sorted(
            (abs(x + width / 2 - x_cm), spot_id)
            for spot_id, (x, y, width, height) in generator.PLACES_CM.items()
            if y <= y_cm <= y + height
        )
        if case == "place":
            occupied.add(near[0][1])
        elif case == "cheval":
            straddled.append((near[0][1], near[1][1]))
    layout = Layout("P1", (generator.LARGEUR, generator.HAUTEUR), spots, [])
    return Scene(layout, occupied, straddled)


def same_labels(generator, boxes, label_file: Path) -> bool:
    replayed = [line for line in (generator.ligne_yolo(box) for box, _ in boxes) if line]
    expected = label_file.read_text(encoding="utf-8").splitlines()
    if len(replayed) != len(expected):
        return False
    size = (generator.LARGEUR, generator.HAUTEUR) * 2
    return all(
        abs(float(a) - float(b)) * scale <= LABEL_TOLERANCE_PX
        for left, right in zip(replayed, expected)
        for a, b, scale in zip(left.split()[1:], right.split()[1:], size)
    )


def replay_lot3(images: list[Path]) -> dict[Path, Scene]:
    """Plan et places occupées des images du lot 3 présentes dans `images`. ValueError si impossible."""
    wanted = {image.stem: image for image in images if image.stem.startswith("synth_lot3_")}
    if not wanted:
        raise ValueError("aucune image du lot 3 dans la validation")
    source = subprocess.run(["git", "show", LOT3_GENERATOR], cwd=IOT, capture_output=True)
    if source.returncode != 0:
        raise ValueError(f"{LOT3_GENERATOR} introuvable dans l'historique Git (clone partiel ?)")
    generator = types.ModuleType("lot3_generator")
    generator.__file__ = str(IOT / "annotation" / "generer_synthetique.py")
    exec(compile(source.stdout.decode("utf-8"), LOT3_GENERATOR, "exec"), generator.__dict__)

    # generer_image() ne renvoie ni la caméra ni les voitures : on les note au passage
    seen = {}

    def spy(name):
        original = getattr(generator, name)

        def wrapper(rng):
            seen[name] = original(rng)
            return seen[name]

        setattr(generator, name, wrapper)

    spy("camera_aleatoire")
    spy("choisir_voitures")

    rng = random.Random(LOT3_SEED)
    scenes = {}
    for number in range(1, LOT3_IMAGES + 1):
        _, boxes, _ = generator.generer_image(rng)
        rng.randint(70, 95)   # qualité JPEG tirée par le générateur : garde la même suite aléatoire
        image = wanted.get(f"{generator.PREFIXE}{number:05d}")
        if image is None:
            continue
        if not same_labels(generator, boxes, image.parent.parent / "labels" / f"{image.stem}.txt"):
            raise ValueError(f"{image.name} : les boîtes rejouées ne correspondent pas aux labels")
        scenes[image] = scene_from_cars(generator, seen["camera_aleatoire"][0], seen["choisir_voitures"][0])
    return scenes


# --- Les deux tableaux ------------------------------------------------------------------------


def tune_confidence(truth, predictions, thresholds) -> float:
    print(f"\n1. Confiance : {len(truth)} images, {sum(map(len, truth.values()))} voitures (IoU >= 0,5)")
    print(f"{'seuil':>6}{'justes':>8}{'fausses':>9}{'manquées':>10}{'précision':>11}{'rappel':>8}{'F1':>8}")
    f1_by_threshold = {}
    for threshold in thresholds:
        counts = [
            compter([(d.x1, d.y1, d.x2, d.y2, d.confidence) for d in predictions[image]], boxes, threshold)
            for image, boxes in truth.items()
        ]
        tp, fp, fn = (sum(column) for column in zip(*counts))
        precision, recall, f1_by_threshold[threshold] = scores(tp, fp, fn)
        print(f"{threshold:6.2f}{tp:8d}{fp:9d}{fn:10d}{precision:11.3f}{recall:8.3f}"
              f"{f1_by_threshold[threshold]:8.4f}")
    return max(best_thresholds(f1_by_threshold))


def tune_overlap(scenes, predictions, thresholds, confidence) -> float:
    occupied, free, straddling = [], [], []   # recouvrements mesurés, selon la vérité terrain
    for image, scene in scenes.items():
        states = compute_spot_states(predictions[image], scene.layout, confidence_threshold=confidence)
        overlap = {state.spot_id: state.overlap for state in states}
        ambiguous = {spot_id for pair in scene.straddled for spot_id in pair}
        straddling += [min(overlap[a], overlap[b]) for a, b in scene.straddled]
        for spot_id, value in overlap.items():
            if spot_id not in ambiguous:
                (occupied if spot_id in scene.occupied else free).append(value)

    print(f"\n2. Recouvrement (confiance >= {confidence:.2f}) : {len(scenes)} images du lot 3, "
          f"{len(occupied)} places occupées, {len(free)} libres, {len(straddling)} voitures à cheval")
    print(f"{'seuil':>6}{'justes':>8}{'fausses':>9}{'manquées':>10}{'précision':>11}{'rappel':>8}{'F1':>8}"
          f"{'cheval':>9}")
    f1_by_threshold, seen_on_both = {}, {}
    for threshold in thresholds:
        # Même règle qu'occupation.py : occupée si recouvrement >= seuil
        tp = sum(value >= threshold for value in occupied)
        fp = sum(value >= threshold for value in free)
        seen_on_both[threshold] = sum(value >= threshold for value in straddling)
        precision, recall, f1_by_threshold[threshold] = scores(tp, fp, len(occupied) - tp)
        print(f"{threshold:6.2f}{tp:8d}{fp:9d}{len(occupied) - tp:10d}{precision:11.3f}{recall:8.3f}"
              f"{f1_by_threshold[threshold]:8.4f}{seen_on_both[threshold]:6d}/{len(straddling)}")
    print(f"Recouvrement le plus fort sur une place libre : {max(free, default=0):.2f} ; "
          f"le plus faible sur une place occupée : {min(occupied, default=0):.2f}")
    best = best_thresholds(f1_by_threshold)
    enough = [t for t in best if seen_on_both[t] >= STRADDLING_SHARE * len(straddling)]
    return max(enough) if enough else min(best)


def threshold(text: str) -> float:
    value = float(text)
    if not 0 < value <= 1:
        raise argparse.ArgumentTypeError("un seuil est compris entre 0 (exclu) et 1")
    return value


def main() -> int:
    parser = argparse.ArgumentParser(description="Régler les seuils d'occupation sur la validation")
    parser.add_argument("--model", type=Path, default=IOT / "models" / "yolo_v1.pt")
    parser.add_argument("--data", type=Path, default=DATA_PAR_DEFAUT, help="data.yaml du dataset découpé")
    parser.add_argument("--confidences", type=threshold, nargs="+",
                        default=[0.25, 0.30, 0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.70])
    parser.add_argument("--overlaps", type=threshold, nargs="+",
                        default=[0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40, 0.45, 0.50, 0.60, 0.70, 0.80, 0.90])
    args = parser.parse_args()

    for path in (args.model, args.data):
        if not path.exists():
            sys.exit(f"Introuvable : {path} (dataset : voir iot/annotation/README.md)")
    folder = dossier_images(args.data, "validation")   # la partie n'est pas une option : jamais le test
    if folder.resolve() == dossier_images(args.data, "test").resolve():
        sys.exit(f"{args.data} : « {CLES['validation']} » et « {CLES['test']} » sont le même dossier")
    images = sorted(f for f in folder.iterdir() if f.suffix.lower() in {".jpg", ".jpeg", ".png"})
    if not images:
        sys.exit(f"Aucune image dans {folder}")

    from ultralytics import YOLO

    model = YOLO(str(args.model))
    truth, predictions = {}, {}
    for image in images:
        result = model.predict(str(image), conf=min(args.confidences), imgsz=640, device="cpu", verbose=False)[0]
        height, width = result.orig_shape
        truth[image] = verites(image, width, height)
        predictions[image] = detections_from_yolo(result)

    print(f"Modèle {args.model.name}, partie « validation » uniquement")
    confidence = tune_confidence(truth, predictions, sorted(set(args.confidences)))
    overlap = None
    try:
        overlap = tune_overlap(replay_lot3(images), predictions, sorted(set(args.overlaps)), confidence)
    except ValueError as error:
        print(f"\n2. Recouvrement : non mesuré ({error})")

    print("\nRecommandation (règle de choix : voir l'en-tête du script)")
    print(f"  confidence_threshold = {confidence:.2f}")
    print(f"  overlap_threshold    = {'inchangé' if overlap is None else f'{overlap:.2f}'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
