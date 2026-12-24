"""
Tests de la file locale (SQLite, aucun broker).

Depuis le dossier iot/ :
    python -m unittest test_offline_queue -v
"""

import os
import tempfile
import threading
import unittest

from offline_queue import OfflineQueue


class OfflineQueueTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.path = os.path.join(self.directory.name, "queue.db")
        self.queue = OfflineQueue(self.path)

    def tearDown(self):
        self.queue.close()
        self.directory.cleanup()

    def test_append_then_pending_keeps_the_message(self):
        self.queue.append("parking/P1/spots/A3", '{"spot":"A3"}', qos=1, retain=True)
        pending = self.queue.pending()
        self.assertEqual(len(pending), 1)
        self.assertEqual(pending[0].topic, "parking/P1/spots/A3")
        self.assertEqual(pending[0].payload, '{"spot":"A3"}')
        self.assertTrue(pending[0].retain)
        self.assertEqual(pending[0].qos, 1)

    def test_messages_come_back_in_order(self):
        for spot in ("A1", "A2", "A3"):
            self.queue.append(f"parking/P1/spots/{spot}", spot)
        self.assertEqual([m.payload for m in self.queue.pending()], ["A1", "A2", "A3"])

    def test_delete_removes_only_the_confirmed_message(self):
        first = self.queue.append("t", "1")
        self.queue.append("t", "2")
        self.queue.delete(first)
        self.assertEqual([m.payload for m in self.queue.pending()], ["2"])
        self.assertEqual(len(self.queue), 1)

    def test_deleting_twice_is_harmless(self):
        row_id = self.queue.append("t", "1")
        self.queue.delete(row_id)
        self.queue.delete(row_id)
        self.assertEqual(len(self.queue), 0)

    def test_survives_a_reboot_of_the_pi(self):
        """Le cas qui justifie ce module : file fermée (redémarrage), puis rouverte."""
        self.queue.append("parking/P1/spots/A3", '{"state":"occupied"}')
        self.queue.close()

        reopened = OfflineQueue(self.path)
        self.addCleanup(reopened.close)
        self.assertEqual([m.payload for m in reopened.pending()], ['{"state":"occupied"}'])

    def test_oldest_messages_are_dropped_when_full(self):
        small = OfflineQueue(os.path.join(self.directory.name, "small.db"), max_messages=3)
        self.addCleanup(small.close)
        for index in range(5):
            small.append("t", str(index))
        self.assertEqual([m.payload for m in small.pending()], ["2", "3", "4"])
        self.assertEqual(len(small), 3)

    def test_rejects_an_absurd_size(self):
        with self.assertRaises(ValueError):
            OfflineQueue(os.path.join(self.directory.name, "zero.db"), max_messages=0)

    def test_limit_on_pending(self):
        for index in range(4):
            self.queue.append("t", str(index))
        self.assertEqual([m.payload for m in self.queue.pending(limit=2)], ["0", "1"])

    def test_clear_empties_the_queue(self):
        self.queue.append("t", "1")
        self.queue.clear()
        self.assertEqual(len(self.queue), 0)

    def test_two_threads_can_write_together(self):
        """paho efface depuis son fil réseau pendant que la détection ajoute."""
        def writer():
            for index in range(50):
                self.queue.append("t", str(index))

        threads = [threading.Thread(target=writer) for _ in range(3)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        self.assertEqual(len(self.queue), 150)


if __name__ == "__main__":
    unittest.main()
