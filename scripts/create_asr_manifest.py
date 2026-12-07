#!/usr/bin/env python3
"""Create a SHA-256 manifest for the pinned Rioplatense Zipformer model."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

FILES = (
    "encoder.int8.onnx",
    "decoder.int8.onnx",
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

    base = (
        "https://huggingface.co/surus-ai/"
        "zipformer-30m-es-rioplatense-streaming/resolve/"
        + args.revision
    )
    manifest = {
        "modelId": "surus-ai/zipformer-30m-es-rioplatense-streaming",
        "revision": args.revision,
        "language": "es-AR",
        "sampleRate": 16000,
        "featureDim": 80,
        "files": [],
    }

    for name in FILES:
        path = args.model_dir / name
        if not path.is_file() or path.stat().st_size == 0:
            raise SystemExit(f"Missing model file: {path}")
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
            {"name": f["name"], "sizeBytes": f["sizeBytes"], "sha256": f["sha256"]}
            for f in manifest["files"]
        ],
    }, indent=2))

if __name__ == "__main__":
    main()
