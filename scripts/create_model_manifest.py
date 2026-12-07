#!/usr/bin/env python3
"""Create a pinned SHA-256 manifest for model files downloaded by CI."""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path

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
    parser.add_argument("--model-id", required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--language", default="")
    parser.add_argument("--sample-rate", type=int, default=0)
    parser.add_argument("--file", action="append", required=True,
                        help="Local filename or local-filename=remote-filename")
    args = parser.parse_args()

    manifest = {
        "modelId": args.model_id,
        "revision": args.revision,
        "language": args.language,
        "files": [],
    }
    if args.sample_rate:
        manifest["sampleRate"] = args.sample_rate

    for spec in args.file:
        local_name, separator, remote_name = spec.partition("=")
        if not separator:
            remote_name = local_name
        path = args.model_dir / local_name
        if not path.is_file() or path.stat().st_size == 0:
            raise SystemExit(f"Missing or empty model file: {path}")
        manifest["files"].append({
            "name": local_name,
            "url": f"{args.base_url.rstrip('/')}/{remote_name}",
            "sizeBytes": path.stat().st_size,
            "sha256": sha256(path),
        })

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "modelId": manifest["modelId"],
        "revision": manifest["revision"],
        "files": [{"name": f["name"], "sizeBytes": f["sizeBytes"], "sha256": f["sha256"]}
                  for f in manifest["files"]],
    }, indent=2))

if __name__ == "__main__":
    main()
