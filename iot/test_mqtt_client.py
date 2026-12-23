"""
Tests du client MQTT (ni broker, ni caméra : un faux client remplace paho).

Depuis le dossier iot/ :
    python -m unittest test_mqtt_client -v
"""

import json
import tempfile
import unittest
from datetime import datetime, timedelta, timezone

import mqtt_client
from mqtt_client import (
    MqttConfig,
    MqttConfigError,
    SpotPublisher,
    validate_change,
    validate_event,
)
from occupation import SpotState
from smoothing import OccupancySmoother

CHANGE = {"spot": "A3", "state": "occupied", "since": "2026-12-02T10:02:11Z"}


class FakeInfo:
    def wait_for_publish(self, timeout=None):
        pass

    def is_published(self):
        return True


class FakeClient:
    """Enregistre ce que SpotPublisher demande à paho."""

    def __init__(self):
        self.published = []   # (topic, payload, qos, retain)
        self.will = None
        self.connect_args = None
        self.loop_started = False
        self.disconnected = False
        self.reconnect_delays = None
        self.on_connect = None
        self.on_disconnect = None

    def will_set(self, topic, payload, qos=0, retain=False):
        self.will = (topic, payload, qos, retain)

    def reconnect_delay_set(self, min_delay, max_delay):
        self.reconnect_delays = (min_delay, max_delay)

    def connect_async(self, host, port, keepalive):
        self.connect_args = (host, port, keepalive)

    def loop_start(self):
        self.loop_started = True

    def loop_stop(self):
        self.loop_started = False

    def disconnect(self):
        self.disconnected = True

    def publish(self, topic, payload, qos=0, retain=False):
        self.published.append((topic, payload, qos, retain))
        return FakeInfo()

    # Simule le broker
    def broker_accepts(self):
        self.on_connect(self, None, {}, 0, None)

    def broker_refuses(self):
        self.on_connect(self, None, {}, 135, None)   # « not authorized »

    def link_drops(self):
        self.on_disconnect(self, None, {}, 7, None)


def make_publisher(**overrides):
    fake = FakeClient()
    config = MqttConfig(host="broker.test", password="secret", **overrides)
    return SpotPublisher(config, client_factory=lambda _: fake), fake


class ConfigTest(unittest.TestCase):
    def test_host_and_password_required(self):
        with self.assertRaises(MqttConfigError):
            MqttConfig(host="", password="x")
        with self.assertRaises(MqttConfigError):
            MqttConfig(host="h", password="")

    def test_defaults_follow_the_contract(self):
        config = MqttConfig(host="h", password="x")
        self.assertEqual((config.port, config.username, config.parking), (8883, "pi", "P1"))

    def test_from_env(self):
        config = MqttConfig.from_env({"MQTT_HOST": "vm", "MQTT_PASSWORD": "pw", "MQTT_PORT": "1884"})
        self.assertEqual((config.host, config.port, config.password), ("vm", 1884, "pw"))

    def test_from_env_rejects_bad_port_and_missing_values(self):
        with self.assertRaises(MqttConfigError):
            MqttConfig.from_env({"MQTT_HOST": "vm", "MQTT_PASSWORD": "pw", "MQTT_PORT": "abc"})
        with self.assertRaises(MqttConfigError):
            MqttConfig.from_env({})

    def test_missing_certificate_file_is_refused(self):
        with self.assertRaises(MqttConfigError):
            MqttConfig(host="h", password="x", ca_file="/nulle/part/ca.pem")
        with tempfile.NamedTemporaryFile() as ca:
            self.assertEqual(MqttConfig(host="h", password="x", ca_file=ca.name).ca_file, ca.name)

    def test_parking_id_cannot_inject_topic_levels(self):
        for bad in ("P1/x", "P+", "#", ""):
            with self.assertRaises(MqttConfigError, msg=bad):
                MqttConfig(host="h", password="x", parking=bad)


class ValidationTest(unittest.TestCase):
    def test_valid_change_passes_through(self):
        self.assertEqual(validate_change(CHANGE), CHANGE)

    def test_extra_keys_are_dropped(self):
        self.assertEqual(validate_change({**CHANGE, "debug": 1}), CHANGE)

    def test_invalid_changes_are_refused(self):
        for bad in (
            {**CHANGE, "state": "busy"},
            {**CHANGE, "spot": "A/3"},
            {**CHANGE, "spot": "#"},
            {**CHANGE, "spot": ""},
            {**CHANGE, "since": "2026-12-02 10:02:11"},
            {**CHANGE, "since": "2026-12-02T10:02:11+01:00"},
            {"spot": "A3", "state": "free"},
            None,
        ):
            with self.assertRaises(ValueError, msg=repr(bad)):
                validate_change(bad)

    def test_straddling_needs_two_spots_and_gets_a_timestamp(self):
        event = validate_event({"type": "straddling", "spots": ["A3", "A4"]})
        self.assertRegex(event["ts"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")
        with self.assertRaises(ValueError):
            validate_event({"type": "straddling", "spots": ["A3"]})

    def test_forbidden_zone_needs_a_zone(self):
        self.assertEqual(validate_event({"type": "forbidden_zone", "zone": "allee1", "ts": "t"})["zone"], "allee1")
        with self.assertRaises(ValueError):
            validate_event({"type": "forbidden_zone"})

    def test_server_side_anomalies_are_not_published_by_the_pi(self):
        with self.assertRaises(ValueError):
            validate_event({"type": "overstay", "spot": "A3"})


class ConnectionTest(unittest.TestCase):
    def test_start_sets_last_will_before_connecting_in_the_background(self):
        publisher, fake = make_publisher()
        publisher.start()
        self.assertEqual(fake.will, ("parking/P1/pi/status", '{"online":false}', 1, True))
        self.assertEqual(fake.connect_args, ("broker.test", 8883, 30))
        self.assertTrue(fake.loop_started)
        self.assertEqual(fake.reconnect_delays, (1, 30))   # reconnexion automatique

    def test_not_connected_until_the_broker_accepts(self):
        publisher, fake = make_publisher()
        publisher.start()
        self.assertFalse(publisher.connected)
        fake.broker_accepts()
        self.assertTrue(publisher.connected)

    def test_connect_announces_online_to_clear_the_retained_last_will(self):
        publisher, fake = make_publisher()
        publisher.start()
        fake.broker_accepts()
        self.assertEqual(fake.published, [("parking/P1/pi/status", '{"online":true}', 1, True)])

    def test_refused_login_stays_disconnected(self):
        publisher, fake = make_publisher()
        publisher.start()
        fake.broker_refuses()
        self.assertFalse(publisher.connected)
        self.assertEqual(fake.published, [])

    def test_link_drop_then_reconnection(self):
        publisher, fake = make_publisher()
        publisher.start()
        fake.broker_accepts()
        fake.link_drops()
        self.assertFalse(publisher.connected)
        fake.broker_accepts()
        self.assertTrue(publisher.connected)
        online = [p for p in fake.published if p[1] == '{"online":true}']
        self.assertEqual(len(online), 2)   # annoncé à chaque (re)connexion

    def test_clean_stop_announces_offline_and_disconnects(self):
        publisher, fake = make_publisher()
        publisher.start()
        fake.broker_accepts()
        publisher.stop()
        self.assertEqual(fake.published[-1], ("parking/P1/pi/status", '{"online":false}', 1, True))
        self.assertTrue(fake.disconnected)
        self.assertFalse(publisher.connected)

    def test_stop_without_connection_does_not_publish(self):
        publisher, fake = make_publisher()
        publisher.start()
        publisher.stop()
        self.assertEqual(fake.published, [])
        self.assertTrue(fake.disconnected)

    def test_context_manager(self):
        publisher, fake = make_publisher()
        with publisher:
            self.assertTrue(fake.loop_started)
        self.assertTrue(fake.disconnected)


class PublishTest(unittest.TestCase):
    def setUp(self):
        self.publisher, self.fake = make_publisher()
        self.publisher.start()
        self.fake.broker_accepts()
        self.fake.published.clear()

    def test_change_goes_to_the_spot_topic_qos1_retained(self):
        self.publisher.publish_change(CHANGE)
        topic, payload, qos, retain = self.fake.published[0]
        self.assertEqual((topic, qos, retain), ("parking/P1/spots/A3", 1, True))
        self.assertEqual(json.loads(payload), CHANGE)

    def test_payload_is_compact_json_like_the_contract(self):
        self.publisher.publish_change(CHANGE)
        self.assertEqual(
            self.fake.published[0][1], '{"spot":"A3","state":"occupied","since":"2026-12-02T10:02:11Z"}'
        )

    def test_no_change_means_no_message(self):
        self.assertEqual(self.publisher.publish_changes([]), 0)
        self.assertEqual(self.fake.published, [])

    def test_each_change_gets_its_own_topic(self):
        changes = [CHANGE, {**CHANGE, "spot": "A4", "state": "free"}]
        self.assertEqual(self.publisher.publish_changes(changes), 2)
        self.assertEqual([p[0] for p in self.fake.published], ["parking/P1/spots/A3", "parking/P1/spots/A4"])

    def test_invalid_change_publishes_nothing(self):
        with self.assertRaises(ValueError):
            self.publisher.publish_change({**CHANGE, "state": "busy"})
        self.assertEqual(self.fake.published, [])

    def test_event_is_qos1_not_retained(self):
        self.publisher.publish_event({"type": "straddling", "spots": ["A3", "A4"], "ts": "2026-12-02T10:00:00Z"})
        topic, payload, qos, retain = self.fake.published[0]
        self.assertEqual((topic, qos, retain), ("parking/P1/events", 1, False))
        self.assertEqual(json.loads(payload)["spots"], ["A3", "A4"])

    def test_other_parking_id_changes_every_topic(self):
        publisher, fake = make_publisher(parking="P2")
        publisher.start()
        publisher.publish_change(CHANGE)
        self.assertEqual(fake.will[0], "parking/P2/pi/status")
        self.assertEqual(fake.published[0][0], "parking/P2/spots/A3")

    def test_publishing_while_offline_still_queues_in_the_client(self):
        self.fake.link_drops()
        self.publisher.publish_change(CHANGE)   # paho garde le message QoS 1 jusqu'à la reconnexion
        self.assertEqual(len(self.fake.published), 1)


class WithSmootherTest(unittest.TestCase):
    """smoothing.py -> mqtt_client.py : seuls les changements validés partent."""

    def test_only_validated_changes_are_published(self):
        publisher, fake = make_publisher()
        publisher.start()
        fake.broker_accepts()
        fake.published.clear()

        smoother = OccupancySmoother(3)
        start = datetime(2026, 12, 2, 10, 0, 0, tzinfo=timezone.utc)
        for index in range(5):   # 5 images identiques : un seul message, à la 3e
            states = [SpotState("A3", "occupied", 0.9, None)]
            publisher.publish_changes(smoother.update(states, start + timedelta(seconds=index)))

        self.assertEqual(len(fake.published), 1)
        self.assertEqual(json.loads(fake.published[0][1]),
                         {"spot": "A3", "state": "occupied", "since": "2026-12-02T10:00:00Z"})


class CliTest(unittest.TestCase):
    def test_missing_env_is_a_clean_error(self):
        import os
        saved = {k: os.environ.pop(k, None) for k in ("MQTT_HOST", "MQTT_PASSWORD")}
        try:
            self.assertEqual(mqtt_client.main(["spot", "A3", "free"]), 2)
        finally:
            for key, value in saved.items():
                if value is not None:
                    os.environ[key] = value

    def test_unknown_state_is_rejected_by_the_parser(self):
        with self.assertRaises(SystemExit):
            mqtt_client.main(["spot", "A3", "busy"])


if __name__ == "__main__":
    unittest.main()
