"""
Sprint 5 — Turn vehicle detections into parking spot states.

This module is the step between the detector and MQTT:

    camera -> YOLO -> [vehicle boxes] -> occupation.py -> [spot states] -> MQTT

It is deliberately independent from YOLO: the public functions take plain bounding
boxes, so they can be unit tested with hand written rectangles, and the detector can
be replaced (v1, v2, NCNN export on the Pi) without touching this file.

For every spot of `places.json` (contract §5.2) the overlap between each vehicle box
and the spot polygon is measured with `shapely`. A spot is `occupied` as soon as one
box overlaps it more than `--overlap-threshold`, and `free` otherwise. The two
thresholds (detection confidence and overlap) are parameters, never hard coded
values: they are calibrated on the mock-up once the model has been trained on real
photographs, which is Maissa's part of this sprint (smoothing and thresholds).

What this module does NOT do, on purpose:
  - no temporal smoothing (sprint 5, Mer-Jeu, Maissa): every call is stateless and
    describes a single frame;
  - no MQTT publishing (sprint 6, Eya, `iot/mqtt_client.py`);
  - no anomaly detection (sprint 8): straddling and forbidden zones come later, but
    `spot_overlaps()` and `forbidden_zone_overlaps()` already expose the raw numbers
    those rules will need.

Usage:
    # states from a detection file (no model needed, used by the tests)
    python occupation.py --layout places.exemple.json --detections boxes.json

    # states from a photograph, running the YOLO model
    python occupation.py --layout places.exemple.json --image photos_test/mock_up.jpg \\
        --model models/yolo_v1.pt --annotate out.jpg

    # other thresholds
    python occupation.py --layout places.exemple.json --detections boxes.json \\
        --confidence 0.5 --overlap-threshold 0.45 --metric spot

Detection file format: a JSON list, either of objects
`[{"x1": 40, "y1": 60, "x2": 130, "y2": 200, "confidence": 0.9}, ...]`
or of plain arrays `[[40, 60, 130, 200, 0.9], ...]` (confidence optional).
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from pathlib import Path

from shapely.geometry import Polygon, box as shapely_box

# --- States, as defined by the MQTT contract (docs/contrats.md §5.1) -----------------
STATE_FREE = "free"
STATE_OCCUPIED = "occupied"

# --- Default thresholds ---------------------------------------------------------------
# Confidence: 0.40 is the best F1 of yolo_v1 on the validation set (see
# models/yolo_v1/README.md). Overlap: 0.35 is a starting point only, to be calibrated on
# the mock-up with real photographs.
DEFAULT_CONFIDENCE_THRESHOLD = 0.40
DEFAULT_OVERLAP_THRESHOLD = 0.35

# --- Overlap metrics -------------------------------------------------------------------
# "min"  intersection / min(box area, spot area)
#        Robust when the car and the spot do not have the same size: a small toy car
#        entirely inside a large spot still scores 1.0. This is the default.
# "spot" intersection / spot area        -> "how much of the spot is covered"
# "box"  intersection / box area         -> "how much of the car is inside the spot"
# "iou"  intersection / union            -> strictest, both shapes must match
METRICS = ("min", "spot", "box", "iou")
DEFAULT_METRIC = "min"

VALID_SPOT_TYPES = ("standard", "accessible", "electric")


@dataclass(frozen=True)
class Detection:
    """One vehicle bounding box, in pixels, in the camera image."""

    x1: float
    y1: float
    x2: float
    y2: float
    confidence: float = 1.0

    @property
    def polygon(self) -> Polygon:
        return shapely_box(
            min(self.x1, self.x2),
            min(self.y1, self.y2),
            max(self.x1, self.x2),
            max(self.y1, self.y2),
        )


@dataclass(frozen=True)
class Spot:
    """One parking spot, as described by places.json (contract §5.2)."""

    id: str
    polygon: Polygon
    type: str = "standard"
    max_duration_min: int | None = None


@dataclass(frozen=True)
class Zone:
    """One forbidden zone (aisle, exit), used by the sprint 8 anomaly rules."""

    id: str
    polygon: Polygon


@dataclass(frozen=True)
class Layout:
    """The whole places.json file, parsed and validated."""

    parking: str
    resolution: tuple[int, int]
    spots: list[Spot]
    forbidden_zones: list[Zone]

    def spot(self, spot_id: str) -> Spot:
        for spot in self.spots:
            if spot.id == spot_id:
                return spot
        raise KeyError(f"Unknown spot: {spot_id}")


@dataclass(frozen=True)
class SpotState:
    """The state of one spot for one frame."""

    spot_id: str
    state: str
    overlap: float
    detection_index: int | None

    @property
    def occupied(self) -> bool:
        return self.state == STATE_OCCUPIED


# --- Reading the layout ------------------------------------------------------------------


def _parse_polygon(points, where: str) -> Polygon:
    """Build a shapely polygon from a list of [x, y] points, and reject broken shapes."""
    if not isinstance(points, list) or len(points) < 3:
        raise ValueError(f"{where}: a polygon needs at least 3 points, got {points!r}")
    for point in points:
        if not isinstance(point, (list, tuple)) or len(point) != 2:
            raise ValueError(f"{where}: a point must be [x, y], got {point!r}")
        if not all(isinstance(value, (int, float)) for value in point):
            raise ValueError(f"{where}: coordinates must be numbers, got {point!r}")

    polygon = Polygon([(float(x), float(y)) for x, y in points])
    if not polygon.is_valid:
        # Self crossing outline, usually vertices clicked in the wrong order in the
        # calibration tool.
        raise ValueError(f"{where}: invalid polygon (edges cross each other)")
    if polygon.area <= 0:
        raise ValueError(f"{where}: polygon has no area")
    return polygon


def parse_layout(data: dict, *, strict: bool = True) -> Layout:
    """Validate a places.json payload and return a Layout.

    With strict=True, spot types outside the contract and polygons that fall outside the
    declared resolution raise an error instead of passing silently.
    """
    if not isinstance(data, dict):
        raise ValueError("places.json must contain a JSON object")

    parking = data.get("parking")
    if not isinstance(parking, str) or not parking:
        raise ValueError("places.json: missing 'parking' identifier")

    resolution = data.get("resolution")
    if (
        not isinstance(resolution, (list, tuple))
        or len(resolution) != 2
        or not all(isinstance(value, int) and value > 0 for value in resolution)
    ):
        raise ValueError("places.json: 'resolution' must be [width, height] in pixels")
    width, height = int(resolution[0]), int(resolution[1])

    raw_spots = data.get("spots")
    if not isinstance(raw_spots, list) or not raw_spots:
        raise ValueError("places.json: 'spots' must be a non-empty list")

    spots: list[Spot] = []
    seen_ids: set[str] = set()
    for index, raw in enumerate(raw_spots):
        where = f"spots[{index}]"
        if not isinstance(raw, dict):
            raise ValueError(f"{where}: must be an object")
        spot_id = raw.get("id")
        if not isinstance(spot_id, str) or not spot_id:
            raise ValueError(f"{where}: missing 'id'")
        if spot_id in seen_ids:
            raise ValueError(f"{where}: duplicate spot id {spot_id!r}")
        seen_ids.add(spot_id)

        spot_type = raw.get("type", "standard")
        if strict and spot_type not in VALID_SPOT_TYPES:
            raise ValueError(
                f"{where}: unknown type {spot_type!r}, expected one of {VALID_SPOT_TYPES}"
            )

        polygon = _parse_polygon(raw.get("polygon"), f"{where} ({spot_id})")
        if strict:
            min_x, min_y, max_x, max_y = polygon.bounds
            if min_x < 0 or min_y < 0 or max_x > width or max_y > height:
                raise ValueError(
                    f"{where} ({spot_id}): polygon falls outside the {width}x{height} image"
                )

        spots.append(
            Spot(
                id=spot_id,
                polygon=polygon,
                type=spot_type,
                max_duration_min=raw.get("max_duration_min"),
            )
        )

    zones: list[Zone] = []
    for index, raw in enumerate(data.get("forbidden_zones", []) or []):
        where = f"forbidden_zones[{index}]"
        if not isinstance(raw, dict):
            raise ValueError(f"{where}: must be an object")
        zone_id = raw.get("id")
        if not isinstance(zone_id, str) or not zone_id:
            raise ValueError(f"{where}: missing 'id'")
        zones.append(Zone(id=zone_id, polygon=_parse_polygon(raw.get("polygon"), where)))

    return Layout(
        parking=parking, resolution=(width, height), spots=spots, forbidden_zones=zones
    )


def load_layout(path: str | Path, *, strict: bool = True) -> Layout:
    """Read and validate a places.json file."""
    path = Path(path)
    with path.open(encoding="utf-8") as handle:
        return parse_layout(json.load(handle), strict=strict)


# --- Reading detections --------------------------------------------------------------------


def parse_detections(data) -> list[Detection]:
    """Accept a list of objects or a list of [x1, y1, x2, y2, confidence] arrays."""
    if not isinstance(data, list):
        raise ValueError("the detection file must contain a JSON list")

    detections: list[Detection] = []
    for index, raw in enumerate(data):
        where = f"detections[{index}]"
        if isinstance(raw, dict):
            try:
                detections.append(
                    Detection(
                        x1=float(raw["x1"]),
                        y1=float(raw["y1"]),
                        x2=float(raw["x2"]),
                        y2=float(raw["y2"]),
                        confidence=float(raw.get("confidence", 1.0)),
                    )
                )
            except KeyError as error:
                raise ValueError(f"{where}: missing field {error}") from error
        elif isinstance(raw, (list, tuple)) and len(raw) in (4, 5):
            values = [float(value) for value in raw]
            confidence = values[4] if len(values) == 5 else 1.0
            detections.append(Detection(*values[:4], confidence=confidence))
        else:
            raise ValueError(f"{where}: expected an object or [x1, y1, x2, y2, confidence]")
    return detections


def load_detections(path: str | Path) -> list[Detection]:
    with Path(path).open(encoding="utf-8") as handle:
        return parse_detections(json.load(handle))


def detections_from_yolo(result, class_id: int | None = 0) -> list[Detection]:
    """Convert one ultralytics Result into Detection objects.

    `class_id=None` keeps every class; the model of this project has a single class
    (`car`, id 0). Ultralytics is imported by the caller, never by this module, so the
    tests run without it.
    """
    detections: list[Detection] = []
    boxes = getattr(result, "boxes", None)
    if boxes is None:
        return detections
    for box in boxes:
        if class_id is not None and int(box.cls[0]) != class_id:
            continue
        x1, y1, x2, y2 = (float(value) for value in box.xyxy[0])
        detections.append(Detection(x1, y1, x2, y2, confidence=float(box.conf[0])))
    return detections


# --- The computation itself ----------------------------------------------------------------


def overlap_ratio(detection: Detection, polygon: Polygon, metric: str = DEFAULT_METRIC) -> float:
    """How much a vehicle box and a polygon overlap, between 0.0 and 1.0."""
    if metric not in METRICS:
        raise ValueError(f"Unknown metric {metric!r}, expected one of {METRICS}")

    box_polygon = detection.polygon
    intersection = box_polygon.intersection(polygon).area
    if intersection <= 0:
        return 0.0

    if metric == "min":
        denominator = min(box_polygon.area, polygon.area)
    elif metric == "spot":
        denominator = polygon.area
    elif metric == "box":
        denominator = box_polygon.area
    else:  # iou
        denominator = box_polygon.union(polygon).area

    if denominator <= 0:
        return 0.0
    return min(1.0, intersection / denominator)


def spot_overlaps(
    detections: list[Detection],
    spot: Spot,
    *,
    metric: str = DEFAULT_METRIC,
) -> list[float]:
    """Overlap of every detection with one spot, in the order of `detections`."""
    return [overlap_ratio(detection, spot.polygon, metric) for detection in detections]


def forbidden_zone_overlaps(
    detections: list[Detection],
    zone: Zone,
    *,
    metric: str = DEFAULT_METRIC,
) -> list[float]:
    """Overlap of every detection with one forbidden zone (used by sprint 8)."""
    return [overlap_ratio(detection, zone.polygon, metric) for detection in detections]


def filter_by_confidence(
    detections: list[Detection],
    confidence_threshold: float = DEFAULT_CONFIDENCE_THRESHOLD,
) -> list[Detection]:
    """Drop the detections the model is not confident enough about."""
    return [
        detection for detection in detections if detection.confidence >= confidence_threshold
    ]


def compute_spot_states(
    detections: list[Detection],
    layout: Layout,
    *,
    overlap_threshold: float = DEFAULT_OVERLAP_THRESHOLD,
    confidence_threshold: float = DEFAULT_CONFIDENCE_THRESHOLD,
    metric: str = DEFAULT_METRIC,
    filter_confidence: bool = True,
) -> list[SpotState]:
    """State of every spot of the layout, for one frame.

    Each spot keeps its best overlap, so a car parked across two spots marks both of
    them as occupied. That is wanted: the sprint 8 straddling rule reads exactly this
    signature (one box, two spots above the threshold).

    `detection_index` refers to the list given as argument, not to the filtered one, so
    the caller can always point back at the box that occupies a spot.
    """
    if not 0.0 <= overlap_threshold <= 1.0:
        raise ValueError("overlap_threshold must be between 0.0 and 1.0")
    if not 0.0 <= confidence_threshold <= 1.0:
        raise ValueError("confidence_threshold must be between 0.0 and 1.0")

    kept = [
        (index, detection)
        for index, detection in enumerate(detections)
        if not filter_confidence or detection.confidence >= confidence_threshold
    ]

    states: list[SpotState] = []
    for spot in layout.spots:
        best_overlap = 0.0
        best_index: int | None = None
        for index, detection in kept:
            overlap = overlap_ratio(detection, spot.polygon, metric)
            if overlap > best_overlap:
                best_overlap, best_index = overlap, index

        occupied = best_overlap >= overlap_threshold and best_overlap > 0.0
        states.append(
            SpotState(
                spot_id=spot.id,
                state=STATE_OCCUPIED if occupied else STATE_FREE,
                overlap=best_overlap,
                detection_index=best_index if occupied else None,
            )
        )
    return states


def summarise(states: list[SpotState]) -> dict:
    """Counts used by the operator dashboard: total, free, occupied."""
    occupied = sum(1 for state in states if state.occupied)
    return {"total": len(states), "occupied": occupied, "free": len(states) - occupied}


# --- Command line -------------------------------------------------------------------------


def _detections_from_image(image_path: Path, model_path: Path, confidence: float):
    """Run the YOLO model on one image. Ultralytics is imported here only."""
    try:
        from ultralytics import YOLO
    except ImportError as error:  # pragma: no cover - depends on the environment
        raise SystemExit(
            "ultralytics is not installed: pip install -r iot/requirements.txt"
        ) from error

    model = YOLO(str(model_path))
    results = model.predict(source=str(image_path), conf=confidence, verbose=False)
    if not results:
        return []
    return detections_from_yolo(results[0])


def _annotate(image_path: Path, output_path: Path, layout: Layout, detections, states) -> None:
    """Write a control image: spots in green/red, vehicle boxes in blue."""
    try:
        import cv2
        import numpy as np
    except ImportError as error:  # pragma: no cover - depends on the environment
        raise SystemExit("opencv-python is needed for --annotate") from error

    image = cv2.imread(str(image_path))
    if image is None:
        raise SystemExit(f"Cannot read the image: {image_path}")

    by_id = {state.spot_id: state for state in states}
    for spot in layout.spots:
        state = by_id[spot.id]
        colour = (0, 0, 255) if state.occupied else (0, 180, 0)
        points = np.array(list(spot.polygon.exterior.coords), dtype=np.int32)
        cv2.polylines(image, [points], isClosed=True, color=colour, thickness=2)
        x, y = points[0]
        cv2.putText(
            image,
            f"{spot.id} {state.overlap:.2f}",
            (int(x), max(12, int(y) - 6)),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.5,
            colour,
            1,
            cv2.LINE_AA,
        )

    for zone in layout.forbidden_zones:
        points = np.array(list(zone.polygon.exterior.coords), dtype=np.int32)
        cv2.polylines(image, [points], isClosed=True, color=(0, 140, 255), thickness=1)

    for detection in detections:
        cv2.rectangle(
            image,
            (int(detection.x1), int(detection.y1)),
            (int(detection.x2), int(detection.y2)),
            (255, 0, 0),
            1,
        )

    output_path.parent.mkdir(parents=True, exist_ok=True)
    cv2.imwrite(str(output_path), image)


def build_parser() -> argparse.ArgumentParser:
    here = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[1])
    parser.add_argument(
        "--layout",
        type=Path,
        default=here / "places.exemple.json",
        help="places.json file describing the spots (contract §5.2)",
    )
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--detections", type=Path, help="JSON file of vehicle boxes")
    source.add_argument("--image", type=Path, help="photograph to run the model on")
    parser.add_argument(
        "--model",
        type=Path,
        default=here / "models" / "yolo_v1.pt",
        help="YOLO weights, used with --image",
    )
    parser.add_argument(
        "--confidence",
        type=float,
        default=DEFAULT_CONFIDENCE_THRESHOLD,
        help=f"detection confidence threshold (default {DEFAULT_CONFIDENCE_THRESHOLD})",
    )
    parser.add_argument(
        "--overlap-threshold",
        type=float,
        default=DEFAULT_OVERLAP_THRESHOLD,
        help=f"overlap above which a spot is occupied (default {DEFAULT_OVERLAP_THRESHOLD})",
    )
    parser.add_argument(
        "--metric",
        choices=METRICS,
        default=DEFAULT_METRIC,
        help=f"how the overlap is measured (default {DEFAULT_METRIC})",
    )
    parser.add_argument(
        "--annotate", type=Path, help="write a control image (needs --image)"
    )
    parser.add_argument("--json", action="store_true", help="print the states as JSON")
    parser.add_argument(
        "--no-strict",
        action="store_true",
        help="accept unknown spot types and polygons outside the image",
    )
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)

    try:
        layout = load_layout(args.layout, strict=not args.no_strict)
    except (OSError, ValueError, json.JSONDecodeError) as error:
        print(f"Layout error: {error}", file=sys.stderr)
        return 2

    if args.detections:
        try:
            detections = load_detections(args.detections)
        except (OSError, ValueError, json.JSONDecodeError) as error:
            print(f"Detection error: {error}", file=sys.stderr)
            return 2
    else:
        detections = _detections_from_image(args.image, args.model, args.confidence)

    states = compute_spot_states(
        detections,
        layout,
        overlap_threshold=args.overlap_threshold,
        confidence_threshold=args.confidence,
        metric=args.metric,
    )
    counts = summarise(states)

    if args.json:
        print(
            json.dumps(
                {
                    "parking": layout.parking,
                    "counts": counts,
                    "spots": [
                        {
                            "spot": state.spot_id,
                            "state": state.state,
                            "overlap": round(state.overlap, 3),
                        }
                        for state in states
                    ],
                },
                indent=2,
            )
        )
    else:
        print(f"{layout.parking} — {len(detections)} detection(s), metric {args.metric}, "
              f"confidence >= {args.confidence}, overlap >= {args.overlap_threshold}")
        print(f"{'spot':<8}{'state':<12}{'overlap':>8}  box")
        for state in states:
            box = "-" if state.detection_index is None else f"#{state.detection_index}"
            print(f"{state.spot_id:<8}{state.state:<12}{state.overlap:>8.3f}  {box}")
        print(f"\n{counts['free']} free / {counts['occupied']} occupied "
              f"(of {counts['total']})")

    if args.annotate:
        if not args.image:
            print("--annotate needs --image", file=sys.stderr)
            return 2
        _annotate(args.image, args.annotate, layout, detections, states)
        print(f"Control image written: {args.annotate}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
