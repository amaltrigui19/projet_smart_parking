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
  - reconnexion automatique (paho, délai croissant de 1 s à 30 s) ; les messages QoS 1 publiés
    pendant une coupure restent en mémoire et partent à la reconnexion. La file locale qui
    survit à un redémarrage du Pi (SQLite) est la partie 2 du sprint 6 ;
  - le broker garde le dernier état de chaque place (retain) : un serveur qui redémarre le relit.

Réglages par variables d'environnement (voir MqttConfig.from_env) :
    MQTT_HOST (obligatoire), MQTT_PASSWORD (obligatoire), MQTT_PORT=8883, MQTT_USERNAME=pi,
    MQTT_CA_FILE (certificat du broker ; absent = autorités du système), MQTT_PARKING=P1

Utilisation :
    with SpotPublisher(MqttConfig.from_env()) as publisher:
        for detections in camera:
            publisher.publish_changes(process_frame(smoother, detections, layout, config))

Essai à la main (sans caméra) :
    python mqtt_client.py spot A3 occupied
    python mqtt_client.py event straddling --spots A3 A4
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

log = logging.getLogger("mqtt_client")

DEFAULT_PORT = 8883
DEFAULT_USERNAME = "pi"
DEFAULT_PARKING = "P1"
KEEPALIVE_SECONDS = 30
RECONNECT_MIN_SECONDS = 1
RECONNECT_MAX_SECONDS = 30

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

    @classmethod
    def from_env(cls, env=None) -> "MqttConfig":
        env = os.environ if env is None else env
        try:
            port = int(env.get("MQTT_PORT", DEFAULT_PORT))
        except ValueError:
            raise MqttConfigError(f"MQTT_PORT invalide : {env.get('MQTT_PORT')!r}") from None
        return cls(
            host=env.get("MQTT_HOST", ""),
            password=env.get("MQTT_PASSWORD", ""),
            port=port,
            username=env.get("MQTT_USERNAME", DEFAULT_USERNAME),
            ca_file=env.get("MQTT_CA_FILE") or None,
            parking=env.get("MQTT_PARKING", DEFAULT_PARKING),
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
    """Connexion TLS au broker et publication des changements d'état.

    `client_factory` ne sert qu'aux tests : il remplace paho par un faux client.
    """

    def __init__(self, config: MqttConfig, client_factory: Callable[[MqttConfig], mqtt.Client] | None = None):
        self.config = config
        self._connected = threading.Event()
        self._client = (client_factory or _paho_client)(config)
        self._client.on_connect = self._on_connect
        self._client.on_disconnect = self._on_disconnect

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

    def wait_until_connected(self, timeout: float | None = None) -> bool:
        return self._connected.wait(timeout)

    def stop(self) -> None:
        """Arrêt propre : annonce `online: false`, vide les messages en attente, puis coupe."""
        if self.connected:
            info = self._client.publish(self.status_topic, _dump({"online": False}), qos=1, retain=True)
            info.wait_for_publish(timeout=5)
        self._client.disconnect()
        self._client.loop_stop()
        self._connected.clear()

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

    def _on_disconnect(self, client, userdata, flags, reason_code, properties=None):
        self._connected.clear()
        log.warning("déconnecté du broker (%s) : reconnexion automatique", reason_code)

    # --- publication ------------------------------------------------------------------------

    def publish_change(self, change: dict) -> mqtt.MQTTMessageInfo:
        """Publie UN changement d'état de place (QoS 1, retain)."""
        message = validate_change(change)
        return self._client.publish(self.spot_topic(message["spot"]), _dump(message), qos=1, retain=True)

    def publish_changes(self, changes: list[dict]) -> int:
        """Publie les changements d'une image. Liste vide : rien n'est envoyé. Renvoie le nombre publié."""
        for change in changes:
            self.publish_change(change)
        return len(changes)

    def publish_event(self, event: dict) -> mqtt.MQTTMessageInfo:
        """Publie le début d'une anomalie (QoS 1, sans retain : un événement n'est pas un état)."""
        return self._client.publish(self.events_topic, _dump(validate_event(event)), qos=1, retain=False)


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
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    try:
        config = MqttConfig.from_env()
        if args.kind == "spot":
            payload = {"spot": args.spot, "state": args.state, "since": format_timestamp()}
            validate_change(payload)
        else:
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
        if not publisher.wait_until_connected(args.timeout):
            print(f"erreur : broker injoignable ({config.host}:{config.port})", file=sys.stderr)
            return 1
        info = publisher.publish_change(payload) if args.kind == "spot" else publisher.publish_event(payload)
        info.wait_for_publish(timeout=args.timeout)
        if not info.is_published():
            print("erreur : message non confirmé par le broker", file=sys.stderr)
            return 1
    print(f"publié : {payload}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
