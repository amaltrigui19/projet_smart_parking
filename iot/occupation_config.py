"""
Sprint 5 — Réglages du calcul de l'occupation, lus dans un seul fichier : occupation_config.json.

    confidence_threshold   confiance minimale d'une détection YOLO (0 à 1)
    overlap_threshold      recouvrement boîte / place à partir duquel la place est occupée (0 à 1)
    consecutive_frames     images identiques de suite pour valider un changement (entier >= 1)
    model                  modèle YOLO à charger, relatif à iot/ : un .pt, un dossier NCNN
                           (…_ncnn_model, recommandé sur le Pi) ou un .tflite (sprint 7)

Fichier absent ou réglage absent : valeur par défaut. Les deux seuils par défaut sont ceux
d'occupation.py (importés, pas recopiés). Une valeur invalide ou un nom inconnu (faute de frappe)
provoque une erreur, pour ne pas tourner avec un mauvais réglage sans le savoir.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, fields
from pathlib import Path

from occupation import DEFAULT_CONFIDENCE_THRESHOLD, DEFAULT_OVERLAP_THRESHOLD

IOT_DIR = Path(__file__).resolve().parent
CONFIG_PATH = IOT_DIR / "occupation_config.json"
DEFAULT_CONSECUTIVE_FRAMES = 3
DEFAULT_MODEL = "models/yolo_v2.pt"


@dataclass(frozen=True)
class OccupationConfig:
    confidence_threshold: float = DEFAULT_CONFIDENCE_THRESHOLD
    overlap_threshold: float = DEFAULT_OVERLAP_THRESHOLD
    consecutive_frames: int = DEFAULT_CONSECUTIVE_FRAMES
    model: str = DEFAULT_MODEL

    def __post_init__(self):
        for name in ("confidence_threshold", "overlap_threshold"):
            value = getattr(self, name)
            # bool est un int en Python : true ne doit pas passer pour 1
            if isinstance(value, bool) or not isinstance(value, (int, float)) or not 0 <= value <= 1:
                raise ValueError(f"{name} doit être un nombre entre 0 et 1, reçu {value!r}")
        frames = self.consecutive_frames
        if isinstance(frames, bool) or not isinstance(frames, int) or frames < 1:
            raise ValueError(f"consecutive_frames doit être un entier >= 1, reçu {frames!r}")
        if not isinstance(self.model, str) or not self.model.strip():
            raise ValueError(f"model doit être un chemin non vide, reçu {self.model!r}")

    def model_path(self, base: str | Path = IOT_DIR) -> Path:
        """Chemin du modèle : tel quel s'il est absolu, sinon relatif à iot/ (pas au dossier courant)."""
        path = Path(self.model)
        return path if path.is_absolute() else Path(base) / path


def load_config(path: str | Path = CONFIG_PATH) -> OccupationConfig:
    """Lit les réglages ; ValueError si le fichier est mal formé."""
    path = Path(path)
    if not path.exists():
        return OccupationConfig()
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError(f"{path.name} doit contenir un objet JSON")
    unknown = sorted(set(data) - {field.name for field in fields(OccupationConfig)})
    if unknown:
        raise ValueError(f"{path.name} : réglage inconnu {', '.join(unknown)}")
    return OccupationConfig(**data)
