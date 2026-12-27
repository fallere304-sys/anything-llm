"""Cheap GGUF header inspection (architecture, parameter count) without loading weights."""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path


@dataclass
class GGUFInfo:
    arch: str
    name: str
    n_params: int
    file_size: int


def _field_str(reader, key: str) -> str:
    f = reader.fields.get(key)
    if f is None:
        return ""
    try:
        return str(f.contents())
    except AttributeError:  # older gguf versions
        return bytes(f.parts[f.data[0]]).decode("utf-8", "replace")


def read_gguf_info(path: str | Path) -> GGUFInfo:
    """Read architecture/name/param count from a GGUF file (requires the ``gguf`` package)."""
    from gguf import GGUFReader

    reader = GGUFReader(str(path), "r")
    n = 0
    for t in reader.tensors:
        n += int(t.n_elements)
    return GGUFInfo(_field_str(reader, "general.architecture"), _field_str(reader, "general.name"),
                    n, Path(path).stat().st_size)
