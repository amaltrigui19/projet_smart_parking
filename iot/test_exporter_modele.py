"""
Tests de exporter_modele.py (sprint 7) : arguments, noms et chemins des exports, données de calibration.
Aucun vrai export (trop long) et aucun modèle chargé : ultralytics n'est pas importé ici.

    cd iot
    python -m pytest test_exporter_modele.py -v
"""

import sys
from pathlib import Path

import pytest
import yaml

import exporter_modele as ex


def test_default_arguments():
    args = ex.construire_parser().parse_args([])
    assert args.model == ex.IOT / "models" / "yolo_v2.pt"
    assert args.format == "ncnn"
    assert args.imgsz == 640
    assert not args.half and not args.int8 and not args.verifier
    assert args.sortie == ex.IOT / "exports"


def test_exports_go_outside_the_models_folder():
    assert ex.EXPORTS.parent == ex.IOT
    assert ex.EXPORTS != ex.IOT / "models"


def test_half_and_int8_exclude_each_other_on_the_command_line(capsys):
    with pytest.raises(SystemExit):
        ex.construire_parser().parse_args(["--half", "--int8"])


def test_unknown_format_is_refused_by_the_parser():
    with pytest.raises(SystemExit):
        ex.construire_parser().parse_args(["--format", "onnx"])


@pytest.mark.parametrize("fmt, half, int8, expected", [
    ("ncnn", False, False, "yolo_v2_ncnn_model"),
    ("ncnn", True, False, "yolo_v2_fp16_ncnn_model"),
    ("tflite", False, False, "yolo_v2_float32.tflite"),
    ("tflite", True, False, "yolo_v2_float16.tflite"),
    ("tflite", False, True, "yolo_v2_int8.tflite"),
])
def test_export_names(fmt, half, int8, expected):
    assert ex.nom_export(Path("iot/models/yolo_v2.pt"), fmt, half, int8) == expected


def test_ncnn_names_keep_the_suffix_ultralytics_looks_for():
    for half in (False, True):
        assert ex.nom_export(Path("yolo_v2.pt"), "ncnn", half).endswith("_ncnn_model")


@pytest.mark.parametrize("fmt, half, int8, imgsz", [
    ("onnx", False, False, 640),     # format non proposé
    ("tflite", True, True, 640),     # deux précisions
    ("ncnn", False, True, 640),      # int8 : TFLite seulement
    ("ncnn", False, False, 600),     # pas un multiple de 32
    ("ncnn", False, False, 0),
])
def test_invalid_options(fmt, half, int8, imgsz):
    with pytest.raises(ValueError):
        ex.verifier_options(fmt, half, int8, imgsz)


@pytest.mark.parametrize("fmt, half, int8, imgsz", [
    ("ncnn", False, False, 640), ("ncnn", True, False, 320), ("tflite", False, True, 640),
])
def test_valid_options(fmt, half, int8, imgsz):
    ex.verifier_options(fmt, half, int8, imgsz)


def test_main_refuses_bad_options_without_exporting(capsys):
    assert ex.main(["--format", "ncnn", "--int8"]) == 2
    assert "--int8" in capsys.readouterr().err
    assert ex.main(["--imgsz", "500"]) == 2


def test_missing_model_is_reported_before_loading_ultralytics(tmp_path, capsys):
    already_loaded = "ultralytics" in sys.modules
    assert ex.main(["--model", str(tmp_path / "absent.pt"), "--sortie", str(tmp_path / "exports")]) == 2
    assert "introuvable" in capsys.readouterr().err
    if not already_loaded:
        assert "ultralytics" not in sys.modules
    assert not (tmp_path / "exports").exists()


def test_models_to_compare_are_the_pt_then_its_exports(tmp_path):
    pt = tmp_path / "yolo_v2.pt"
    pt.write_bytes(b"")
    (tmp_path / "yolo_v2_ncnn_model").mkdir()
    (tmp_path / "yolo_v2_fp16_ncnn_model").mkdir()
    (tmp_path / "yolo_v2_float32.tflite").write_bytes(b"")
    (tmp_path / "yolo_v1_ncnn_model").mkdir()        # un autre modèle : ignoré
    (tmp_path / "yolo_v2_notes.txt").write_text("")  # ni NCNN ni TFLite : ignoré
    names = [p.name for p in ex.modeles_a_comparer(pt, tmp_path)]
    assert names == ["yolo_v2.pt", "yolo_v2_float32.tflite", "yolo_v2_fp16_ncnn_model", "yolo_v2_ncnn_model"]


def test_int8_calibration_uses_the_training_images_never_the_validation(tmp_path):
    dataset = tmp_path / "dataset"
    dataset.mkdir()
    data = dataset / "data.yaml"
    data.write_text(yaml.safe_dump({"train": "entrainement/images", "val": "validation/images",
                                    "test": "test/images", "nc": 1, "names": ["voiture"]}), encoding="utf-8")
    calib = yaml.safe_load(ex.data_calibration(data, tmp_path).read_text(encoding="utf-8"))
    assert calib["val"] == "entrainement/images"
    assert "test" not in calib
    assert Path(calib["path"]) == dataset.resolve()
    assert calib["names"] == ["voiture"]


def test_size_of_a_folder_or_a_file(tmp_path):
    folder = tmp_path / "m_ncnn_model"
    folder.mkdir()
    (folder / "model.ncnn.bin").write_bytes(b"x" * 1_500_000)
    (folder / "model.ncnn.param").write_bytes(b"x" * 500_000)
    assert ex.taille_mo(folder) == pytest.approx(2.0)
    assert ex.taille_mo(folder / "model.ncnn.bin") == pytest.approx(1.5)
