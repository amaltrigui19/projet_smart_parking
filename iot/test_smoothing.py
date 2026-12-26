"""
Tests du lissage et de ses réglages (ni caméra, ni modèle, ni broker).

Depuis le dossier iot/ :
    python -m pytest test_smoothing.py -v
"""

import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

import occupation
from occupation import STATE_FREE as FREE
from occupation import STATE_OCCUPIED as OCCUPIED
from occupation import Detection, SpotState
from occupation_config import OccupationConfig, load_config
from smoothing import OccupancySmoother, process_frame

START = datetime(2026, 12, 2, 10, 0, 0, tzinfo=timezone.utc)


def play(smoother, frames, start=0):
    """Joue des images {place: état}, une par seconde ; renvoie [(numéro d'image, changement)]."""
    changes = []
    for index, frame in enumerate(frames, start):
        states = [SpotState(spot, state, 0.0, None) for spot, state in frame.items()]
        changes += [(index, c) for c in smoother.update(states, START + timedelta(seconds=index))]
    return changes


def a1(*states):
    return [{"A1": state} for state in states]


@pytest.fixture
def smoother():
    """A1 est déjà validée libre (images 0 à 2)."""
    s = OccupancySmoother()
    play(s, a1(FREE, FREE, FREE))
    return s


def test_initial_state_needs_three_frames():
    s = OccupancySmoother()
    assert play(s, a1(FREE, FREE)) == []
    assert s.validated_states == {}
    assert play(s, a1(FREE), start=2) == [(2, {"spot": "A1", "state": "free", "since": "2026-12-02T10:00:00Z"})]


@pytest.mark.parametrize("length", [1, 2])
def test_short_flicker_is_ignored(smoother, length):
    assert play(smoother, a1(*[OCCUPIED] * length, FREE, FREE, FREE), start=3) == []
    assert smoother.validated_states == {"A1": FREE}


def test_alternating_states_never_validate(smoother):
    assert play(smoother, a1(*[OCCUPIED, OCCUPIED, FREE] * 5), start=3) == []


def test_three_frames_validate_once_with_the_time_of_the_first(smoother):
    changes = play(smoother, a1(*[OCCUPIED] * 6), start=3)
    assert changes == [(5, {"spot": "A1", "state": "occupied", "since": "2026-12-02T10:00:03Z"})]


def test_spots_are_independent():
    s = OccupancySmoother()
    changes = play(s, [
        {"A1": OCCUPIED, "A2": FREE},
        {"A1": OCCUPIED, "A2": OCCUPIED},
        {"A1": OCCUPIED, "A2": OCCUPIED},
        {"A1": OCCUPIED, "A2": OCCUPIED},
    ])
    assert [(i, c["spot"]) for i, c in changes] == [(2, "A1"), (3, "A2")]


@pytest.mark.parametrize("n", [1, 2, 5])
def test_number_of_frames_is_configurable(n):
    changes = play(OccupancySmoother(n), a1(*[OCCUPIED] * 6))
    assert [i for i, _ in changes] == [n - 1]


@pytest.mark.parametrize("n", [0, -1, 2.5, True, "3"])
def test_invalid_number_of_frames(n):
    with pytest.raises(ValueError):
        OccupancySmoother(n)


def test_missing_spot_restarts_from_zero(smoother):
    changes = play(smoother, [{"A1": OCCUPIED}, {"A1": OCCUPIED}, {}, *a1(OCCUPIED, OCCUPIED)], start=3)
    assert changes == []
    assert play(smoother, a1(OCCUPIED), start=8) == [
        (8, {"spot": "A1", "state": "occupied", "since": "2026-12-02T10:00:06Z"})]


def test_missing_spot_coming_back_unchanged_is_not_a_change(smoother):
    assert play(smoother, [{}, {}, *a1(FREE, FREE, FREE)], start=3) == []


def test_timestamp_needs_a_timezone():
    with pytest.raises(ValueError):
        OccupancySmoother().update([], datetime(2026, 12, 2))


def test_process_frame_uses_occupation_and_the_config():
    layout = occupation.load_layout(Path(__file__).resolve().parent / "places.exemple.json")
    car = [Detection(45, 65, 125, 195, confidence=0.6)]
    for threshold, expected in ((0.5, OCCUPIED), (0.7, FREE)):
        config = OccupationConfig(confidence_threshold=threshold, consecutive_frames=1)
        changes = process_frame(OccupancySmoother(1), car, layout, config, START)
        assert [c["state"] for c in changes] == [expected, FREE, FREE, FREE]


# --- occupation_config.json ---


def test_default_config_is_the_one_of_occupation(tmp_path):
    config = load_config(tmp_path / "absent.json")
    assert config.confidence_threshold == occupation.DEFAULT_CONFIDENCE_THRESHOLD
    assert config.overlap_threshold == occupation.DEFAULT_OVERLAP_THRESHOLD
    assert config.consecutive_frames == 3
    assert config.model == "models/yolo_v2.pt"


def test_partial_config_keeps_the_other_defaults(tmp_path):
    path = tmp_path / "config.json"
    path.write_text(json.dumps({"consecutive_frames": 5}), encoding="utf-8")
    assert load_config(path) == OccupationConfig(consecutive_frames=5)


@pytest.mark.parametrize("data", [
    {"confidence_threshold": 1.5}, {"overlap_threshold": "0.3"}, {"consecutive_frames": 0},
    {"confidence_treshold": 0.5}, [0.4, 0.35, 3], {"model": ""}, {"model": 3},
])
def test_invalid_config_is_rejected(tmp_path, data):
    path = tmp_path / "config.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ValueError):
        load_config(path)


def test_versioned_config_is_valid():
    load_config()


def test_the_model_path_is_relative_to_iot_not_to_the_current_folder(tmp_path):
    iot = Path(occupation.__file__).resolve().parent
    assert OccupationConfig().model_path() == iot / "models" / "yolo_v2.pt"
    ncnn = OccupationConfig(model="exports/yolo_v2_ncnn_model")
    assert ncnn.model_path() == iot / "exports" / "yolo_v2_ncnn_model"
    assert ncnn.model_path(tmp_path) == tmp_path / "exports" / "yolo_v2_ncnn_model"
    absolute = tmp_path / "pi" / "yolo_v2_fp16_ncnn_model"
    assert OccupationConfig(model=str(absolute)).model_path() == absolute


def test_the_model_can_be_set_in_the_file(tmp_path):
    path = tmp_path / "config.json"
    path.write_text(json.dumps({"model": "exports/yolo_v2_ncnn_model"}), encoding="utf-8")
    assert load_config(path).model == "exports/yolo_v2_ncnn_model"
