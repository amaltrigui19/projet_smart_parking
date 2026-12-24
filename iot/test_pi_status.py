"""
Tests du statut du Pi (horloge simulée, aucun capteur ni broker).

Depuis le dossier iot/ :
    python -m unittest test_pi_status -v
"""

import os
import tempfile
import threading
import unittest

from pi_status import FrameRateMeter, StatusReporter, build_status, read_cpu_temp


class FakeClock:
    """Horloge que le test avance à la main."""

    def __init__(self):
        self.now = 0.0

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


class FrameRateMeterTest(unittest.TestCase):
    def test_no_fps_before_two_frames(self):
        meter = FrameRateMeter(clock=FakeClock())
        self.assertIsNone(meter.fps)
        meter.record()
        self.assertIsNone(meter.fps)

    def test_fps_from_the_interval_between_frames(self):
        clock = FakeClock()
        meter = FrameRateMeter(clock=clock)
        for _ in range(5):          # 4 intervalles de 1,25 s => 0,8 image/s (contrat §5.1)
            meter.record()
            clock.advance(1.25)
        self.assertEqual(meter.fps, 0.8)

    def test_only_the_last_frames_count(self):
        """Une analyse devenue lente doit se voir tout de suite, sans traîner l'historique."""
        clock = FakeClock()
        meter = FrameRateMeter(window=3, clock=clock)
        for _ in range(3):
            meter.record()
            clock.advance(0.1)      # rapide
        for _ in range(3):
            meter.record()
            clock.advance(2)        # lent
        self.assertLess(meter.fps, 1)

    def test_reset(self):
        meter = FrameRateMeter(clock=FakeClock())
        meter.record()
        meter.record()
        meter.reset()
        self.assertIsNone(meter.fps)


class CpuTempTest(unittest.TestCase):
    def test_reads_millidegrees(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "temp")
            with open(path, "w") as thermal:
                thermal.write("61234\n")
            self.assertEqual(read_cpu_temp(path), 61.2)

    def test_absent_file_gives_none(self):
        self.assertIsNone(read_cpu_temp("/pas/de/fichier/thermal"))

    def test_garbage_gives_none(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "temp")
            with open(path, "w") as thermal:
                thermal.write("pas un nombre")
            self.assertIsNone(read_cpu_temp(path))


class BuildStatusTest(unittest.TestCase):
    def test_format_of_the_contract(self):
        self.assertEqual(build_status(fps=0.8, cpu_temp=61),
                         {"online": True, "fps": 0.8, "cpu_temp": 61})

    def test_missing_measures_are_omitted_not_zero(self):
        self.assertEqual(build_status(), {"online": True})


class StatusReporterTest(unittest.TestCase):
    def test_publish_now_sends_the_measures(self):
        sent = []
        clock = FakeClock()
        meter = FrameRateMeter(clock=clock)
        meter.record()
        clock.advance(2)
        meter.record()
        reporter = StatusReporter(sent.append, meter=meter, temp_reader=lambda: 55.0)
        reporter.publish_now()
        self.assertEqual(sent, [{"online": True, "fps": 0.5, "cpu_temp": 55.0}])

    def test_a_failing_publish_does_not_kill_the_reporter(self):
        """Broker éteint : le Pi doit continuer d'analyser les images."""
        def boom(_status):
            raise RuntimeError("broker injoignable")

        reporter = StatusReporter(boom, temp_reader=lambda: None)
        self.assertEqual(reporter.publish_now(), {"online": True})

    def test_the_thread_publishes_then_stops(self):
        published = threading.Event()
        reporter = StatusReporter(lambda _s: published.set(), interval=0.01,
                                  temp_reader=lambda: None)
        reporter.start()
        self.assertTrue(published.wait(2))
        reporter.stop()
        self.assertIsNone(reporter._thread)

    def test_rejects_a_bad_interval(self):
        with self.assertRaises(ValueError):
            StatusReporter(lambda _s: None, interval=0)


if __name__ == "__main__":
    unittest.main()
