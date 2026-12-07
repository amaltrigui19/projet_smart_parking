"""
Sprint 5 — Lissage temporel de l'occupation.

    YOLO -> occupation.py (état brut d'UNE image) -> smoothing.py (changements validés) -> MQTT

Une main devant la caméra ou une détection manquée fait clignoter l'état brut. Un changement n'est
donc validé qu'après N images identiques de suite (N = 3 par défaut, occupation_config.json).

Règles :
  - seuls les changements validés sont renvoyés, au format du contrat MQTT (docs/contrats.md §5.1) :
    {"spot": "A3", "state": "occupied", "since": "2026-12-02T10:02:11Z"} ;
  - `since` est l'heure de la PREMIÈRE des N images : le moment où la voiture est arrivée ou partie ;
  - le premier état d'une place demande aussi N images ;
  - une place absente d'une image : son compteur repart de zéro. Son dernier état validé est gardé,
    donc son retour dans le même état n'est pas annoncé comme un changement.

Utilisation :
    config = load_config()
    smoother = OccupancySmoother(config.consecutive_frames)
    for detections in camera:
        for change in process_frame(smoother, detections, layout, config):
            publish(change)
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Iterable

from occupation import Detection, Layout, SpotState, compute_spot_states
from occupation_config import DEFAULT_CONSECUTIVE_FRAMES, OccupationConfig


def format_timestamp(moment: datetime) -> str:
    """Date ISO 8601 en UTC, à la seconde, comme dans le contrat : 2026-12-02T10:02:11Z."""
    if moment.tzinfo is None:
        raise ValueError("la date doit avoir un fuseau horaire (datetime.now(timezone.utc))")
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


@dataclass
class _Streak:
    """Série en cours : le même état brut vu `count` images de suite depuis `since`."""

    state: str
    since: datetime
    count: int = 0


class OccupancySmoother:
    """Garde l'historique de chaque place, indépendamment des autres."""

    def __init__(self, consecutive_frames: int = DEFAULT_CONSECUTIVE_FRAMES):
        # Même contrôle que pour le fichier de réglages
        self.consecutive_frames = OccupationConfig(consecutive_frames=consecutive_frames).consecutive_frames
        self._streaks: dict[str, _Streak] = {}
        self._validated: dict[str, str] = {}

    @property
    def validated_states(self) -> dict[str, str]:
        """Dernier état validé de chaque place (copie)."""
        return dict(self._validated)

    def update(self, states: Iterable[SpotState], timestamp: datetime | None = None) -> list[dict]:
        """Ajoute une image et renvoie les changements qu'elle valide (souvent aucun)."""
        now = timestamp or datetime.now(timezone.utc)
        format_timestamp(now)   # refuse tout de suite une date sans fuseau

        streaks: dict[str, _Streak] = {}   # les places absentes de l'image n'y sont pas : remises à zéro
        changes: list[dict] = []
        for spot in states:
            streak = self._streaks.get(spot.spot_id)
            if streak is None or streak.state != spot.state:
                streak = _Streak(spot.state, now)
            streak.count += 1
            streaks[spot.spot_id] = streak

            if streak.count >= self.consecutive_frames and self._validated.get(spot.spot_id) != spot.state:
                self._validated[spot.spot_id] = spot.state
                changes.append(
                    {"spot": spot.spot_id, "state": spot.state, "since": format_timestamp(streak.since)}
                )
        self._streaks = streaks
        return changes


def process_frame(
    smoother: OccupancySmoother,
    detections: list[Detection],
    layout: Layout,
    config: OccupationConfig,
    timestamp: datetime | None = None,
) -> list[dict]:
    """Une image complète : détections -> état brut (occupation.py) -> changements validés."""
    states = compute_spot_states(
        detections,
        layout,
        confidence_threshold=config.confidence_threshold,
        overlap_threshold=config.overlap_threshold,
    )
    return smoother.update(states, timestamp)
