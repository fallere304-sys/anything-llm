"""Fetch llama.cpp converter scripts + Windows binaries into vendor/llama.cpp (build time).

Usage: python scripts/fetch_vendor.py [--tag bXXXX] [--dest vendor/llama.cpp] [--no-binaries]
Without --tag the latest GitHub release is used. Needs only urllib (set GITHUB_TOKEN to avoid rate limits).
"""
from __future__ import annotations

import argparse
import io
import json
import os
import re
import shutil
import urllib.request
import zipfile
from pathlib import Path

API = "https://api.github.com/repos/ggml-org/llama.cpp/releases"
SRC_KEEP = re.compile(r"^(convert_hf_to_gguf\.py|convert_lora_to_gguf\.py|LICENSE|conversion/.+|gguf-py/gguf/.+)$")


def _get(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "jp-finetune-build"})
    if os.environ.get("GITHUB_TOKEN") and "api.github.com" in url:
        req.add_header("Authorization", "Bearer " + os.environ["GITHUB_TOKEN"])
    with urllib.request.urlopen(req, timeout=300) as r:
        return r.read()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag")
    ap.add_argument("--dest", default=str(Path(__file__).resolve().parent.parent / "vendor" / "llama.cpp"))
    ap.add_argument("--no-binaries", action="store_true")
    a = ap.parse_args()
    dest = Path(a.dest)
    rel = json.loads(_get(f"{API}/tags/{a.tag}" if a.tag else f"{API}/latest"))
    tag = rel["tag_name"]
    print("llama.cpp tag:", tag)
    shutil.rmtree(dest, ignore_errors=True)
    dest.mkdir(parents=True)

    src = zipfile.ZipFile(io.BytesIO(_get(f"https://github.com/ggml-org/llama.cpp/archive/refs/tags/{tag}.zip")))
    for name in src.namelist():
        rel_name = name.split("/", 1)[1] if "/" in name else ""
        if rel_name and not name.endswith("/") and SRC_KEEP.match(rel_name):
            out = dest / rel_name
            out.parent.mkdir(parents=True, exist_ok=True)
            out.write_bytes(src.read(name))
    if not a.no_binaries:
        asset = next(x for x in rel["assets"] if re.search(r"bin-win-cpu-x64\.zip$", x["name"]))
        z = zipfile.ZipFile(io.BytesIO(_get(asset["browser_download_url"])))
        (dest / "bin").mkdir()
        z.extractall(dest / "bin")
        if not (dest / "bin" / "llama-quantize.exe").exists():
            raise SystemExit("llama-quantize.exe not found in release asset " + asset["name"])
    (dest / "TAG.txt").write_text(tag + "\n")
    print("vendor ready:", dest)


if __name__ == "__main__":
    main()
