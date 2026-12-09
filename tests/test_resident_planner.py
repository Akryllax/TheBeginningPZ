"""Disposable worker launch bounds and map/build provenance guard."""

import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
import pytest
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import resident_planner


def fixture(tmp_path, properties="", game_hash=None):
    target = tmp_path / "world"
    target.mkdir()
    (target / "receipt.json").write_text(json.dumps({"container": "owned"}))
    (target / "scenario.properties").write_text(properties)
    (target / "ipc").mkdir()
    runtime = tmp_path / "artifacts/npc-service-runtime/opt/akr"
    runtime.mkdir(parents=True)
    (runtime / "runtime-manifest.json").write_text("{}")
    if game_hash is not None:
        game = tmp_path / "data/game-files/java/projectzomboid.jar"
        game.parent.mkdir(parents=True)
        game.write_bytes(b"installed")
        root = runtime / "pedestrian-map"
        identity = "a" * 64
        (root / identity).mkdir(parents=True)
        (root / "manifest.pb").write_bytes(b"opaque")
        (root / "summary.json").write_text(json.dumps({"identity": identity}))
        (root / identity / "provenance.json").write_text(json.dumps({"game_jar_sha256": game_hash}))
    return target


@pytest.mark.parametrize(
    "setting",
    [
        "workers=0",
        "workers=9",
        "cache_mb=513",
        "io_threads=3",
        "npc.prefetch.max_running_jobs=3",
        "npc.navigation.workers=1\nnpc.prefetch.max_running_jobs=1",
    ],
)
def test_invalid_limits_do_not_launch(tmp_path, setting):
    properties = "\n".join(
        line if line.startswith("npc.") else "npc.navigation." + line
        for line in setting.splitlines()
    )
    target = fixture(tmp_path, properties)
    with patch.object(
        resident_planner, "_podman", return_value=SimpleNamespace(stdout="id")
    ) as podman:
        with pytest.raises(ValueError):
            resident_planner.start(tmp_path, target, "test")
        assert podman.call_count == 1  # Read-only identity lookup; no exec.


def test_wrong_game_map_does_not_launch(tmp_path):
    target = fixture(tmp_path, game_hash="wrong")
    with patch.object(
        resident_planner, "_podman", return_value=SimpleNamespace(stdout="id")
    ) as podman:
        with pytest.raises(RuntimeError, match="another game build"):
            resident_planner.start(tmp_path, target, "test")
        assert podman.call_count == 1


def test_properties_reach_worker(tmp_path):
    target = fixture(
        tmp_path,
        "npc.navigation.workers=6\nnpc.navigation.io_threads=2\nnpc.prefetch.max_running_jobs=2\n",
        hashlib.sha256(b"installed").hexdigest(),
    )

    def podman(root, *args, **kwargs):
        if args[0] == "exec":
            (target / "ipc/npc.sock").touch()
        return SimpleNamespace(stdout="id")

    with patch.object(resident_planner, "_podman", side_effect=podman) as call:
        resident_planner.start(tmp_path, target, "test")
        command = call.call_args.args
        assert command[command.index("--workers") + 1] == "6"
        assert command[command.index("--map-io-threads") + 1] == "2"
        assert command[command.index("--speculative-jobs") + 1] == "2"
        assert "--pedestrian-map" in command


def test_single_worker_disables_speculation_by_default(tmp_path):
    target = fixture(tmp_path, "npc.navigation.workers=1\n")

    def podman(root, *args, **kwargs):
        if args[0] == "exec":
            (target / "ipc/npc.sock").touch()
        return SimpleNamespace(stdout="id")

    with patch.object(resident_planner, "_podman", side_effect=podman) as call:
        resident_planner.start(tmp_path, target, "test")
        command = call.call_args.args
        assert command[command.index("--speculative-jobs") + 1] == "0"
