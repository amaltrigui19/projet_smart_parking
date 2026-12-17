"""
Normalisation des photos de la maquette prises au téléphone.

Le téléphone enregistre la rotation réelle dans l'EXIF plutôt que dans les pixels :
selon l'appli qui lit le fichier, l'image apparaît droite ou tournée. Ce script
applique la rotation EXIF une fois pour toutes (pixels droits, EXIF supprimé),
réduit la taille si l'image est très grande, et renomme en maquette_0001.jpg,
maquette_0002.jpg... dans l'ordre des noms d'origine (donc de prise de vue).

Utilisation (depuis la racine du dépôt) :
    python iot/annotation/normaliser_photos_maquette.py --entree "C:\\Users\\eya_k\\Desktop\\smarparking" --sortie iot/dataset/maquette/brut
"""

import argparse
from pathlib import Path

from PIL import Image, ImageOps

EXTENSIONS = {".jpg", ".jpeg", ".png"}
COTE_MAX = 1280


def main():
    parser = argparse.ArgumentParser(description="Corrige la rotation EXIF et redimensionne les photos de la maquette")
    parser.add_argument("--entree", required=True, help="dossier des photos brutes (téléphone)")
    parser.add_argument("--sortie", required=True, help="dossier de sortie")
    parser.add_argument("--prefixe", default="maquette_", help="préfixe des fichiers de sortie")
    args = parser.parse_args()

    dossier_entree = Path(args.entree)
    dossier_sortie = Path(args.sortie)
    dossier_sortie.mkdir(parents=True, exist_ok=True)

    fichiers = sorted(p for p in dossier_entree.iterdir() if p.suffix.lower() in EXTENSIONS)
    if not fichiers:
        print(f"Aucune photo trouvée dans {dossier_entree}")
        return

    for i, chemin in enumerate(fichiers, start=1):
        image = Image.open(chemin)
        image = ImageOps.exif_transpose(image)  # applique la rotation EXIF aux pixels
        image = image.convert("RGB")

        cote_actuel = max(image.size)
        if cote_actuel > COTE_MAX:
            echelle = COTE_MAX / cote_actuel
            nouvelle_taille = (round(image.width * echelle), round(image.height * echelle))
            image = image.resize(nouvelle_taille, Image.LANCZOS)

        nom_sortie = f"{args.prefixe}{i:04d}.jpg"
        image.save(dossier_sortie / nom_sortie, "JPEG", quality=92)

    print(f"{len(fichiers)} photos normalisées -> {dossier_sortie}")


if __name__ == "__main__":
    main()
