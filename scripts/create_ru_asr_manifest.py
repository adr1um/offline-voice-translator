#!/usr/bin/env python3
"""Create a SHA-256 manifest for the pinned Russian sherpa-onnx model."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

MODEL_ID = "csukuangfj/sherpa-onnx-zipformer-ru-int8-2025-04-20"
FILES = (
    "encoder.int8.onnx",
    "decoder.onnx",
    "joiner.int8.onnx",
    "tokens.txt",
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--revision", required=True)
    args = parser.parse_args()

    base = f"https://huggingface.co/{MODEL_ID}/resolve/{args.revision}"
    manifest = {
        "modelId": MODEL_ID,
        "revision": args.revision,
        "language": "ru-RU",
        "sampleRate": 16000,
        "featureDim": 80,
        "files": [],
    }

    for name in FILES:
        path = args.model_dir / name
        if not path.is_file() or path.stat().st_size == 0:
            raise SystemExit(f"Missing Russian ASR file: {path}")
        manifest["files"].append({
            "name": name,
            "url": f"{base}/{name}",
            "sha256": sha256(path),
            "sizeBytes": path.stat().st_size,
        })

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(json.dumps({
        "modelId": manifest["modelId"],
        "revision": manifest["revision"],
        "files": [
            {"name": item["name"], "sizeBytes": item["sizeBytes"], "sha256": item["sha256"]}
            for item in manifest["files"]
        ],
    }, indent=2))


if __name__ == "__main__":
    main()
