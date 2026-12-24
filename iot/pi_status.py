"""
Sprint 6 (partie 2) — Statut du Raspberry Pi publié régulièrement.

Contrat ([`docs/contrats.md`](../docs/contrats.md) §5.1) :

    parking/P1/pi/status   {"online":true,"fps":0.8,"cpu_temp":61}   toutes les 60 s (retain, QoS 1)

À quoi ça sert : l'exploitant voit si le Pi analyse toujours des images (`fps`) et s'il ne
chauffe pas (`cpu_temp` ; au-delà de 80 °C, le Pi 4 réduit sa fréquence et l'analyse ralentit).
`{"online": false}` reste la dernière volonté (LWT) posée par `mqtt_client.py` (partie 1).

Deux briques indépendantes du MQTT, donc faciles à tester :
  - `FrameRateMeter` : fréquence d'analyse mesurée sur les dernières images ;
  - `StatusReporter` : fil d'exécution qui appelle une fonction de publication toutes les N secondes.
"""

from __future__ import annotations

import logging
import threading
import time
from collections import deque
from typing import Callable

log = logging.getLogger("mqtt_client.status")

DEFAULT_INTERVAL_SECONDS = 60
FRAME_WINDOW = 30                       # images gardées pour calculer la fréquence
THERMAL_FILE = "/sys/class/thermal/thermal_zone0/temp"   # millidegrés Celsius (Raspberry Pi OS)


def read_cpu_temp(path: str = THERMAL_FILE) -> float | None:
    """Température du processeur en °C, ou None sur une machine sans ce fichier (PC de dev)."""
    try:
        with open(path) as thermal:
            return round(int(thermal.read().strip()) / 1000, 1)
    except (OSError, ValueError):
        return None


class FrameRateMeter:
    """Fréquence d'analyse : nombre d'images par seconde sur les dernières `window` images.

    `clock` ne sert qu'aux tests (horloge simulée au lieu de time.monotonic).
    """

    def __init__(self, window: int = FRAME_WINDOW, clock: Callable[[], float] = time.monotonic):
        self._times: deque[float] = deque(maxlen=max(2, window))
        self._clock = clock
        self._lock = threading.Lock()

    def record(self) -> None:
        """À appeler après chaque image analysée."""
        with self._lock:
            self._times.append(self._clock())

    @property
    def fps(self) -> float | None:
        """Images par seconde, ou None tant qu'il n'y a pas deux images."""
        with self._lock:
            if len(self._times) < 2:
                return None
            elapsed = self._times[-1] - self._times[0]
        if elapsed <= 0:
            return None
        return round((len(self._times) - 1) / elapsed, 2)

    def reset(self) -> None:
        with self._lock:
            self._times.clear()


def build_status(fps: float | None = None, cpu_temp: float | None = None) -> dict:
    """Message du contrat §5.1. Les mesures indisponibles sont omises, jamais mises à zéro."""
    status: dict = {"online": True}
    if fps is not None:
        status["fps"] = fps
    if cpu_temp is not None:
        status["cpu_temp"] = cpu_temp
    return status


class StatusReporter:
    """Publie le statut toutes les `interval` secondes, dans un fil d'exécution de fond.

    `publish` est fourni par SpotPublisher ; une exception de sa part est enregistrée dans le
    journal mais n'arrête pas le fil (le Pi doit continuer d'analyser, même broker éteint).
    """

    def __init__(
        self,
        publish: Callable[[dict], None],
        meter: FrameRateMeter | None = None,
        interval: float = DEFAULT_INTERVAL_SECONDS,
        temp_reader: Callable[[], float | None] = read_cpu_temp,
    ):
        if interval <= 0:
            raise ValueError(f"interval doit être positif : {interval}")
        self.publish = publish
        self.meter = meter or FrameRateMeter()
        self.interval = interval
        self.temp_reader = temp_reader
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def current_status(self) -> dict:
        return build_status(fps=self.meter.fps, cpu_temp=self.temp_reader())

    def publish_now(self) -> dict:
        """Publie une fois tout de suite ; renvoie le message envoyé (utile pour les tests)."""
        status = self.current_status()
        try:
            self.publish(status)
        except Exception:                                  # noqa: BLE001 - le fil ne doit pas mourir
            log.exception("publication du statut du Pi impossible")
        return status

    def start(self) -> None:
        if self._thread is not None:
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="pi-status", daemon=True)
        self._thread.start()

    def stop(self, timeout: float = 5) -> None:
        self._stop.set()                                   # réveille l'attente tout de suite
        if self._thread is not None:
            self._thread.join(timeout)
            self._thread = None

    def _loop(self) -> None:
        while not self._stop.is_set():
            self.publish_now()
            self._stop.wait(self.interval)
