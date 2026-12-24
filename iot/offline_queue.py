"""
Sprint 6 (partie 2) — File locale des messages MQTT, sur disque.

Problème réglé : paho garde les messages QoS 1 non confirmés **en mémoire**. Si le Pi
redémarre (coupure de courant, `reboot`) pendant une coupure Internet, ces messages sont
perdus et le serveur ne voit jamais les changements d'état survenus hors ligne.

Principe (« store and forward ») :

    publish -> append()  (SQLite, sur disque)  -> envoi au broker -> PUBACK -> delete()

Un message n'est effacé de la file qu'une fois **confirmé par le broker** (QoS 1). Tant
qu'il reste en base, il repart à la reconnexion, même après un redémarrage.

Table `messages` : id (ordre d'arrivée), topic, payload, qos, retain, created_at.
Les messages repartent dans l'ordre des id : le serveur reçoit les changements d'une place
dans l'ordre où ils se sont produits.

Taille bornée (`max_messages`, 5000 par défaut, ≈ 1 Mo) : au-delà, les plus anciens sont
supprimés. Une coupure de plusieurs jours ne remplit donc pas la carte SD du Pi.

Utilisation :
    queue = OfflineQueue("queue.db")
    row_id = queue.append("parking/P1/spots/A3", '{"spot":"A3",...}', qos=1, retain=True)
    ...                                   # envoi au broker
    queue.delete(row_id)                  # une fois le PUBACK reçu
    for message in queue.pending():       # à la reconnexion
        ...
"""

from __future__ import annotations

import logging
import sqlite3
import threading
from dataclasses import dataclass
from datetime import datetime, timezone

log = logging.getLogger("mqtt_client.queue")

DEFAULT_MAX_MESSAGES = 5000

_SCHEMA = """
CREATE TABLE IF NOT EXISTS messages (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    topic      TEXT    NOT NULL,
    payload    TEXT    NOT NULL,
    qos        INTEGER NOT NULL DEFAULT 1,
    retain     INTEGER NOT NULL DEFAULT 0,
    created_at TEXT    NOT NULL
);
"""


@dataclass(frozen=True)
class QueuedMessage:
    """Un message en attente, tel qu'il sera republié."""

    id: int
    topic: str
    payload: str
    qos: int
    retain: bool
    created_at: str


class OfflineQueue:
    """File de messages MQTT persistante (un fichier SQLite).

    Utilisable depuis plusieurs fils d'exécution : paho appelle `delete()` depuis son fil
    réseau pendant que la boucle de détection appelle `append()`.
    """

    def __init__(self, path: str, max_messages: int = DEFAULT_MAX_MESSAGES):
        if max_messages < 1:
            raise ValueError(f"max_messages doit être positif : {max_messages}")
        self.path = path
        self.max_messages = max_messages
        self._lock = threading.Lock()
        self._db = sqlite3.connect(path, check_same_thread=False)
        self._db.row_factory = sqlite3.Row
        with self._db:
            # WAL : une coupure de courant pendant une écriture ne casse pas le fichier.
            self._db.execute("PRAGMA journal_mode=WAL")
            self._db.execute("PRAGMA synchronous=FULL")
            self._db.executescript(_SCHEMA)

    # --- écriture ---------------------------------------------------------------------------

    def append(self, topic: str, payload: str, qos: int = 1, retain: bool = False) -> int:
        """Enregistre un message avant son envoi ; renvoie son identifiant (à passer à delete)."""
        created_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        with self._lock, self._db:
            cursor = self._db.execute(
                "INSERT INTO messages (topic, payload, qos, retain, created_at) VALUES (?, ?, ?, ?, ?)",
                (topic, payload, int(qos), int(bool(retain)), created_at),
            )
            removed = self._trim()
        if removed:
            log.warning("file locale pleine (%d messages) : %d plus anciens supprimés",
                        self.max_messages, removed)
        return int(cursor.lastrowid)

    def delete(self, row_id: int) -> None:
        """Efface un message confirmé par le broker (PUBACK)."""
        with self._lock, self._db:
            self._db.execute("DELETE FROM messages WHERE id = ?", (row_id,))

    def clear(self) -> None:
        with self._lock, self._db:
            self._db.execute("DELETE FROM messages")

    def _trim(self) -> int:
        """Supprime les plus anciens au-delà de max_messages. À appeler avec le verrou tenu."""
        cursor = self._db.execute(
            "DELETE FROM messages WHERE id NOT IN "
            "(SELECT id FROM messages ORDER BY id DESC LIMIT ?)",
            (self.max_messages,),
        )
        return cursor.rowcount or 0

    # --- lecture ----------------------------------------------------------------------------

    def pending(self, limit: int | None = None) -> list[QueuedMessage]:
        """Messages en attente, du plus ancien au plus récent."""
        query = "SELECT * FROM messages ORDER BY id"
        if limit is not None:
            query += f" LIMIT {int(limit)}"
        with self._lock:
            rows = self._db.execute(query).fetchall()
        return [
            QueuedMessage(
                id=row["id"],
                topic=row["topic"],
                payload=row["payload"],
                qos=row["qos"],
                retain=bool(row["retain"]),
                created_at=row["created_at"],
            )
            for row in rows
        ]

    def __len__(self) -> int:
        with self._lock:
            return int(self._db.execute("SELECT COUNT(*) FROM messages").fetchone()[0])

    # --- cycle de vie -----------------------------------------------------------------------

    def close(self) -> None:
        with self._lock:
            self._db.close()

    def __enter__(self) -> "OfflineQueue":
        return self

    def __exit__(self, *exc) -> None:
        self.close()
