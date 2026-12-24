"""
Sprint 6 — Client MQTT du Raspberry Pi : publication de l'état des places.

    YOLO -> occupation.py -> smoothing.py (changements validés) -> mqtt_client.py -> broker (TLS 8883)

Contrat : docs/contrats.md §5.1 et §5.3.
  - parking/<P>/spots/<id>  {"spot","state","since"}  à chaque CHANGEMENT validé (QoS 1, retain)
  - parking/<P>/events      {"type", ...}             début d'une anomalie (QoS 1, sans retain)
  - parking/<P>/pi/status   {"online": true|false}    retain ; false = dernière volonté (LWT)

Règles :
  - connexion TLS (port 8883), compte `pi` avec mot de passe : pas de connexion anonyme ;
  - on ne publie QUE les changements renvoyés par smoothing.py, jamais une image entière ;
  - reconnexion automatique (paho, délai croissant de 1 s à 30 s) ;
  - **file locale** (partie 2) : chaque message est écrit dans `offline_queue.py` (SQLite) avant
    l'envoi et effacé seulement quand le broker l'a confirmé (PUBACK). Une coupure Internet,
    même suivie d'un redémarrage du Pi, ne perd donc aucun changement : tout repart dans
    l'ordre à la reconnexion ;
  - **statut du Pi** (partie 2) : `pi_status.py` publie `{"online":true,"fps":...,"cpu_temp":...}`
    toutes les 60 s ;
  - le broker garde le dernier état de chaque place (retain) : un serveur qui redémarre le relit.

Réglages par variables d'environnement (voir MqttConfig.from_env) :
    MQTT_HOST (obligatoire), MQTT_PASSWORD (obligatoire), MQTT_PORT=8883, MQTT_USERNAME=pi,
    MQTT_CA_FILE (certificat du broker ; absent = autorités du système), MQTT_PARKING=P1,
    MQTT_QUEUE_FILE=queue.db (file locale ; « none » pour la désactiver),
    MQTT_STATUS_INTERVAL=60 (secondes entre deux messages de statut)

Utilisation :
    with SpotPublisher(MqttConfig.from_env()) as publisher:
        for detections in camera:
            publisher.publish_changes(process_frame(smoother, detections, layout, config))
            publisher.record_frame()      # alimente `fps` du message de statut

Essai à la main (sans caméra) :
    python mqtt_client.py spot A3 occupied
    python mqtt_client.py event straddling --spots A3 A4
    python mqtt_client.py status              # publie le statut une fois
    python mqtt_client.py queue               # affiche la file locale (sans se connecter)
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import re
import sys
import threading
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Callable

import paho.mqtt.client as mqtt

from offline_queue import OfflineQueue
from pi_status import DEFAULT_INTERVAL_SECONDS, FrameRateMeter, StatusReporter

log = logging.getLogger("mqtt_client")

DEFAULT_PORT = 8883
DEFAULT_USERNAME = "pi"
DEFAULT_PARKING = "P1"
KEEPALIVE_SECONDS = 30
RECONNECT_MIN_SECONDS = 1
RECONNECT_MAX_SECONDS = 30
DEFAULT_QUEUE_FILE = "queue.db"     # file locale, à côté du script (ignorée par Git)

STATES = ("free", "occupied")
EVENT_TYPES = ("straddling", "forbidden_zone")   # overstay et unauthorized_special_spot : serveur

# Identifiants qui entrent dans un topic : ni `/`, ni jokers MQTT (`+`, `#`), ni vide.
_TOPIC_ID = re.compile(r"^[A-Za-z0-9_-]+$")


class MqttConfigError(ValueError):
    """Réglage de connexion manquant ou invalide."""


@dataclass(frozen=True)
class MqttConfig:
    host: str
    password: str
    port: int = DEFAULT_PORT
    username: str = DEFAULT_USERNAME
    ca_file: str | None = None
    parking: str = DEFAULT_PARKING
    client_id: str | None = None
    queue_file: str | None = None            # None : pas de file locale (paho garde en mémoire)
    status_interval: float = DEFAULT_INTERVAL_SECONDS

    def __post_init__(self):
        if not self.host:
            raise MqttConfigError("host manquant (MQTT_HOST)")
        if not self.password:
            raise MqttConfigError("mot de passe manquant (MQTT_PASSWORD) : le broker refuse l'anonyme")
        if not (0 < self.port < 65536):
            raise MqttConfigError(f"port invalide : {self.port}")
        if not _TOPIC_ID.match(self.parking):
            raise MqttConfigError(f"identifiant de parking invalide : {self.parking!r}")
        if self.ca_file is not None and not os.path.isfile(self.ca_file):
            raise MqttConfigError(f"certificat introuvable : {self.ca_file}")
        if self.queue_file is not None:
            directory = os.path.dirname(os.path.abspath(self.queue_file))
            if not os.path.isdir(directory):
                raise MqttConfigError(f"dossier de la file locale introuvable : {directory}")
        if self.status_interval <= 0:
            raise MqttConfigError(f"intervalle de statut invalide : {self.status_interval}")

    @classmethod
    def from_env(cls, env=None) -> "MqttConfig":
        env = os.environ if env is None else env
        try:
            port = int(env.get("MQTT_PORT", DEFAULT_PORT))
        except ValueError:
            raise MqttConfigError(f"MQTT_PORT invalide : {env.get('MQTT_PORT')!r}") from None
        queue_file = env.get("MQTT_QUEUE_FILE", DEFAULT_QUEUE_FILE)
        try:
            status_interval = float(env.get("MQTT_STATUS_INTERVAL", DEFAULT_INTERVAL_SECONDS))
        except ValueError:
            raise MqttConfigError(
                f"MQTT_STATUS_INTERVAL invalide : {env.get('MQTT_STATUS_INTERVAL')!r}") from None
        return cls(
            host=env.get("MQTT_HOST", ""),
            password=env.get("MQTT_PASSWORD", ""),
            port=port,
            username=env.get("MQTT_USERNAME", DEFAULT_USERNAME),
            ca_file=env.get("MQTT_CA_FILE") or None,
            parking=env.get("MQTT_PARKING", DEFAULT_PARKING),
            queue_file=None if queue_file.lower() in ("", "none") else queue_file,
            status_interval=status_interval,
        )


def format_timestamp(moment: datetime | None = None) -> str:
    """Date ISO 8601 UTC à la seconde : 2026-12-02T10:02:11Z (même format que smoothing.py)."""
    moment = moment or datetime.now(timezone.utc)
    if moment.tzinfo is None:
        raise ValueError("la date doit avoir un fuseau horaire")
    return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _dump(payload: dict) -> str:
    return json.dumps(payload, separators=(",", ":"), ensure_ascii=False)


def validate_change(change: dict) -> dict:
    """Vérifie un changement {"spot","state","since"} avant de le publier ; renvoie le message."""
    try:
        spot, state, since = change["spot"], change["state"], change["since"]
    except (KeyError, TypeError) as error:
        raise ValueError(f"changement incomplet (spot, state, since attendus) : {change!r}") from error
    if not isinstance(spot, str) or not _TOPIC_ID.match(spot):
        raise ValueError(f"identifiant de place invalide : {spot!r}")
    if state not in STATES:
        raise ValueError(f"état invalide : {state!r} (attendu : {' ou '.join(STATES)})")
    if not isinstance(since, str) or not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", since):
        raise ValueError(f"date `since` invalide : {since!r} (attendu : 2026-12-02T10:02:11Z)")
    return {"spot": spot, "state": state, "since": since}


def validate_event(event: dict) -> dict:
    """Vérifie une anomalie du contrat §5.1 ; ajoute `ts` s'il manque."""
    if not isinstance(event, dict) or event.get("type") not in EVENT_TYPES:
        raise ValueError(f"type d'anomalie invalide : {event!r} (attendu : {', '.join(EVENT_TYPES)})")
    message = dict(event)
    if event["type"] == "straddling":
        spots = event.get("spots")
        if not isinstance(spots, list) or len(spots) < 2 or not all(isinstance(s, str) for s in spots):
            raise ValueError("`straddling` demande `spots` : au moins deux places")
    elif not isinstance(event.get("zone"), str) or not event["zone"]:
        raise ValueError("`forbidden_zone` demande `zone`")
    message.setdefault("ts", format_timestamp())
    return message


class SpotPublisher:
    """Connexion TLS au broker, file locale et publication des changements d'état.

    Chaque message passe par la file locale (`offline_queue.py`) : écrit sur disque avant
    l'envoi, effacé quand le broker le confirme. Hors ligne, il reste en base et repart à la
    reconnexion, même si le Pi a redémaré entre-temps. Les messages sont idempotents (état
    retenu avec sa date `since`), donc un doublon après reconnexion est sans conséquence.

    `client_factory` et `queue` ne servent qu'aux tests : ils remplacent paho et la file.
    """

    def __init__(
        self,
        config: MqttConfig,
        client_factory: Callable[[MqttConfig], mqtt.Client] | None = None,
        queue: OfflineQueue | None = None,
        meter: FrameRateMeter | None = None,
    ):
        self.config = config
        self._connected = threading.Event()
        # `queue or ...` serait faux pour une file VIDE (len == 0) : on teste explicitement None.
        if queue is None and config.queue_file:
            queue = OfflineQueue(config.queue_file)
        self.queue = queue
        self.meter = meter or FrameRateMeter()
        self.status = StatusReporter(
            publish=self._publish_status,
            meter=self.meter,
            interval=config.status_interval,
        )
        self._pending_ids: dict[int, int] = {}    # mid paho -> identifiant dans la file
        self._pending_lock = threading.Lock()
        self._client = (client_factory or _paho_client)(config)
        self._client.on_connect = self._on_connect
        self._client.on_disconnect = self._on_disconnect
        self._client.on_publish = self._on_publish

    # --- topics -----------------------------------------------------------------------------

    def spot_topic(self, spot: str) -> str:
        return f"parking/{self.config.parking}/spots/{spot}"

    @property
    def events_topic(self) -> str:
        return f"parking/{self.config.parking}/events"

    @property
    def status_topic(self) -> str:
        return f"parking/{self.config.parking}/pi/status"

    # --- connexion --------------------------------------------------------------------------

    @property
    def connected(self) -> bool:
        return self._connected.is_set()

    def start(self) -> None:
        """Lance la connexion en arrière-plan ; ne bloque pas et ne plante pas si le broker dort.

        La dernière volonté (LWT) est posée AVANT la connexion : si le Pi tombe brutalement,
        le broker publie {"online": false} à sa place.
        """
        self._client.will_set(self.status_topic, _dump({"online": False}), qos=1, retain=True)
        self._client.reconnect_delay_set(RECONNECT_MIN_SECONDS, RECONNECT_MAX_SECONDS)
        self._client.connect_async(self.config.host, self.config.port, keepalive=KEEPALIVE_SECONDS)
        self._client.loop_start()
        self.status.start()

    def wait_until_connected(self, timeout: float | None = None) -> bool:
        return self._connected.wait(timeout)

    def stop(self) -> None:
        """Arrêt propre : arrête le statut, annonce `online: false`, vide l'attente, puis coupe."""
        self.status.stop()
        if self.connected:
            info = self._client.publish(self.status_topic, _dump({"online": False}), qos=1, retain=True)
            info.wait_for_publish(timeout=5)
        self._client.disconnect()
        self._client.loop_stop()
        self._connected.clear()
        if self.queue is not None:
            remaining = len(self.queue)
            if remaining:
                log.warning("%d message(s) non confirmé(s) gardés dans la file locale", remaining)
            self.queue.close()

    def __enter__(self) -> "SpotPublisher":
        self.start()
        return self

    def __exit__(self, *exc) -> None:
        self.stop()

    def _on_connect(self, client, userdata, flags, reason_code, properties=None):
        if reason_code != 0:   # mauvais mot de passe, droits... paho réessaie, on le dit une fois
            log.error("connexion refusée par le broker : %s", reason_code)
            return
        log.info("connecté à %s:%s", self.config.host, self.config.port)
        # Efface le {"online": false} retenu laissé par une coupure précédente.
        client.publish(self.status_topic, _dump({"online": True}), qos=1, retain=True)
        self._connected.set()
        self.flush()

    def _on_disconnect(self, client, userdata, flags, reason_code, properties=None):
        self._connected.clear()
        with self._pending_lock:          # les mid de cette connexion ne veulent plus rien dire
            self._pending_ids.clear()
        log.warning("déconnecté du broker (%s) : reconnexion automatique", reason_code)

    def _on_publish(self, client, userdata, mid, reason_code=None, properties=None):
        """PUBACK reçu : le broker a le message, on peut l'effacer de la file locale."""
        with self._pending_lock:
            row_id = self._pending_ids.pop(mid, None)
        if row_id is not None and self.queue is not None:
            self.queue.delete(row_id)

    # --- publication ------------------------------------------------------------------------

    def _send(self, topic: str, payload: str, retain: bool) -> mqtt.MQTTMessageInfo | None:
        """Écrit le message dans la file locale, puis l'envoie si le broker est joignable.

        Renvoie None quand le Pi est hors ligne : le message attend dans la file et partira
        à la reconnexion (`flush`). Sans file locale (`queue_file` absent), on garde le
        comportement de la partie 1 : paho conserve le message en mémoire.
        """
        if self.queue is None:
            return self._client.publish(topic, payload, qos=1, retain=retain)
        row_id = self.queue.append(topic, payload, qos=1, retain=retain)
        if not self.connected:
            log.info("hors ligne : message gardé dans la file locale (%s)", topic)
            return None
        return self._publish_queued(topic, payload, retain, row_id)

    def _publish_queued(self, topic: str, payload: str, retain: bool, row_id: int):
        """Envoie un message déjà enregistré et retient son `mid` pour l'effacer au PUBACK."""
        info = self._client.publish(topic, payload, qos=1, retain=retain)
        with self._pending_lock:
            self._pending_ids[info.mid] = row_id
        return info

    def flush(self) -> int:
        """Republie, dans l'ordre, tout ce qui attend dans la file locale. Renvoie le nombre réémis."""
        if self.queue is None or not self.connected:
            return 0
        messages = self.queue.pending()
        for message in messages:
            self._publish_queued(message.topic, message.payload, message.retain, message.id)
        if messages:
            log.info("reconnecté : %d message(s) de la file locale réémis", len(messages))
        return len(messages)

    def publish_change(self, change: dict) -> mqtt.MQTTMessageInfo | None:
        """Publie UN changement d'état de place (QoS 1, retain)."""
        message = validate_change(change)
        return self._send(self.spot_topic(message["spot"]), _dump(message), retain=True)

    def publish_changes(self, changes: list[dict]) -> int:
        """Publie les changements d'une image. Liste vide : rien n'est envoyé. Renvoie le nombre publié."""
        for change in changes:
            self.publish_change(change)
        return len(changes)

    def publish_event(self, event: dict) -> mqtt.MQTTMessageInfo | None:
        """Publie le début d'une anomalie (QoS 1, sans retain : un événement n'est pas un état)."""
        return self._send(self.events_topic, _dump(validate_event(event)), retain=False)

    # --- statut du Pi -----------------------------------------------------------------------

    def record_frame(self) -> None:
        """À appeler après chaque image analysée : alimente le `fps` du message de statut."""
        self.meter.record()

    def _publish_status(self, status: dict) -> None:
        """Publie le statut (retain). Hors ligne, on ne met RIEN dans la file locale : un statut
        vieux de deux heures n'intéresse personne, et la dernière volonté dit déjà `online: false`.
        """
        if not self.connected:
            return
        self._client.publish(self.status_topic, _dump(status), qos=1, retain=True)

    def publish_status(self) -> dict:
        """Publie le statut une fois, tout de suite ; renvoie le message."""
        return self.status.publish_now()


def _paho_client(config: MqttConfig) -> mqtt.Client:
    client = mqtt.Client(
        mqtt.CallbackAPIVersion.VERSION2,
        client_id=config.client_id or f"pi-{config.parking}",
        protocol=mqtt.MQTTv311,
    )
    client.username_pw_set(config.username, config.password)
    # Vérifie le certificat ET le nom d'hôte : on ne désactive jamais tls_insecure_set.
    client.tls_set(ca_certs=config.ca_file)
    return client


# --- ligne de commande (essai à la main) ----------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Publie un message de test comme le Pi.")
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--timeout", type=float, default=10, help="secondes d'attente de la connexion")
    sub = parser.add_subparsers(dest="kind", required=True)
    spot = sub.add_parser("spot", parents=[common], help="changement d'état d'une place")
    spot.add_argument("spot")
    spot.add_argument("state", choices=STATES)
    event = sub.add_parser("event", parents=[common], help="début d'une anomalie")
    event.add_argument("type", choices=EVENT_TYPES)
    event.add_argument("--spots", nargs="+", help="places concernées (straddling)")
    event.add_argument("--zone", help="zone interdite (forbidden_zone)")
    sub.add_parser("status", parents=[common], help="statut du Pi (fps, température)")
    sub.add_parser("queue", help="affiche la file locale, sans se connecter")
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    try:
        config = MqttConfig.from_env()
        if args.kind == "queue":
            return _show_queue(config)
        payload = None
        if args.kind == "spot":
            payload = {"spot": args.spot, "state": args.state, "since": format_timestamp()}
            validate_change(payload)
        elif args.kind == "event":
            payload = {"type": args.type}
            if args.spots:
                payload["spots"] = args.spots
            if args.zone:
                payload["zone"] = args.zone
            validate_event(payload)
    except (MqttConfigError, ValueError) as error:
        print(f"erreur : {error}", file=sys.stderr)
        return 2

    with SpotPublisher(config) as publisher:
        connected = publisher.wait_until_connected(args.timeout)
        if not connected:
            print(f"erreur : broker injoignable ({config.host}:{config.port})", file=sys.stderr)
            if args.kind == "status" or not config.queue_file:
                return 1
            # File locale : on enregistre quand même, le message repartira à la reconnexion.
            publisher.publish_change(payload) if args.kind == "spot" else publisher.publish_event(payload)
            print(f"gardé dans la file locale ({config.queue_file}) : {payload}", file=sys.stderr)
            return 1
        if args.kind == "status":
            payload = publisher.publish_status()
        else:
            info = (publisher.publish_change(payload) if args.kind == "spot"
                    else publisher.publish_event(payload))
            info.wait_for_publish(timeout=args.timeout)
            if not info.is_published():
                print("erreur : message non confirmé par le broker", file=sys.stderr)
                return 1
    print(f"publié : {payload}")
    return 0


def _show_queue(config: MqttConfig) -> int:
    """Affiche les messages en attente (après une coupure ou un redémarrage du Pi)."""
    if not config.queue_file:
        print("file locale désactivée (MQTT_QUEUE_FILE=none)")
        return 0
    with OfflineQueue(config.queue_file) as queue:
        messages = queue.pending()
        print(f"{config.queue_file} : {len(messages)} message(s) en attente")
        for message in messages:
            print(f"  [{message.created_at}] {message.topic} {message.payload}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
