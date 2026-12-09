#!/usr/bin/env python3
"""Real multiplexed pedestrian queries, control acknowledgements and worker-count measurements."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
VENV = ROOT / ".tooling/venv"
if Path(sys.prefix).resolve() != VENV.resolve():
    os.execv(str(VENV / "bin/python"), [str(VENV / "bin/python"), __file__, *sys.argv[1:]])
from wire_test import pb, envelope, packed, receive, observation  # noqa: E402


def fixture(root):
    m = pb.NavigationManifest(
        schema=1,
        identity="a" * 64,
        layer="pedestrian-ground-v1",
        chunk_size=256,
        min_x=0,
        min_y=0,
        max_x=1024,
        max_y=512,
    )
    for x in range(4):
        for y in range(2):
            data = bytes((3, 1, 1, 0)) * 256 * 256
            name = f"{x}_{y}.nav"
            (root / name).write_bytes(data)
            m.chunks.add(
                x=x, y=y, z=0, file=name, sha256=hashlib.sha256(data).hexdigest(), bytes=len(data)
            )
    (root / "manifest.pb").write_bytes(m.SerializeToString())


def run(binary):
    parent = ROOT / "artifacts/streaming-wire"
    parent.mkdir(parents=True, exist_ok=True)
    evidence = []
    with tempfile.TemporaryDirectory(dir=parent, prefix="map-") as data:
        root = Path(data)
        fixture(root)
        for workers in (2, 4, 6, 8):
            with tempfile.TemporaryDirectory(
                dir=f"/run/user/{os.getuid()}", prefix="nav-"
            ) as runtime:
                path = Path(runtime) / "s"
                process = subprocess.Popen(
                    [
                        str(binary),
                        "--socket",
                        str(path),
                        "--world",
                        "AKR_DayOne",
                        "--rules",
                        str(ROOT / "npc-service/rules"),
                        "--workers",
                        str(workers),
                        "--pedestrian-map",
                        str(root / "manifest.pb"),
                        "--map-cache-mb",
                        "1",
                    ],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                )
                try:
                    deadline = time.monotonic() + 5
                    while not path.exists():
                        assert process.poll() is None, process.communicate()
                        assert time.monotonic() < deadline
                        time.sleep(0.01)
                    with socket.socket(socket.AF_UNIX) as sock:
                        sock.settimeout(5)
                        sock.connect(str(path))
                        hello = envelope(1)
                        hello.hello.max_frame_bytes = 256 * 1024
                        hello.hello.capabilities.extend(
                            ["independent_plans_v1", "pedestrian_navigation_v1", "cancel_v1"]
                        )
                        sock.sendall(packed(hello))
                        reply = receive(sock)
                        assert reply.hello.pedestrian_map_id == "a" * 64
                        started = time.perf_counter()
                        requests = []
                        for n in range(32):
                            q = envelope(n + 2)
                            q.navigation.resident_id = f"path-{n}"
                            q.navigation.generation = 1
                            q.navigation.action_revision = n + 1
                            q.navigation.map_id = "a" * 64
                            q.navigation.start.x = 200 + n
                            q.navigation.start.y = 150 + n
                            q.navigation.goal.x = 350 + n
                            q.navigation.goal.y = 350 + n
                            requests.append(packed(q))
                        r = envelope(34)
                        r.receipt.resident_id = "done"
                        r.receipt.action_id = "walk"
                        r.receipt.state = "completed"
                        requests.append(packed(r))
                        requests.append(packed(observation(35, 1, 1)))
                        sock.sendall(b"".join(requests))
                        terminal = {}
                        receipt_ms = None
                        plan_ms = None
                        while len(terminal) < 32 or receipt_ms is None or plan_ms is None:
                            r = receive(sock)
                            elapsed = (time.perf_counter() - started) * 1000
                            if r.request_id == 34:
                                assert r.status.detail == "receipt_observed"
                                receipt_ms = elapsed
                            elif r.request_id == 35:
                                assert r.HasField("plans") and r.plans.complete
                                plan_ms = elapsed
                            elif r.HasField("navigation_result"):
                                result = r.navigation_result
                                if result.state in {"SOLVING", "WAITING_MAP"}:
                                    continue
                                assert result.state == "FOUND", result
                                assert result.generation == 1 and len(result.steps) <= 128
                                terminal[r.request_id] = elapsed
                            else:
                                raise AssertionError(r)
                        status = envelope(36)
                        status.status.health = "query"
                        sock.sendall(packed(status))
                        stats = receive(sock).status
                        assert stats.map_cache_bytes <= 1024 * 1024 and stats.map_errors == 0
                        assert stats.map_loads > 0 and receipt_ms < 1000 and plan_ms < 1000
                        # Stale map identities cannot produce paths.
                        bad = envelope(37)
                        bad.navigation.CopyFrom(q.navigation)
                        bad.navigation.map_id = "wrong"
                        sock.sendall(packed(bad))
                        assert receive(sock).navigation_result.state == "REJECTED"
                        evidence.append(
                            {
                                "workers": workers,
                                "queries": 32,
                                "receipt_ms": receipt_ms,
                                "plan_ms": plan_ms,
                                "max_query_ms": max(terminal.values()),
                                "loads": stats.map_loads,
                                "evictions": stats.map_evictions,
                                "cache_bytes": stats.map_cache_bytes,
                            }
                        )
                finally:
                    process.terminate()
                    process.communicate(timeout=5)
    (parent / "report.json").write_text(json.dumps(evidence, indent=2) + "\n")
    print(json.dumps(evidence))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--binary", type=Path, required=True)
    run(parser.parse_args().binary.resolve())
