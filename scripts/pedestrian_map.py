"""Bake private, immutable pedestrian chunks from installed original map files.

Tile bytes: flags (known=1, walkable=2), north boundary, west boundary, reserved.
Boundaries: blocked=0, walk=1, door=2, window=3, low fence=4, high wall=5.
The worker proposes routes only: saved/live geometry must be checked by the game.
"""

from __future__ import annotations
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
from collections import Counter

ROOT = Path(__file__).resolve().parents[1]
from scenario_roads import RoadSurface, tile_properties  # noqa: E402
from scenario_navigation import source_identity  # noqa: E402

BOUNDS = (10400, 9400, 11200, 10752)
LAYER = "pedestrian-ground-v1"


def protocol():
    """Generate bindings with the pinned project compiler, outside source directories."""
    output = ROOT / "artifacts/pedestrian-map/protocol"
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            str(ROOT / ".tooling/agent/protoc/bin/protoc"),
            f"--proto_path={ROOT / 'protocol'}",
            f"--python_out={output}",
            str(ROOT / "protocol/npc_control.proto"),
        ],
        check=True,
    )
    spec = importlib.util.spec_from_file_location(
        "pedestrian_protocol", output / "npc_control_pb2.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def classify(names, properties):
    """Conservative ground classification; absence of known floor remains unknown."""
    if not names or any(name not in properties for name in names):
        return bytes(4)
    props = [properties[name] for name in names]
    flags = {key for row in props for key in row}
    floor = "solidfloor" in flags
    solid = bool(flags & {"solid", "solidtrans", "water", "WallSE"})
    if not floor:
        return bytes(4)

    def boundary(axis):
        # Opening/door sprites override a wall boundary on the same square.
        if flags & {f"door{axis}", f"DoorWall{axis}", f"DoorWall{axis}Trans", f"doorFr{axis}"}:
            return 2
        if flags & {f"Window{axis}", f"window{axis}"}:
            return 3
        if f"Hoppable{axis}" in flags:
            return 4
        # IsoWorld expands semantic tile flags into collideN/collideW at load time.
        # Text companions do not contain those synthesized flags.
        if flags & {
            f"Wall{axis}",
            f"Wall{axis}Trans",
            "WallNW",
            "WallNWTrans",
            f"TallHoppable{axis}",
            f"UnbreakableWindow{axis}",
        }:
            return 5
        if f"collide{axis}" in flags:
            return 0
        return 1

    return bytes((1 if solid else 3, boundary("N"), boundary("W"), 0))


def bake(output=None, bounds=BOUNDS):
    """Publish manifest last; interrupted bakes never replace the active generation."""
    pb = protocol()
    output = Path(output or ROOT / "artifacts/pedestrian-map/data")
    source = ROOT / "data/game-files/media/maps/Muldraugh, KY"
    definitions = ROOT / "data/game-files/media/newtiledefinitions.tiles.txt"
    supplements = sorted((ROOT / "data/game-files/media").glob("*.tiles.txt"))
    supplements = [p for p in supplements if p != definitions]
    _, provenance = source_identity(source, definitions, bounds, supplements)
    provenance["game_jar_sha256"] = hashlib.file_digest(
        (ROOT / "data/game-files/java/projectzomboid.jar").open("rb"), "sha256"
    ).hexdigest()
    provenance.update(
        layer=LAYER, baker_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
    )
    identity = hashlib.sha256(json.dumps(provenance, sort_keys=True).encode()).hexdigest()
    generation = output / identity
    generation.mkdir(parents=True, exist_ok=True)
    surface = RoadSurface(
        source,
        ROOT / ".tooling/pedestrian-map",
        definitions,
        [p for p in supplements if ".patch." not in p.name],
    )
    # Exact 42.21 IsoWorld.LoadTileDefinitions: patches amend an existing sprite,
    # they do not replace its property container or create missing sprites.
    for patch in (p for p in supplements if ".patch." in p.name):
        for name, additions in tile_properties(patch.read_text()).items():
            if name in surface.properties:
                surface.properties[name].update(additions)
    manifest = pb.NavigationManifest(
        schema=1,
        identity=identity,
        layer=LAYER,
        chunk_size=256,
        min_x=bounds[0],
        min_y=bounds[1],
        max_x=bounds[2],
        max_y=bounds[3],
    )
    counts = Counter()
    for cx in range(bounds[0] // 256, (bounds[2] - 1) // 256 + 1):
        for cy in range(bounds[1] // 256, (bounds[3] - 1) // 256 + 1):
            data = bytearray(256 * 256 * 4)
            for (x, y), names in surface.cell(cx, cy).items():
                if bounds[0] <= cx * 256 + x < bounds[2] and bounds[1] <= cy * 256 + y < bounds[3]:
                    value = classify(names, surface.properties)
                    at = (y * 256 + x) * 4
                    data[at : at + 4] = value
                    counts[value[0]] += 1
            name = f"{cx}_{cy}_0.nav"
            destination = generation / name
            temporary = destination.with_suffix(".pending")
            temporary.write_bytes(data)
            temporary.replace(destination)
            manifest.chunks.add(
                x=cx,
                y=cy,
                z=0,
                file=f"{identity}/{name}",
                sha256=hashlib.sha256(data).hexdigest(),
                bytes=len(data),
            )
    (generation / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    temporary = output / "manifest.pending"
    temporary.write_bytes(manifest.SerializeToString())
    temporary.replace(output / "manifest.pb")
    summary = {
        "identity": identity,
        "chunks": len(manifest.chunks),
        "tiles": dict(counts),
        "bounds": bounds,
        "manifest": str(output / "manifest.pb"),
        "limitations": [
            "original ground map only",
            "native validation required",
            "windows, fences, walls and stairs are not executable",
        ],
    }
    (output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary, indent=2))
    return summary


if __name__ == "__main__":
    venv = ROOT / ".tooling/venv/bin/python"
    if Path(sys.prefix).resolve() != venv.parent.parent.resolve():
        os.execv(str(venv), [str(venv), __file__, *sys.argv[1:]])
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    bake(args.output)
