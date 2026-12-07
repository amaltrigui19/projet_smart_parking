"""
Tests of occupation.py (no camera, no model: plain rectangles).

Run from the iot/ folder:
    python -m unittest test_occupation -v

The geometry below follows places.exemple.json: a 640x480 image, four spots 90x140
pixels on the row y = 60..200 (A1 at x = 40..130, A2 at 140..230, A3 at 240..330,
A4 at 340..430) and the forbidden aisle `allee1` on y = 210..280.
"""

import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

import occupation
from occupation import Detection

LAYOUT_PATH = Path(__file__).resolve().parent / "places.exemple.json"

# A car neatly parked inside A1.
CAR_IN_A1 = Detection(45, 65, 125, 195, confidence=0.9)
# A car across the A1 / A2 marking: it covers the right of A1 and the left of A2.
CAR_STRADDLING_A1_A2 = Detection(100, 80, 180, 180, confidence=0.9)
# A car driving along the aisle, below the row of spots.
CAR_IN_THE_AISLE = Detection(300, 220, 380, 270, confidence=0.9)
# A box that only clips the right edge of A1 (25 % of the box).
CAR_CLIPPING_A1 = Detection(120, 80, 160, 180, confidence=0.9)


def load() -> occupation.Layout:
    return occupation.load_layout(LAYOUT_PATH)


def states_by_id(states):
    return {state.spot_id: state for state in states}


class TestLayout(unittest.TestCase):
    def test_the_example_file_is_valid(self):
        layout = load()
        self.assertEqual(layout.parking, "P1")
        self.assertEqual(layout.resolution, (640, 480))
        self.assertEqual([spot.id for spot in layout.spots], ["A1", "A2", "A3", "A4"])
        self.assertEqual([zone.id for zone in layout.forbidden_zones], ["allee1"])

    def test_spot_types_are_kept(self):
        layout = load()
        self.assertEqual(layout.spot("A3").type, "accessible")
        self.assertEqual(layout.spot("A4").type, "electric")
        self.assertEqual(layout.spot("A4").max_duration_min, 60)

    def test_unknown_spot_raises(self):
        with self.assertRaises(KeyError):
            load().spot("Z9")

    def test_a_polygon_needs_three_points(self):
        data = {
            "parking": "P1",
            "resolution": [640, 480],
            "spots": [{"id": "A1", "polygon": [[0, 0], [10, 10]]}],
        }
        with self.assertRaisesRegex(ValueError, "at least 3 points"):
            occupation.parse_layout(data)

    def test_a_self_crossing_polygon_is_rejected(self):
        # Vertices clicked in the wrong order in the calibration tool: a bow tie.
        data = {
            "parking": "P1",
            "resolution": [640, 480],
            "spots": [{"id": "A1", "polygon": [[0, 0], [10, 10], [10, 0], [0, 10]]}],
        }
        with self.assertRaisesRegex(ValueError, "invalid polygon"):
            occupation.parse_layout(data)

    def test_duplicate_spot_ids_are_rejected(self):
        square = [[0, 0], [10, 0], [10, 10], [0, 10]]
        data = {
            "parking": "P1",
            "resolution": [640, 480],
            "spots": [{"id": "A1", "polygon": square}, {"id": "A1", "polygon": square}],
        }
        with self.assertRaisesRegex(ValueError, "duplicate spot id"):
            occupation.parse_layout(data)

    def test_a_polygon_outside_the_image_is_rejected(self):
        data = {
            "parking": "P1",
            "resolution": [100, 100],
            "spots": [{"id": "A1", "polygon": [[0, 0], [200, 0], [200, 50], [0, 50]]}],
        }
        with self.assertRaisesRegex(ValueError, "outside the 100x100 image"):
            occupation.parse_layout(data)
        # ...but --no-strict lets it through.
        self.assertEqual(len(occupation.parse_layout(data, strict=False).spots), 1)

    def test_an_unknown_spot_type_is_rejected(self):
        data = {
            "parking": "P1",
            "resolution": [640, 480],
            "spots": [
                {"id": "A1", "type": "vip", "polygon": [[0, 0], [10, 0], [10, 10], [0, 10]]}
            ],
        }
        with self.assertRaisesRegex(ValueError, "unknown type"):
            occupation.parse_layout(data)


class TestOverlapRatio(unittest.TestCase):
    def setUp(self):
        self.a1 = load().spot("A1").polygon

    def test_no_overlap_is_zero(self):
        far_away = Detection(500, 300, 560, 400)
        self.assertEqual(occupation.overlap_ratio(far_away, self.a1), 0.0)

    def test_a_car_inside_the_spot_fills_it(self):
        # The box lies entirely inside the spot, so "min" and "box" both reach 1.0.
        self.assertAlmostEqual(occupation.overlap_ratio(CAR_IN_A1, self.a1, "min"), 1.0)
        self.assertAlmostEqual(occupation.overlap_ratio(CAR_IN_A1, self.a1, "box"), 1.0)

    def test_the_metrics_differ_as_documented(self):
        # Box 80x130 = 10400 px, spot 90x140 = 12600 px, intersection = the whole box.
        self.assertAlmostEqual(
            occupation.overlap_ratio(CAR_IN_A1, self.a1, "spot"), 10400 / 12600, places=4
        )
        self.assertAlmostEqual(
            occupation.overlap_ratio(CAR_IN_A1, self.a1, "iou"), 10400 / 12600, places=4
        )

    def test_a_clipping_box_scores_low(self):
        # 10 px of the 40 px wide box are inside A1.
        self.assertAlmostEqual(
            occupation.overlap_ratio(CAR_CLIPPING_A1, self.a1, "min"), 0.25, places=4
        )

    def test_the_ratio_never_leaves_zero_one(self):
        huge = Detection(0, 0, 640, 480)
        for metric in occupation.METRICS:
            value = occupation.overlap_ratio(huge, self.a1, metric)
            self.assertGreaterEqual(value, 0.0)
            self.assertLessEqual(value, 1.0)

    def test_an_unknown_metric_raises(self):
        with self.assertRaisesRegex(ValueError, "Unknown metric"):
            occupation.overlap_ratio(CAR_IN_A1, self.a1, "whatever")


class TestSpotStates(unittest.TestCase):
    def setUp(self):
        self.layout = load()

    def test_no_detection_means_every_spot_is_free(self):
        states = occupation.compute_spot_states([], self.layout)
        self.assertTrue(all(state.state == occupation.STATE_FREE for state in states))
        self.assertTrue(all(state.detection_index is None for state in states))

    def test_a_parked_car_occupies_its_spot_only(self):
        states = states_by_id(occupation.compute_spot_states([CAR_IN_A1], self.layout))
        self.assertEqual(states["A1"].state, occupation.STATE_OCCUPIED)
        self.assertEqual(states["A1"].detection_index, 0)
        for spot_id in ("A2", "A3", "A4"):
            self.assertEqual(states[spot_id].state, occupation.STATE_FREE)

    def test_a_straddling_car_occupies_both_spots(self):
        # The sprint 8 anomaly rule reads exactly this signature.
        states = states_by_id(
            occupation.compute_spot_states([CAR_STRADDLING_A1_A2], self.layout)
        )
        self.assertEqual(states["A1"].state, occupation.STATE_OCCUPIED)
        self.assertEqual(states["A2"].state, occupation.STATE_OCCUPIED)
        self.assertEqual(states["A3"].state, occupation.STATE_FREE)

    def test_a_car_in_the_aisle_occupies_nothing(self):
        states = occupation.compute_spot_states([CAR_IN_THE_AISLE], self.layout)
        self.assertTrue(all(state.state == occupation.STATE_FREE for state in states))

    def test_a_car_in_the_aisle_is_seen_by_the_forbidden_zone_helper(self):
        zone = self.layout.forbidden_zones[0]
        overlaps = occupation.forbidden_zone_overlaps([CAR_IN_THE_AISLE], zone)
        self.assertGreater(overlaps[0], 0.9)

    def test_a_low_confidence_detection_is_ignored(self):
        unsure = Detection(45, 65, 125, 195, confidence=0.20)
        states = states_by_id(occupation.compute_spot_states([unsure], self.layout))
        self.assertEqual(states["A1"].state, occupation.STATE_FREE)
        # ...and comes back with a lower confidence threshold.
        states = states_by_id(
            occupation.compute_spot_states([unsure], self.layout, confidence_threshold=0.1)
        )
        self.assertEqual(states["A1"].state, occupation.STATE_OCCUPIED)

    def test_the_overlap_threshold_is_a_parameter(self):
        # Same box, two thresholds, two answers: the value must stay configurable
        # until it is calibrated on the mock-up.
        default = states_by_id(
            occupation.compute_spot_states([CAR_CLIPPING_A1], self.layout)
        )
        self.assertEqual(default["A1"].state, occupation.STATE_FREE)

        lenient = states_by_id(
            occupation.compute_spot_states(
                [CAR_CLIPPING_A1], self.layout, overlap_threshold=0.20
            )
        )
        self.assertEqual(lenient["A1"].state, occupation.STATE_OCCUPIED)

    def test_each_spot_keeps_its_best_detection(self):
        detections = [CAR_CLIPPING_A1, CAR_IN_A1]
        states = states_by_id(occupation.compute_spot_states(detections, self.layout))
        self.assertEqual(states["A1"].detection_index, 1)
        self.assertAlmostEqual(states["A1"].overlap, 1.0)

    def test_an_out_of_range_threshold_raises(self):
        with self.assertRaises(ValueError):
            occupation.compute_spot_states([], self.layout, overlap_threshold=1.5)
        with self.assertRaises(ValueError):
            occupation.compute_spot_states([], self.layout, confidence_threshold=-0.1)

    def test_the_states_follow_the_mqtt_contract(self):
        states = occupation.compute_spot_states([CAR_IN_A1], self.layout)
        self.assertTrue(
            all(state.state in ("free", "occupied") for state in states),
            "the MQTT contract (§5.1) only allows free and occupied",
        )

    def test_summary_counts(self):
        states = occupation.compute_spot_states([CAR_IN_A1], self.layout)
        self.assertEqual(
            occupation.summarise(states), {"total": 4, "occupied": 1, "free": 3}
        )


class TestDetectionParsing(unittest.TestCase):
    def test_objects_and_arrays_give_the_same_result(self):
        as_objects = occupation.parse_detections(
            [{"x1": 1, "y1": 2, "x2": 3, "y2": 4, "confidence": 0.5}]
        )
        as_arrays = occupation.parse_detections([[1, 2, 3, 4, 0.5]])
        self.assertEqual(as_objects, as_arrays)

    def test_confidence_defaults_to_one(self):
        self.assertEqual(occupation.parse_detections([[1, 2, 3, 4]])[0].confidence, 1.0)

    def test_a_missing_field_raises(self):
        with self.assertRaisesRegex(ValueError, "missing field"):
            occupation.parse_detections([{"x1": 1, "y1": 2, "x2": 3}])

    def test_reversed_corners_are_normalised(self):
        # Some tools give the corners the other way round.
        reversed_box = Detection(125, 195, 45, 65)
        self.assertAlmostEqual(reversed_box.polygon.area, CAR_IN_A1.polygon.area)

    def test_loading_from_a_file(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "boxes.json"
            path.write_text(json.dumps([[45, 65, 125, 195, 0.9]]), encoding="utf-8")
            self.assertEqual(occupation.load_detections(path), [CAR_IN_A1])


class FakeBox:
    """Minimal stand-in for an ultralytics box, so the test needs no model."""

    def __init__(self, xyxy, confidence, class_id):
        self.xyxy = [xyxy]
        self.conf = [confidence]
        self.cls = [class_id]


class FakeResult:
    def __init__(self, boxes):
        self.boxes = boxes


class TestYoloConversion(unittest.TestCase):
    def test_boxes_of_the_car_class_are_kept(self):
        result = FakeResult([FakeBox([45, 65, 125, 195], 0.91, 0)])
        detections = occupation.detections_from_yolo(result)
        self.assertEqual(len(detections), 1)
        self.assertAlmostEqual(detections[0].confidence, 0.91)

    def test_other_classes_are_dropped(self):
        result = FakeResult([FakeBox([0, 0, 10, 10], 0.9, 3)])
        self.assertEqual(occupation.detections_from_yolo(result), [])
        self.assertEqual(len(occupation.detections_from_yolo(result, class_id=None)), 1)

    def test_a_result_without_boxes_is_empty(self):
        self.assertEqual(occupation.detections_from_yolo(FakeResult(None)), [])


class TestCommandLine(unittest.TestCase):
    def run_cli(self, arguments):
        """Run main() while capturing what it prints."""
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = occupation.main(arguments)
        return code, out.getvalue(), err.getvalue()

    def test_the_json_output_lists_every_spot(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "boxes.json"
            path.write_text(json.dumps([[45, 65, 125, 195, 0.9]]), encoding="utf-8")
            code, output, _ = self.run_cli(
                ["--layout", str(LAYOUT_PATH), "--detections", str(path), "--json"]
            )
        self.assertEqual(code, 0)
        payload = json.loads(output)
        self.assertEqual(payload["counts"], {"total": 4, "occupied": 1, "free": 3})
        self.assertEqual([spot["spot"] for spot in payload["spots"]],
                         ["A1", "A2", "A3", "A4"])
        self.assertEqual(payload["spots"][0]["state"], "occupied")

    def test_the_table_output_names_every_spot(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "boxes.json"
            path.write_text(json.dumps([]), encoding="utf-8")
            code, output, _ = self.run_cli(
                ["--layout", str(LAYOUT_PATH), "--detections", str(path)]
            )
        self.assertEqual(code, 0)
        for spot_id in ("A1", "A2", "A3", "A4"):
            self.assertIn(spot_id, output)
        self.assertIn("4 free / 0 occupied", output)

    def test_a_broken_detection_file_returns_an_error_code(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "boxes.json"
            path.write_text("{not json", encoding="utf-8")
            code, _, errors = self.run_cli(
                ["--layout", str(LAYOUT_PATH), "--detections", str(path)]
            )
        self.assertEqual(code, 2)
        self.assertIn("Detection error", errors)

    def test_a_broken_layout_returns_an_error_code(self):
        with tempfile.TemporaryDirectory() as folder:
            layout = Path(folder) / "places.json"
            layout.write_text(json.dumps({"parking": "P1"}), encoding="utf-8")
            boxes = Path(folder) / "boxes.json"
            boxes.write_text("[]", encoding="utf-8")
            code, _, errors = self.run_cli(
                ["--layout", str(layout), "--detections", str(boxes)]
            )
        self.assertEqual(code, 2)
        self.assertIn("Layout error", errors)

    def test_annotate_without_an_image_is_refused(self):
        with tempfile.TemporaryDirectory() as folder:
            boxes = Path(folder) / "boxes.json"
            boxes.write_text("[]", encoding="utf-8")
            code, _, errors = self.run_cli(
                [
                    "--layout", str(LAYOUT_PATH),
                    "--detections", str(boxes),
                    "--annotate", str(Path(folder) / "out.jpg"),
                ]
            )
        self.assertEqual(code, 2)
        self.assertIn("--annotate needs --image", errors)


if __name__ == "__main__":
    unittest.main()
