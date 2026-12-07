"""
Sprint 5 — Démo du lissage : rejoue une séquence bruitée et affiche les changements validés.

La séquence est écrite plus bas (une ligne par place, un caractère par image). Chaque « X » devient une
boîte de voiture sur la place, qui passe par occupation.py puis smoothing.py, comme sur le Pi.

Utilisation (depuis la racine du dépôt) :
    python iot/demo_smoothing.py                    # affichage seul
    python iot/demo_smoothing.py --publish          # + envoi MQTT au serveur local (pile Docker lancée)
    python iot/demo_smoothing.py --publish --host smartparking-supcom.mooo.com

Avec --publish, chaque changement validé part sur parking/P1/spots/<id> (contrat §5.1 : TLS, retain,
QoS 1, compte « pi »). Le mot de passe est lu dans la variable MQTT_PASSWORD_PI, sinon dans
server/.env ; il n'est jamais affiché. Le vrai client du Pi (file locale hors ligne) est prévu au
sprint 6 : mqtt_client.py.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
from pathlib import Path

from occupation import Detection, load_layout
from occupation_config import load_config
from smoothing import OccupancySmoother, process_frame

IOT = Path(__file__).resolve().parent
SERVER = IOT.parent / "server"
LOCAL_HOSTS = ("localhost", "127.0.0.1")
TIMEOUT_SECONDS = 10

# X : voiture détectée, . : rien. Avec 3 images, seuls les changements durables doivent sortir.
SEQUENCE = {
    "A1": "....X.....XX....",   # une main passe devant la caméra : reste libre
    "A2": "....X.XXXXXXXXXX",   # une voiture arrive, détection hésitante au début
    "A3": "XXXXXXX.XX......",   # une voiture part, après une détection manquée
    "A4": "XXXX..XXXX.XXXXX",   # voiture garée, parfois non détectée : reste occupée
}


def frame_detections(layout, index: int) -> list[Detection]:
    return [
        Detection(*layout.spot(spot_id).polygon.bounds, confidence=0.9)
        for spot_id, marks in SEQUENCE.items()
        if marks[index] == "X"
    ]


def read_password() -> str:
    password = os.environ.get("MQTT_PASSWORD_PI")
    env_file = SERVER / ".env"
    if not password and env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            if line.startswith("MQTT_PASSWORD_PI="):
                password = line.split("=", 1)[1].strip().strip('"')
    if not password:
        sys.exit("MQTT_PASSWORD_PI manquant (variable d'environnement ou server/.env)")
    return password


class Publisher:
    """Connexion MQTT en TLS avec le compte « pi »."""

    def __init__(self, host: str, port: int, parking: str):
        try:
            import paho.mqtt.client as mqtt
        except ImportError:
            sys.exit("paho-mqtt manquant : pip install -r iot/requirements.txt")
        self.parking = parking
        self.client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
        self.client.username_pw_set("pi", read_password())
        # En local, le certificat vient de notre CA ; sur la VM, de Let's Encrypt (connu du système)
        local_ca = SERVER / "certs" / "ca.pem"
        self.client.tls_set(ca_certs=str(local_ca) if host in LOCAL_HOSTS and local_ca.exists() else None)

        answered = threading.Event()
        answer = []

        def on_connect(_client, _userdata, _flags, reason_code, _properties):
            answer.append(reason_code)
            answered.set()

        self.client.on_connect = on_connect
        try:
            self.client.connect(host, port)
        except OSError as error:   # broker éteint, certificat refusé...
            sys.exit(f"Connexion à {host}:{port} impossible : {error}")
        self.client.loop_start()
        if not answered.wait(TIMEOUT_SECONDS) or answer[0].is_failure:
            self.close()
            sys.exit(f"Connexion refusée par le broker : {answer[0] if answer else 'pas de réponse'}")

    def publish(self, change: dict) -> None:
        topic = f"parking/{self.parking}/spots/{change['spot']}"
        message = self.client.publish(topic, json.dumps(change, separators=(",", ":")), qos=1, retain=True)
        message.wait_for_publish(TIMEOUT_SECONDS)
        if not message.is_published():
            sys.exit(f"Message non confirmé par le broker : {topic}")

    def close(self) -> None:
        self.client.disconnect()
        self.client.loop_stop()


def main() -> int:
    parser = argparse.ArgumentParser(description="Démo du lissage de l'occupation")
    parser.add_argument("--publish", action="store_true", help="envoyer les changements validés en MQTT")
    parser.add_argument("--host", default="localhost", help="broker MQTT (défaut : localhost)")
    parser.add_argument("--port", type=int, default=8883)
    parser.add_argument("--interval", type=float, default=1.0, help="secondes entre deux images (défaut : 1)")
    parser.add_argument("--frames", type=int, help="images identiques pour valider (défaut : occupation_config.json)")
    args = parser.parse_args()

    config = load_config()
    try:
        smoother = OccupancySmoother(config.consecutive_frames if args.frames is None else args.frames)
    except ValueError as error:
        parser.error(str(error))
    layout = load_layout(IOT / "places.exemple.json")
    publisher = Publisher(args.host, args.port, layout.parking) if args.publish else None

    print(f"Validation après {smoother.consecutive_frames} image(s) identique(s). X : voiture détectée\n")
    print("image  " + "  ".join(SEQUENCE) + "   changements validés")
    total = 0
    try:
        for index in range(len(SEQUENCE["A1"])):
            changes = process_frame(smoother, frame_detections(layout, index), layout, config)
            raw = "   ".join(marks[index] for marks in SEQUENCE.values())
            print(f"{index + 1:5d}  {raw}    " + ", ".join(f"{c['spot']} {c['state']}" for c in changes), flush=True)
            for change in changes:
                total += 1
                if publisher:
                    publisher.publish(change)
            time.sleep(args.interval)
    finally:
        if publisher:
            publisher.close()

    raw_changes = sum(a != b for marks in SEQUENCE.values() for a, b in zip(marks, marks[1:]))
    print(f"\n{raw_changes} changements bruts, {total - len(SEQUENCE)} validés "
          f"(+ {len(SEQUENCE)} états initiaux){', envoyés en MQTT' if publisher else ''}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
