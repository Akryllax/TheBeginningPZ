"""Run the project-local worker inside its disposable game's security/IPC namespace."""

import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import time


def _podman(root, *args, check=True):
    return subprocess.run(
        [str(root / "scripts/podman-local"), *map(str, args)],
        check=check,
        capture_output=True,
        text=True,
    )


def start(root, target, world):
    receipt = json.loads((target / "receipt.json").read_text())
    container = receipt["container"]
    identity = _podman(root, "inspect", "--format", "{{.Id}}", container).stdout.strip()
    manifest = root / "artifacts/npc-service-runtime/opt/akr/runtime-manifest.json"
    if not manifest.exists():
        raise RuntimeError("Build and bundle the project C++ planner first")
    if (target / "ipc/npc.sock").exists():
        raise RuntimeError("Existing planner socket retained; use a fresh disposable world")
    properties = {}
    for line in (target / "scenario.properties").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith(("#", "!")):
            key, value = line.split("=", 1)
            properties[key.strip()] = value.strip()
    workers = int(properties.get("npc.navigation.workers", "4"))
    cache_mb = int(properties.get("npc.navigation.cache_mb", "64"))
    io_threads = int(properties.get("npc.navigation.io_threads", "1"))
    spec_setting = properties.get("npc.prefetch.max_running_jobs")
    speculative_jobs = int(spec_setting) if spec_setting is not None else min(1, workers - 1)
    if not 1 <= workers <= 8 or not 1 <= cache_mb <= 512 or not 1 <= io_threads <= 2:
        raise ValueError("Navigation worker/cache/I/O configuration is outside its bounded range")
    if speculative_jobs < 0 or speculative_jobs > 2 or speculative_jobs > workers - 1:
        raise ValueError("Speculative worker jobs must be 0..2 and at most workers-1")
    command = [
        "/opt/npc-runtime/lib64/ld-linux-x86-64.so.2",
        "--library-path",
        "/opt/npc-runtime/lib64:/opt/npc-runtime/usr/lib64",
        "/opt/npc-runtime/usr/local/bin/akr-npc-service",
        "--socket",
        "/run/akr/npc.sock",
        "--world",
        world,
        "--rules",
        "/opt/npc-runtime/opt/akr/rules",
        "--workers",
        str(workers),
        "--map-cache-mb",
        str(cache_mb),
        "--map-io-threads",
        str(io_threads),
        "--speculative-jobs",
        str(speculative_jobs),
    ]
    if (manifest.parent / "pedestrian-map/manifest.pb").exists():
        map_root = manifest.parent / "pedestrian-map"
        summary = json.loads((map_root / "summary.json").read_text())
        identity = summary["identity"]
        if len(identity) != 64 or any(c not in "0123456789abcdef" for c in identity):
            raise RuntimeError("Invalid bundled pedestrian map identity")
        provenance = json.loads((map_root / identity / "provenance.json").read_text())
        with (root / "data/game-files/java/projectzomboid.jar").open("rb") as source:
            installed = hashlib.file_digest(source, "sha256").hexdigest()
        if installed != provenance.get("game_jar_sha256"):
            raise RuntimeError("Pedestrian map belongs to another game build; rebake before launch")
        command.extend(["--pedestrian-map", "/opt/npc-runtime/opt/akr/pedestrian-map/manifest.pb"])
    _podman(
        root,
        "exec",
        "-d",
        container,
        "sh",
        "-c",
        'echo $$ > /run/akr/planner.pid; exec "$@" > /run/akr/planner.log 2>&1',
        "planner",
        *command,
    )
    (target / "planner-process.json").write_text(
        json.dumps(
            {
                "container": container,
                "identity": identity,
                "world": world,
                "root": str(root),
                "manifest": json.loads(manifest.read_text()),
            },
            indent=2,
        )
        + "\n"
    )
    deadline = time.monotonic() + 5
    while not (target / "ipc/npc.sock").exists():
        if time.monotonic() > deadline:
            raise RuntimeError("Disposable planner failed to start; inspect ipc/planner.log")
        time.sleep(0.05)


def stop(target):
    receipt = target / "planner-process.json"
    if not receipt.exists():
        return
    data = json.loads(receipt.read_text())
    if (
        "pid" in data
    ):  # Reconcile the earlier host-process experiment without touching other workers.
        try:
            pid = data["pid"]
            same = (
                Path(f"/proc/{pid}/stat").read_text().split()[21] == data["start"]
                and str(Path(f"/proc/{pid}/exe").resolve()).removesuffix(" (deleted)")
                == data["binary"]
            )
            if same:
                os.kill(pid, signal.SIGTERM)
        except (OSError, IndexError):
            pass
        return
    root = Path(data["root"])
    state = _podman(
        root, "inspect", "--format", "{{.Id}} {{.State.Running}}", data["container"], check=False
    )
    if state.returncode or state.stdout.strip() != data["identity"] + " true":
        return
    # Normal stop follows game shutdown, which stops all processes in this namespace.
    # If explicitly asked while it still runs, retain ownership instead of PID guessing.
    raise RuntimeError("Stop the disposable game before its attached planner")
