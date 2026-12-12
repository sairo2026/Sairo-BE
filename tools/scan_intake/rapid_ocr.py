"""Read local PNG paths from standard input and return OCR lines with pixel bounds."""

import hashlib
import json
import math
from pathlib import Path
import sys


MODELS = {
    "Det": ("ppocrv5-det.onnx", "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae"),
    "Rec": ("ppocrv5-rec-ko.onnx", "cd6e2ea50f6943ca7271eb8c56a877a5a90720b7047fe9c41a2e541a25773c9b"),
}


def reply(result):
    print(json.dumps(result, ensure_ascii=True), flush=True)


def reject_network(event, _arguments):
    if event in {"socket.connect", "socket.connect_ex", "socket.getaddrinfo", "socket.sendto"}:
        raise OSError("Network unavailable in local OCR worker")


def verify_models(directory):
    paths = {}
    for stage, (name, expected_digest) in MODELS.items():
        path = directory / name
        with path.open("rb") as file:
            if hashlib.file_digest(file, "sha256").hexdigest() != expected_digest:
                raise ValueError("OCR_LOCAL_MODEL_CHECKSUM")
        paths[f"{stage}.model_path"] = str(path)
    return paths


def read_lines(result):
    if result.boxes is None or result.txts is None:
        return []
    lines = []
    for polygon, text in zip(result.boxes, result.txts, strict=True):
        x, y = zip(*polygon, strict=True)
        left, top = max(0, math.floor(min(x))), max(0, math.floor(min(y)))
        width, height = math.ceil(max(x)) - left, math.ceil(max(y)) - top
        if text.strip() and width > 0 and height > 0:
            lines.append({"text": text, "box": [left, top, width, height], "words": []})
    return lines


def main():
    sys.addaudithook(reject_network)
    try:
        model_paths = verify_models(Path(sys.argv[1]))
    except OSError:
        reply({"error": "OCR_LOCAL_MODELS_MISSING"})
        return 2
    except ValueError:
        reply({"error": "OCR_LOCAL_MODEL_CHECKSUM"})
        return 2

    try:
        import onnxruntime
        from rapidocr import LangRec, ModelType, OCRVersion, RapidOCR
    except ImportError:
        reply({"error": "OCR_LOCAL_DEPENDENCIES_MISSING"})
        return 2

    onnxruntime.disable_telemetry_events()
    engine = RapidOCR(params={
        "Global.use_cls": False,
        "Global.log_level": "error",
        "Det.ocr_version": OCRVersion.PPOCRV5,
        "Det.model_type": ModelType.MOBILE,
        "Rec.ocr_version": OCRVersion.PPOCRV5,
        "Rec.model_type": ModelType.MOBILE,
        "Rec.lang_type": LangRec.KOREAN,
        "EngineConfig.onnxruntime.intra_op_num_threads": 2,
        "EngineConfig.onnxruntime.inter_op_num_threads": 1,
        **model_paths,
    })
    reply({"ready": True})
    for request in sys.stdin:
        try:
            reply({"lines": read_lines(engine(json.loads(request)))})
        except Exception:
            reply({"error": "OCR_ENGINE_FAILED"})
    return 0


if __name__ == "__main__":
    sys.exit(main())
