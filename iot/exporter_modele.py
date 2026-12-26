"""
Sprint 7 — Exporter le modèle YOLO pour le Raspberry Pi (NCNN, ou TFLite en option), puis vérifier
que le modèle exporté détecte comme le .pt.

Formats :
    ncnn     format recommandé par Ultralytics pour le Raspberry Pi (processeur ARM, sans GPU) :
             un dossier <nom>_ncnn_model/ (model.ncnn.param, model.ncnn.bin, metadata.yaml)
    tflite   TensorFlow Lite, en option : un fichier <nom>_float32.tflite (float16 avec --half,
             int8 avec --int8)

Options de précision :
    --half   poids en float16 (NCNN et TFLite) : fichier deux fois plus petit
    --int8   TFLite seulement, quantification entière. Elle a besoin d'images de calibration : on prend
             celles de l'ENTRAÎNEMENT, jamais celles de la validation (qui sert à vérifier le résultat).

Les exports vont dans iot/exports/ (ignoré par Git : fichiers générés, régénérables avec ce script).
Le .pt est copié là le temps de l'export : rien n'est écrit dans iot/models/.

Vérification (--verifier) : sur la partie VALIDATION uniquement, précision, rappel et F1 au seuil de
confiance d'occupation_config.json (IoU >= 0,5, fonctions d'entrainement/evaluer_modele.py), et temps
médian d'une prédiction par image sur ce processeur, pour le .pt et chaque modèle exporté.

Utilisation (depuis la racine du dépôt) :
    python iot/exporter_modele.py                       # NCNN, imgsz 640 -> iot/exports/yolo_v2_ncnn_model/
    python iot/exporter_modele.py --half                # NCNN float16 -> iot/exports/yolo_v2_fp16_ncnn_model/
    python iot/exporter_modele.py --format tflite       # -> iot/exports/yolo_v2_float32.tflite
    python iot/exporter_modele.py --verifier            # tableau .pt / exports présents (dataset en place)
    python iot/exporter_modele.py --verifier --modeles iot/models/yolo_v2.pt iot/exports/yolo_v2_ncnn_model

Les paquets d'export (ncnn, pnnx, onnx ; onnx2tf et tensorflow pour TFLite) sont installés à la demande
par Ultralytics au premier export : ils ne sont utiles que sur le PC qui exporte, pas sur le Pi.
"""

from __future__ import annotations

import argparse
import contextlib
import shutil
import statistics
import sys
import tempfile
import time
from pathlib import Path

IOT = Path(__file__).resolve().parent
MODELE_PAR_DEFAUT = IOT / "models" / "yolo_v2.pt"
EXPORTS = IOT / "exports"
FORMATS = ("ncnn", "tflite")
IMGSZ_PAR_DEFAUT = 640
CHAUFFE = 3   # premières prédictions non chronométrées (chargement, allocation de la mémoire)


def nom_export(modele: Path, fmt: str, half: bool = False, int8: bool = False) -> str:
    """Nom du dossier (NCNN) ou du fichier (TFLite) produit pour ce modèle et ces options."""
    stem = Path(modele).stem
    if fmt == "ncnn":
        # Ultralytics reconnaît un modèle NCNN au suffixe _ncnn_model du dossier
        return f"{stem}_fp16_ncnn_model" if half else f"{stem}_ncnn_model"
    if fmt == "tflite":
        return f"{stem}_{'int8' if int8 else 'float16' if half else 'float32'}.tflite"
    raise ValueError(f"format inconnu : {fmt} (attendu : {', '.join(FORMATS)})")


def verifier_options(fmt: str, half: bool, int8: bool, imgsz: int) -> None:
    """ValueError si la combinaison d'options n'a pas de sens."""
    if fmt not in FORMATS:
        raise ValueError(f"format inconnu : {fmt} (attendu : {', '.join(FORMATS)})")
    if half and int8:
        raise ValueError("--half et --int8 s'excluent : choisir l'un des deux")
    if int8 and fmt != "tflite":
        raise ValueError("--int8 n'est proposé que pour TFLite (NCNN : --half)")
    if imgsz < 32 or imgsz % 32:
        raise ValueError(f"--imgsz doit être un multiple de 32 (reçu {imgsz})")


def data_calibration(data_yaml: Path, dossier: Path) -> Path:
    """
    Copie de data.yaml dont la partie « val » pointe sur les images d'ENTRAÎNEMENT : Ultralytics calibre
    la quantification int8 sur la partie « val », et la vraie validation doit rester intacte.
    """
    import yaml

    d = yaml.safe_load(Path(data_yaml).read_text(encoding="utf-8"))
    racine = Path(d.get("path") or Path(data_yaml).parent)
    if not racine.is_absolute():
        racine = Path(data_yaml).parent / racine
    d["path"] = str(racine.resolve())
    d["val"] = d["train"]
    d.pop("test", None)
    sortie = Path(dossier) / "data_calibration.yaml"
    sortie.write_text(yaml.safe_dump(d, allow_unicode=True), encoding="utf-8")
    return sortie


def exporter(modele: Path, fmt: str, imgsz: int, half: bool, int8: bool, sortie: Path,
             data_yaml: Path | None = None) -> Path:
    """Exporte `modele` et renvoie le chemin du dossier ou du fichier produit dans `sortie`."""
    verifier_options(fmt, half, int8, imgsz)
    modele = Path(modele)
    if not modele.exists():
        raise FileNotFoundError(f"modèle introuvable : {modele}")
    from ultralytics import YOLO   # lourd : seulement une fois les options vérifiées
    sortie = Path(sortie)
    sortie.mkdir(parents=True, exist_ok=True)
    final = sortie / nom_export(modele, fmt, half, int8)

    with tempfile.TemporaryDirectory(dir=sortie) as tmp:
        copie = Path(tmp) / modele.name   # Ultralytics écrit à côté du .pt : pas dans iot/models/
        shutil.copy2(modele, copie)
        options = {"format": fmt, "imgsz": imgsz, "half": half, "device": "cpu"}
        if int8:
            options |= {"int8": True, "data": str(data_calibration(data_yaml, Path(tmp)))}
        # onnx2tf (TFLite) écrit aussi des fichiers dans le dossier courant : on travaille dans tmp
        with contextlib.chdir(tmp):
            produit = Path(tmp) / YOLO(str(copie)).export(**options)
        if fmt == "tflite" and produit.is_dir():
            produit = next(produit.glob("*.tflite"))
        if final.exists():
            shutil.rmtree(final) if final.is_dir() else final.unlink()
        shutil.move(str(produit), str(final))
    return final


def taille_mo(chemin: Path) -> float:
    chemin = Path(chemin)
    fichiers = [chemin] if chemin.is_file() else [f for f in chemin.rglob("*") if f.is_file()]
    return sum(f.stat().st_size for f in fichiers) / 1e6


def modeles_a_comparer(modele: Path, sortie: Path) -> list[Path]:
    """Le .pt, puis les exports de ce modèle présents dans `sortie` (dossiers NCNN, fichiers TFLite)."""
    stem = Path(modele).stem
    exports = sorted(p for p in Path(sortie).glob(f"{stem}_*")
                     if (p.is_dir() and p.name.endswith("_ncnn_model")) or p.suffix == ".tflite")
    return [Path(modele), *exports]


def mesurer(modele: Path, images: list[Path], seuil: float, imgsz: int) -> dict:
    """Justes, fausses, manquées au seuil, et temps de prédiction par image (secondes)."""
    from ultralytics import YOLO

    sys.path.insert(0, str(IOT / "entrainement"))
    from evaluer_modele import compter, verites

    yolo = YOLO(str(modele), task="detect")
    for image in images[:CHAUFFE]:
        yolo.predict(str(image), conf=seuil, imgsz=imgsz, device="cpu", verbose=False)
    tp = fp = fn = 0
    temps = []
    for image in images:
        debut = time.perf_counter()
        res = yolo.predict(str(image), conf=seuil, imgsz=imgsz, device="cpu", verbose=False)[0]
        temps.append(time.perf_counter() - debut)
        h, w = res.orig_shape
        preds = [(*b, c) for b, c in zip(res.boxes.xyxy.tolist(), res.boxes.conf.tolist())]
        a, b, c = compter(preds, verites(image, w, h), seuil)
        tp, fp, fn = tp + a, fp + b, fn + c
    precision = tp / (tp + fp) if tp + fp else 0.0
    rappel = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * rappel / (precision + rappel) if precision + rappel else 0.0
    return {"justes": tp, "fausses": fp, "manquees": fn, "precision": precision, "rappel": rappel, "f1": f1,
            "temps_median": statistics.median(temps), "temps_max": max(temps)}


def verifier(modeles: list[Path], data_yaml: Path, seuil: float, imgsz: int) -> list[tuple[Path, dict]]:
    sys.path.insert(0, str(IOT / "entrainement"))
    from evaluer_modele import CLES, dossier_images

    dossier = dossier_images(data_yaml, "validation")   # jamais le test
    if dossier.resolve() == dossier_images(data_yaml, "test").resolve():
        raise ValueError(f"{data_yaml} : « {CLES['validation']} » et « {CLES['test']} » sont le même dossier")
    images = sorted(f for f in dossier.iterdir() if f.suffix.lower() in {".jpg", ".jpeg", ".png"})
    if not images:
        raise ValueError(f"aucune image dans {dossier}")
    print(f"Validation : {len(images)} images, seuil {seuil:.2f}, imgsz {imgsz}, CPU")
    print(f"{'modèle':<32}{'Mo':>6}{'justes':>8}{'fausses':>9}{'manquées':>10}{'précision':>11}{'rappel':>8}"
          f"{'F1':>8}{'ms/image':>10}")
    resultats = []
    for modele in modeles:
        r = mesurer(modele, images, seuil, imgsz)
        resultats.append((modele, r))
        print(f"{modele.name:<32}{taille_mo(modele):6.1f}{r['justes']:8d}{r['fausses']:9d}{r['manquees']:10d}"
              f"{r['precision']:11.3f}{r['rappel']:8.3f}{r['f1']:8.4f}{1000 * r['temps_median']:10.0f}")
    return resultats


def construire_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Exporter le modèle YOLO pour le Raspberry Pi (NCNN, TFLite)")
    p.add_argument("--model", type=Path, default=MODELE_PAR_DEFAUT, help="poids .pt à exporter")
    p.add_argument("--format", choices=FORMATS, default="ncnn", help="ncnn (recommandé pour le Pi) ou tflite")
    p.add_argument("--imgsz", type=int, default=IMGSZ_PAR_DEFAUT, help="taille d'entrée, multiple de 32")
    precision = p.add_mutually_exclusive_group()
    precision.add_argument("--half", action="store_true", help="poids en float16")
    precision.add_argument("--int8", action="store_true", help="TFLite : quantification int8 (calibrée sur l'entraînement)")
    p.add_argument("--sortie", type=Path, default=EXPORTS, help="dossier des exports (ignoré par Git)")
    p.add_argument("--data", type=Path, default=IOT / "dataset" / "data.yaml",
                   help="data.yaml du dataset découpé (--int8 et --verifier)")
    p.add_argument("--verifier", action="store_true",
                   help="ne pas exporter : comparer le .pt et les exports sur la validation")
    p.add_argument("--modeles", type=Path, nargs="+",
                   help="avec --verifier : modèles à comparer (défaut : le .pt et ses exports présents)")
    return p


def main(argv=None) -> int:
    args = construire_parser().parse_args(argv)
    try:
        if args.verifier:
            from occupation_config import load_config

            modeles = args.modeles or modeles_a_comparer(args.model, args.sortie)
            for m in modeles:
                if not m.exists():
                    raise FileNotFoundError(f"modèle introuvable : {m}")
            verifier(modeles, args.data, load_config().confidence_threshold, args.imgsz)
            return 0
        verifier_options(args.format, args.half, args.int8, args.imgsz)
        if args.int8 and not args.data.exists():
            raise FileNotFoundError(f"--int8 a besoin du dataset : {args.data} introuvable")
        produit = exporter(args.model, args.format, args.imgsz, args.half, args.int8, args.sortie, args.data)
    except (ValueError, FileNotFoundError) as erreur:
        print(f"Erreur : {erreur}", file=sys.stderr)
        return 2
    print(f"Export {args.format} : {produit} ({taille_mo(produit):.1f} Mo)")
    print(f"Vérifier : python iot/exporter_modele.py --verifier --modeles {args.model} {produit}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
