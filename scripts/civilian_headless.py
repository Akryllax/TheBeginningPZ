"""Run native civilian cases in a separate zero-client dedicated server; preserve all artifacts."""

from __future__ import annotations

import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import socket
import time
import uuid

import scenario_ops as scenario

CONTAINER = "akr-civilian-headless-pz42-21"
PORTS = (16311, 16312, 27065)


def receipt(m):
    data = json.loads((m.ROOT / "artifacts/civilian-headless/current.json").read_text())
    target = Path(data["path"]).resolve()
    if (
        not target.is_relative_to((m.ROOT / "artifacts/civilian-headless").resolve())
        or data["container"] != CONTAINER
    ):
        raise RuntimeError("Invalid headless receipt")
    return data, target


def running(m):
    return m.run(
        [m.PODMAN, "ps", "--filter", f"name=^{CONTAINER}$", "--format", "{{.ID}}"], capture=True
    ).stdout.strip()


def prepare(
    m,
    combat_probe=False,
    survival=False,
    planner=False,
    house=False,
    prefetch_depth=1,
    travel_only=False,
    street_count=0,
    navigation_check=False,
    rest=False,
    cleanup_check=False,
):
    if rest and not planner:
        raise RuntimeError("rest_requires_planner")
    if running(m):
        raise RuntimeError("Headless test is already running; use civilian-headless status/stop")
    with socket.socket() as test:
        test.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        test.bind(("127.0.0.1", PORTS[2]))
    stamp = time.strftime("%Y%m%d-%H%M%S", time.gmtime()) + "-" + uuid.uuid4().hex[:6]
    target = m.ROOT / "artifacts/civilian-headless" / stamp
    target.mkdir(parents=True, mode=0o700)
    world = "AKR_DayOne_Test_Headless_" + stamp.replace("-", "_")
    source = m.ROOT / "data/Zomboid/Server"
    server = target / "Zomboid/Server"
    changes = {
        "DefaultPort": PORTS[0],
        "UDPPort": PORTS[1],
        "RCONPort": PORTS[2],
        "Public": "false",
        "PublicName": "AKR headless native validation",
        "PauseEmpty": "false",
        "Mods": "AKRCore;AKRPopulation;AKRResidents",
        "WorkshopItems": "",
        "SpawnPoint": "10756,9856,0",
        "BackupsOnStart": "false",
        "BackupsOnVersionChange": "false",
        "BackupsPeriod": "0",
        "Open": "false",
        "AutoCreateUserInWhiteList": "false",
    }
    scenario.write_private(
        server / f"{world}.ini",
        scenario.replace_ini((source / f"{m.WORLD}.ini").read_text(), changes),
    )
    scenario.write_private(
        server / f"{world}_SandboxVars.lua",
        scenario.scenario_sandbox((source / f"{m.WORLD}_SandboxVars.lua").read_text()),
    )
    (server / f"{world}_spawnregions.lua").write_text("function SpawnRegions() return {} end\n")
    for name in ("AKRCore", "AKRPopulation", "AKRResidents"):
        shutil.copytree(m.ROOT / "mods" / name, target / "Zomboid/mods" / name)
    config = json.loads((m.ROOT / "data/game-files/ProjectZomboid64.json").read_text())
    config["vmArgs"] = [a for a in config["vmArgs"] if not a.startswith(("-Xmx", "-Xms"))] + [
        "-Xms512m",
        "-Xmx3g",
    ]
    (target / "ProjectZomboid64.json").write_text(json.dumps(config, indent=2) + "\n")
    (target / "ipc").mkdir(mode=0o700)
    (target / "agent").mkdir()
    jar = m.ROOT / "artifacts/scenario-agent/akr-scenario-agent.jar"
    manifest = json.loads(jar.with_name("manifest.json").read_text())
    if hashlib.sha256(jar.read_bytes()).hexdigest() != manifest["jar_sha256"]:
        raise RuntimeError("Agent artifact/manifest mismatch")
    shutil.copy2(jar, target / "agent" / jar.name)
    shutil.copy2(jar.with_name("manifest.json"), target / "agent/manifest.json")
    scenario.write_private(
        target / "scenario.properties",
        f"side=server\nscenario.enabled=true\nworld={world}\nsocket=/run/akr/npc.sock\n"
        "runtime.enabled=true\nruntime.socket=/run/akr/runtime.sock\n"
        "headless.enabled=true\nheadless.report=/run/akr/native-report.json\n"
        f"headless.combat_probe={str(combat_probe).lower()}\n"
        f"headless.survival={str(survival).lower()}\n"
        f"headless.planner={str(planner).lower()}\n"
        f"headless.travel_only={str(travel_only).lower()}\n"
        f"headless.house={str(house).lower()}\n"
        f"headless.street={str(street_count > 0).lower()}\n"
        f"headless.street.count={street_count}\n"
        f"headless.street.cleanup_check={str(cleanup_check).lower()}\n"
        f"headless.navigation_check={str(navigation_check).lower()}\n"
        f"headless.rest={str(rest).lower()}\n"
        f"npc.prefetch.depth={prefetch_depth}\n"
        "bandits_update_file=/opt/upstream/BanditUpdate.lua\n",
    )
    data = {
        "world": world,
        "path": str(target),
        "container": CONTAINER,
        "ports": PORTS,
        "jar_sha256": manifest["jar_sha256"],
        "clients": 0,
        "created_at": stamp,
    }
    scenario.write_private(target / "receipt.json", json.dumps(data, indent=2) + "\n")
    scenario.write_private(target.parent / "current.json", json.dumps(data, indent=2) + "\n")
    return data, target


def stop(m):
    _, target = receipt(m)
    if running(m):
        spec = importlib.util.spec_from_file_location("headless_rcon", m.ROOT / "game/rcon.py")
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        module.rcon_command(
            "127.0.0.1", PORTS[2], m.credentials()["rcon_password"], "quit", timeout=15
        )
        deadline = time.monotonic() + 180
        while running(m):
            if time.monotonic() >= deadline:
                raise RuntimeError(
                    "Headless world did not stop gracefully; retained for inspection"
                )
            time.sleep(2)
    import resident_planner

    resident_planner.stop(target)
    logs = m.run([m.PODMAN, "logs", CONTAINER], capture=True, check=False)
    scenario.write_private(target / "container.log", m.redact(logs.stdout + logs.stderr))


def validate_result(result, navigation_check=False, rest=False, cleanup_check=False):
    if cleanup_check:
        check = next(
            (row for row in result.get("cases", []) if row.get("name") == "partial_setup_cleanup"),
            None,
        )
        if (
            not check
            or check.get("status") != "passed"
            or result.get("occupied") != 0
            or result.get("parked") != 4
            or result.get("constructed") != 4
        ):
            raise RuntimeError("Partial setup cleanup did not reconcile all four exact bodies")
    if navigation_check:
        cases = result.get("navigation_cases", [])
        doorway = next((case for case in cases if case.get("name") == "opposing_doorway"), None)
        obstacle = next((case for case in cases if case.get("name") == "static_obstacle"), None)
        if doorway is None:
            raise RuntimeError("Native navigation check produced no opposing_doorway evidence")
        if doorway.get("status") != "passed":
            state = "unavailable" if doorway.get("status") == "unavailable" else "failed"
            raise RuntimeError(
                f"Native navigation qualification {state}: "
                f"{doorway.get('reason', 'unknown_reason')} ({doorway.get('detail', '')})"
            )
        if obstacle is None or obstacle.get("status") != "passed":
            raise RuntimeError("Native navigation check lacks passed static_obstacle evidence")
    if rest and result.get("rest_completed") is not True:
        raise RuntimeError("Native REST qualification did not report completion")
    if result.get("status") != "passed":
        raise RuntimeError(f"Native test failed: {result.get('failure', '')}")


def run(
    m,
    combat_probe=False,
    survival=False,
    planner=False,
    house=False,
    prefetch_depth=1,
    travel_only=False,
    street_count=0,
    navigation_check=False,
    rest=False,
    cleanup_check=False,
):
    m.run([m.PYTHON, m.ROOT / "scripts/build_scenario_agent.py", "--test", "--test-layer", "unit"])
    data, target = prepare(
        m,
        combat_probe,
        survival,
        planner,
        house,
        prefetch_depth,
        travel_only,
        street_count,
        navigation_check,
        rest,
        cleanup_check,
    )
    m.run([m.PODMAN, "rm", CONTAINER], capture=True, check=False)
    m.run(
        [
            m.PODMAN,
            "run",
            "-d",
            "--name",
            CONTAINER,
            "--userns=keep-id",
            "--memory=5g",
            "--cpus=4",
            "--ulimit",
            "core=0:0",
            "-p",
            f"127.0.0.1:{PORTS[2]}:{PORTS[2]}/tcp",
            "-e",
            f"PZ_WORLD={data['world']}",
            "-e",
            "JAVA_TOOL_OPTIONS=-Dakr.scenario.streamedPath.failureTrace=true "
            "-javaagent:/opt/scenario/akr-scenario-agent.jar=/opt/scenario/scenario.properties",
            "-v",
            f"{m.ROOT}/data/game-files:/pzserver:ro,z",
            "-v",
            f"{target}/ProjectZomboid64.json:/pzserver/ProjectZomboid64.json:ro,z",
            "-v",
            f"{target}/Zomboid:/home/pzuser/Zomboid:z",
            "-v",
            f"{target}/agent/akr-scenario-agent.jar:/opt/scenario/akr-scenario-agent.jar:ro,z",
            "-v",
            f"{target}/scenario.properties:/opt/scenario/scenario.properties:ro,z",
            "-v",
            f"{target}/ipc:/run/akr:z",
            "-v",
            f"{m.ROOT}/artifacts/npc-service-runtime:/opt/npc-runtime:ro,z",
            "-v",
            f"{m.ROOT}/secrets/admin-password:/run/secrets/admin-password:ro,z",
            "-v",
            f"{m.ROOT}/game/entrypoint.sh:/home/pzuser/entrypoint.sh:ro,z",
            "-v",
            f"{m.ROOT}/.tooling/game-builds/42.21-workshop/3268487204/mods/Bandits/42.20/media/lua/client/BanditUpdate.lua:/opt/upstream/BanditUpdate.lua:ro,z",
            "localhost/zomboid-dayone_game:latest",
        ]
    )
    if planner:
        import resident_planner

        resident_planner.start(m.ROOT, target, data["world"])
    print(f"Headless native world: {data['world']}; game UDP ports unpublished", flush=True)
    report = target / "ipc/native-report.json"
    deadline = time.monotonic() + (900 if survival else 600)
    next_stats = 0.0
    while not report.exists():
        if street_count and time.monotonic() >= next_stats:
            import street_metrics

            with (target / "resource-samples.jsonl").open("a") as samples:
                samples.write(json.dumps(street_metrics.sample(m.PODMAN, CONTAINER)) + "\n")
            next_stats = time.monotonic() + 10
        if not running(m):
            stop(m)
            raise RuntimeError(f"Headless server exited before report; see {target}/container.log")
        if time.monotonic() >= deadline:
            stop(m)
            raise RuntimeError(f"Headless test timed out; see {target}")
        time.sleep(2)
    result = json.loads(report.read_text())
    stop(m)
    print(json.dumps(result, indent=2), flush=True)
    print(f"Evidence: {report}", flush=True)
    validate_result(
        result, navigation_check=navigation_check, rest=rest, cleanup_check=cleanup_check
    )


def dispatch(m, arguments):
    action = arguments[0] if arguments else "run"
    if action == "cleanup-check":
        if len(arguments) != 1:
            raise RuntimeError("Use civilian-headless cleanup-check")
        return run(m, planner=True, street_count=4, cleanup_check=True)
    if action == "courtesy":
        if len(arguments) != 1:
            raise RuntimeError("Use civilian-headless courtesy")
        return run(m, planner=True, street_count=2)
    if action == "street":
        count = int(arguments[1]) if len(arguments) == 2 else 32
        if len(arguments) > 2 or count not in (4, 16, 32):
            raise RuntimeError("Use civilian-headless street [4|16|32]")
        return run(m, planner=True, street_count=count)
    prefetch_depth = 1
    if len(arguments) == 2 and arguments[1].startswith("prefetch="):
        try:
            prefetch_depth = int(arguments[1].split("=", 1)[1])
        except ValueError as error:
            raise RuntimeError("prefetch depth must be an integer from 0 to 6") from error
        if not 0 <= prefetch_depth <= 6 or action not in {"house", "planner"}:
            raise RuntimeError("prefetch depth 0..6 is only available for house/planner")
    elif len(arguments) > 1:
        raise RuntimeError("Use house/planner prefetch=0..6")
    if action == "travel":
        return run(m, planner=True, travel_only=True)
    if action == "navigation-check":
        return run(m, navigation_check=True)
    if action == "rest":
        return run(m, planner=True, rest=True)
    if action not in {
        "run",
        "combat-probe",
        "survival",
        "planner",
        "house",
        "navigation-check",
        "rest",
        "status",
        "stop",
    }:
        raise RuntimeError(
            "Usage: ./dayone civilian-headless [run|combat-probe|survival|planner|travel|house|navigation-check|rest|cleanup-check|courtesy|street|status|stop]"
        )
    if action in {"run", "combat-probe", "survival", "planner", "house"}:
        run(
            m,
            action in {"combat-probe", "survival"},
            action == "survival",
            action in {"planner", "house"},
            action == "house",
            prefetch_depth,
        )
    elif action == "stop":
        stop(m)
    else:
        data, target = receipt(m)
        report = target / "ipc/native-report.json"
        print(
            json.dumps(
                {
                    "world": data["world"],
                    "running": bool(running(m)),
                    "report": json.loads(report.read_text()) if report.exists() else "pending",
                },
                indent=2,
            )
        )
