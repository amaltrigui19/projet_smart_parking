"""
Sprint 5 — Plan des places (polygones en pixels) de chaque image de validation dont on connaît la maquette.

tune_thresholds.py en a besoin pour régler le seuil de recouvrement. Deux sources dans la validation v2 :

- photos réelles `maquette_` (lot 3 d'Eya) : la caméra bouge d'une photo à l'autre (zoom, décalage, et
  six photos tournées de 90°, dont trois en biais). Un seul places.json ne convient donc à aucune série.
  Chaque photo est recalée sur le fond imprimé (iot/impression/generer_fond.py, plan 45 × 30 cm du
  contrat §4.1) : points SIFT du fond rendu et de la photo, homographie par RANSAC, puis projection des
  places et de la zone interdite. L'erreur médiane de reprojection est notée par photo ; au-delà de
  ERREUR_MAX_PX la photo est refusée.
- images synthétiques `synth_s0_` (lot 2) : produites avec la graine 0 par le générateur du commit
  b4cc3d0 (maquette 60 × 40 cm), dont la vérité terrain scenes.jsonl n'a pas été gardée. On rejoue ce
  générateur dans un dossier temporaire (découpe des voitures du lot 1, puis 300 images) et on reprend son
  homographie cm -> pixels. Les boîtes rejouées doivent être celles des labels, sinon l'image est refusée.

Sortie (non commitée, comme le reste du dataset) : iot/dataset/places_validation.json, un objet
{nom d'image: plan au format places.json (contrat §5.2) + "source" et "erreur_mediane_px"}.
Avec --apercu DOSSIER : une image de contrôle par photo, polygones dessinés, à regarder avant usage.

Utilisation (depuis la racine du dépôt, dataset en place) :
    python iot/annotation/plans_validation.py
    python iot/annotation/plans_validation.py --apercu iot/dataset/apercu_plans
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import subprocess
import sys
import tempfile
from pathlib import Path

import cv2
import numpy as np

ANNOTATION = Path(__file__).resolve().parent
IOT = ANNOTATION.parent
DATASET = IOT / "dataset"

LOT2_COMMIT = "b4cc3d0"   # première version commitée de generer_lot2.py, celle qui a produit le lot 2
LOT2_FICHIERS = ("generer_lot2.py", "vues_toycar.csv", "exclusions_decoupes.txt")
LOT2_GRAINE, LOT2_IMAGES = 0, 300
TOLERANCE_LABEL = 0.004    # écart toléré sur une coordonnée YOLO normalisée (arrondis de version)
PX_PAR_CM = 20             # résolution du fond rendu pour le recalage
ERREUR_MAX_PX = 3.0


def carre(rect):
    x, y, w, h = rect
    return np.float32([[x, y], [x + w, y], [x + w, y + h], [x, y + h]])


def projeter(h_cm, rect) -> list[list[float]]:
    pts = cv2.perspectiveTransform(carre(rect)[None], np.asarray(h_cm, float))[0]
    return [[round(float(x), 1), round(float(y), 1)] for x, y in pts]


def plan(h_cm, taille, places, zones, source, erreur=None) -> dict:
    data = {
        "parking": "P1",
        "resolution": [int(taille[0]), int(taille[1])],
        "spots": [{"id": pid, "polygon": projeter(h_cm, rect)} for pid, rect in places.items()],
        "forbidden_zones": [{"id": zid, "polygon": projeter(h_cm, rect)} for zid, rect in zones.items()],
        "source": source,
    }
    if erreur is not None:
        data["erreur_mediane_px"] = round(erreur, 2)
    return data


# --- Photos réelles : recalage sur le fond imprimé ------------------------------------------------


def charger_fond():
    spec = importlib.util.spec_from_file_location("generer_fond", IOT / "impression" / "generer_fond.py")
    fond = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(fond)
    return fond


def rendre_fond(fond, dossier: Path):
    """Image du fond imprimé à PX_PAR_CM, et la matrice cm -> pixels de cette image."""
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    largeur, hauteur = fond.X1 - fond.X0, fond.Y1 - fond.Y0
    fig = plt.figure(figsize=(largeur * fond.CM_EN_POUCES, hauteur * fond.CM_EN_POUCES))
    ax = fond.nouvel_axe(fig, [0, 0, 1, 1], (fond.X0, fond.X1), (fond.Y1, fond.Y0))
    fond.dessiner(ax, fond.texture())
    chemin = dossier / "fond.png"
    fig.savefig(chemin, dpi=PX_PAR_CM * 2.54)
    plt.close(fig)
    image = cv2.imread(str(chemin), cv2.IMREAD_GRAYSCALE)
    cm_vers_px = np.array([[PX_PAR_CM, 0, -fond.X0 * PX_PAR_CM], [0, PX_PAR_CM, -fond.Y0 * PX_PAR_CM], [0, 0, 1]])
    return image, cm_vers_px


def plans_maquette(images: list[Path]) -> dict:
    if not images:
        return {}
    fond = charger_fond()
    with tempfile.TemporaryDirectory() as tmp:
        modele, cm_vers_px = rendre_fond(fond, Path(tmp))
    sift = cv2.SIFT_create(6000)
    kp_m, des_m = sift.detectAndCompute(modele, None)
    plans = {}
    for chemin in images:
        photo = cv2.imread(str(chemin))
        kp, des = sift.detectAndCompute(cv2.cvtColor(photo, cv2.COLOR_BGR2GRAY), None)
        paires = [m for m, n in cv2.BFMatcher().knnMatch(des_m, des, k=2) if m.distance < 0.75 * n.distance]
        if len(paires) < 20:
            print(f"  refusée {chemin.name} : {len(paires)} points communs avec le fond")
            continue
        src = np.float32([kp_m[m.queryIdx].pt for m in paires])
        dst = np.float32([kp[m.trainIdx].pt for m in paires])
        h, retenus = cv2.findHomography(src, dst, cv2.RANSAC, 4.0)
        retenus = retenus.ravel() == 1
        erreur = float(np.median(np.linalg.norm(
            cv2.perspectiveTransform(src[retenus][None], h)[0] - dst[retenus], axis=1)))
        if erreur > ERREUR_MAX_PX:
            print(f"  refusée {chemin.name} : erreur médiane {erreur:.1f} px")
            continue
        h_cm = h @ cm_vers_px
        plans[chemin.name] = plan(h_cm / h_cm[2, 2], (photo.shape[1], photo.shape[0]), fond.PLACES,
                                  {"allee1": fond.ZONE_INTERDITE}, "recalage SIFT sur le fond imprimé", erreur)
        print(f"  {chemin.name} : {int(retenus.sum())} points retenus, erreur médiane {erreur:.2f} px")
    return plans


# --- Images synthétiques du lot 2 : rejeu du générateur -------------------------------------------


def lignes_yolo(fichier: Path) -> list[list[float]]:
    return sorted([float(v) for v in ligne.split()[1:]]
                  for ligne in fichier.read_text(encoding="utf-8").splitlines() if ligne.strip())


def memes_labels(a: Path, b: Path) -> bool:
    la, lb = lignes_yolo(a), lignes_yolo(b)
    return len(la) == len(lb) and all(abs(x - y) <= TOLERANCE_LABEL for u, v in zip(la, lb) for x, y in zip(u, v))


def plans_lot2(images: list[Path]) -> dict:
    if not images:
        return {}
    with tempfile.TemporaryDirectory() as tmp:
        racine = Path(tmp)
        annotation = racine / "iot" / "annotation"
        annotation.mkdir(parents=True)
        for nom in LOT2_FICHIERS:
            source = subprocess.run(["git", "show", f"{LOT2_COMMIT}:iot/annotation/{nom}"], cwd=IOT,
                                    capture_output=True)
            if source.returncode != 0:
                print(f"  lot 2 non rejoué : {LOT2_COMMIT}:iot/annotation/{nom} introuvable (clone partiel ?)")
                return {}
            (annotation / nom).write_bytes(source.stdout)
        script, sortie = annotation / "generer_lot2.py", racine / "lot2"
        for commande in (["decouper", "--lot", str(DATASET / "lot1"), "--sortie", str(racine / "voitures")],
                         ["generer", "--nombre", str(LOT2_IMAGES), "--graine", str(LOT2_GRAINE),
                          "--decoupes", str(racine / "voitures"), "--sortie", str(sortie)]):
            print(f"  generer_lot2.py ({LOT2_COMMIT}) {commande[0]}…", flush=True)
            fini = subprocess.run([sys.executable, str(script), *commande], capture_output=True, text=True)
            if fini.returncode != 0:
                print(f"  lot 2 non rejoué : {fini.stderr.strip()[-300:]}")
                return {}
        spec = importlib.util.spec_from_file_location("generer_lot2_b4cc3d0", script)
        generateur = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(generateur)
        places = {pid: rect for pid, (rect, _, _) in generateur.PLACES.items()}
        scenes = {}
        for ligne in (sortie / "scenes.jsonl").read_text(encoding="utf-8").splitlines():
            scene = json.loads(ligne)
            scenes[scene["image"]] = scene["homographie_cm_vers_px"]
        plans = {}
        for chemin in images:
            nom = chemin.name.removeprefix("synth_")
            label = chemin.parent.parent / "labels" / f"{chemin.stem}.txt"
            if nom not in scenes or not memes_labels(label, sortie / "labels" / f"{Path(nom).stem}.txt"):
                print(f"  refusée {chemin.name} : les boîtes rejouées ne sont pas celles des labels")
                continue
            plans[chemin.name] = plan(scenes[nom], generateur.IMAGE, places, generateur.ZONES_INTERDITES,
                                      f"rejeu de generer_lot2.py ({LOT2_COMMIT}, graine {LOT2_GRAINE})")
        print(f"  lot 2 : {len(plans)}/{len(images)} images retrouvées à l'identique")
        return plans


# --- Contrôle visuel --------------------------------------------------------------------------------


def apercu(chemin: Path, donnees: dict, sortie: Path):
    image = cv2.imread(str(chemin))
    hauteur, largeur = image.shape[:2]
    epaisseur = max(1, round(largeur / 400))
    for spot in donnees["spots"]:
        pts = np.int32(spot["polygon"])
        cv2.polylines(image, [pts], True, (255, 0, 255), epaisseur)
        cv2.putText(image, spot["id"], tuple(pts.mean(0).astype(int)), cv2.FONT_HERSHEY_SIMPLEX,
                    largeur / 1000, (255, 0, 255), epaisseur)
    for zone in donnees["forbidden_zones"]:
        cv2.polylines(image, [np.int32(zone["polygon"])], True, (0, 0, 255), epaisseur)
    for cx, cy, w, h in lignes_yolo(chemin.parent.parent / "labels" / f"{chemin.stem}.txt"):
        cv2.rectangle(image, (int((cx - w / 2) * largeur), int((cy - h / 2) * hauteur)),
                      (int((cx + w / 2) * largeur), int((cy + h / 2) * hauteur)), (0, 255, 0), epaisseur)
    cv2.imwrite(str(sortie / f"{chemin.stem}.jpg"), image)


def main() -> int:
    parser = argparse.ArgumentParser(description="Plans des places des images de validation (sprint 5)")
    parser.add_argument("--validation", type=Path, default=DATASET / "validation")
    parser.add_argument("--sortie", type=Path, default=DATASET / "places_validation.json")
    parser.add_argument("--apercu", type=Path, help="dossier des images de contrôle (polygones dessinés)")
    args = parser.parse_args()

    images = sorted((args.validation / "images").glob("*.jpg"))
    if not images:
        sys.exit(f"Aucune image dans {args.validation / 'images'}")
    print("Photos réelles maquette_ (recalage sur le fond imprimé)")
    plans = plans_maquette([i for i in images if i.name.startswith("maquette_")])
    print("Images synthétiques synth_s0_ (rejeu du lot 2)")
    plans |= plans_lot2([i for i in images if i.name.startswith("synth_s0_")])

    args.sortie.write_text(json.dumps(plans, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"{len(plans)} plans -> {args.sortie}")
    if args.apercu:
        args.apercu.mkdir(parents=True, exist_ok=True)
        for nom, donnees in plans.items():
            apercu(args.validation / "images" / nom, donnees, args.apercu)
        print(f"Images de contrôle -> {args.apercu}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
