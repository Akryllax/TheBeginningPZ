"""Disposable pedestrian feasibility deployment; no normal-world configuration changes."""

from __future__ import annotations

import hashlib
import json
import shutil
import scenario_ops as scenario
import client_launch

MODS = ("AKRCore", "AKRDevTools")


def mods_for(receipt):
    residents = receipt.get("offscreen_chase") or receipt.get("watched_combat", {}).get(
        "scope"
    ) in {"autonomous_defend_escape", "moving_encounter"}
    return MODS + (("AKRPopulation", "AKRResidents") if residents else ())


def create(m):
    scenario.create_test(m)
    receipt, target = scenario.test_receipt(m)
    receipt["experiment"] = "pedestrian"
    receipt["client_java_required"] = False
    server = target / "Zomboid/Server"
    ini = server / (receipt["world"] + ".ini")
    scenario.write_private(
        ini,
        scenario.replace_ini(
            ini.read_text(),
            {
                "Mods": "Bandits2;AKRCore;AKRDevTools",
                "WorkshopItems": "",
                "PublicName": "AKR pedestrian feasibility",
                "PauseEmpty": "true",
                "SpawnPoint": "10756,9850,0",
            },
        ),
    )
    shutil.copytree(
        m.ROOT / ".tooling/game-builds/42.21-workshop/3268487204/mods/Bandits",
        target / "Zomboid/mods/Bandits",
    )
    for mod in MODS:
        shutil.copytree(m.ROOT / "mods" / mod, target / "Zomboid/mods" / mod)
    (target / "agent").mkdir()
    scenario.write_private(
        target / "scenario.properties",
        f"side=server\nscenario.enabled=true\nworld={receipt['world']}\n"
        "socket=/run/akr/no-planner.sock\nruntime.enabled=true\nruntime.socket=/run/akr/runtime.sock\n"
        f"bandits_update_file={scenario.BANDITS_SOURCE}\n",
    )
    for path in (target / "receipt.json", m.ROOT / "artifacts/scenario-tests/current.json"):
        scenario.write_private(path, json.dumps(receipt, indent=2) + "\n")
    definition = {
        "actors": 1,
        "route": [{"x": 10756, "y": 9856, "z": 0}, {"x": 10776, "y": 9856, "z": 0}],
        "timeout_seconds": 30,
        "hold_seconds": 5,
        "seed": 1,
    }
    (target / "one-pedestrian.json").write_text(json.dumps(definition, indent=2) + "\n")
    # Actor pool gate 1 (Decision 0006): one connectionless server player, reassigned once.
    actor = dict(
        definition, timeout_seconds=90, hold_seconds=40, entity="ACTOR", reassign_after_seconds=20
    )
    (target / "one-actor.json").write_text(json.dumps(actor, indent=2) + "\n")
    print("Pedestrian experiment prepared; no actors are submitted automatically.")


def start(m):
    receipt, target = scenario.test_receipt(m)
    if receipt.get("experiment") != "pedestrian":
        raise RuntimeError("Current disposable world is not the pedestrian experiment")
    scenario.free_ports()
    # Reports from a stopped process must not satisfy the next client's warmup gate.
    import time

    for report in (target / "ipc").glob("*-report.json"):
        report.rename(report.with_name(report.stem + f".previous-{time.time_ns()}.json"))
    jar = m.ROOT / "artifacts/scenario-agent/akr-scenario-agent.jar"
    manifest = json.loads(jar.with_name("manifest.json").read_text())
    if hashlib.sha256(jar.read_bytes()).hexdigest() != manifest["jar_sha256"]:
        raise RuntimeError("Agent artifact differs from manifest")
    for mod in mods_for(receipt):
        destination = target / "Zomboid/mods" / mod
        shutil.rmtree(destination)
        shutil.copytree(m.ROOT / "mods" / mod, destination)
    shutil.copy2(jar, target / "agent" / jar.name)
    shutil.copy2(jar.with_name("manifest.json"), target / "agent/manifest.json")
    m.run([m.PODMAN, "rm", receipt["container"]], capture=True, check=False)
    m.run(
        [
            m.PODMAN,
            "run",
            "-d",
            "--name",
            receipt["container"],
            "--userns=keep-id",
            "--memory=5g",
            "--cpus=4",
            "--ulimit",
            "core=0:0",
            "-p",
            "192.168.1.132:16301:16301/udp",
            "-p",
            "192.168.1.132:16302:16302/udp",
            "-p",
            "127.0.0.1:27055:27055/tcp",
            "-e",
            f"PZ_WORLD={receipt['world']}",
            "-e",
            "JAVA_TOOL_OPTIONS=-javaagent:/opt/scenario/akr-scenario-agent.jar=/opt/scenario/scenario.properties",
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
            "localhost/zomboid-dayone_game:latest",
        ]
    )
    print(
        "Pedestrian test server starting at 192.168.1.132:16301; enabled adapters are recorded in its receipt."
    )


def _user_log_lines(target):
    lines = set()
    for log in (target / "Zomboid/Logs").glob("*_user.txt"):
        lines.update((log.name, line) for line in log.read_text(errors="replace").splitlines())
    return lines


def _matching_user_log(target, seen, marker):
    for name, line in _user_log_lines(target) - seen:
        if marker in line:
            return line
    return None


def _wait_user_log(target, seen, marker, deadline, launched=None):
    import time

    while time.time() < deadline:
        if launched is not None:
            launched.assert_running()
        line = _matching_user_log(target, seen, marker)
        if line:
            if launched is not None:
                launched.assert_running()
            return line
        time.sleep(2)
    return None


def join(m):
    """Launch the pinned client once, then join the disposable world.

    Requires the developer-only AKRDevConnect mod in the local client (it connects with the
    account already saved in the stock server list) and a saved account for this server. The
    operator clicks "Click to Start" manually; this command never sends desktop input.
    """
    import time

    receipt, target = scenario.test_receipt(m)
    if receipt.get("experiment") != "pedestrian":
        raise RuntimeError("Current disposable world is not the pedestrian experiment")
    if not (m.ROOT / "artifacts/candidate-client/Zomboid/mods/AKRDevConnect").is_dir():
        raise RuntimeError(
            "Install mods/AKRDevConnect into ~/Zomboid/mods and enable it at the main menu"
        )
    ini = target / "Zomboid/Server" / (receipt["world"] + ".ini")
    password = next(
        (
            line.split("=", 1)[1]
            for line in ini.read_text().splitlines()
            if line.startswith("Password=")
        ),
        "",
    )
    seen = _user_log_lines(target)
    # Exact archived client; Steam Play can silently upgrade before joining.
    args = [str(m.ROOT / "scripts/launch-pinned-client"), "+connect", "192.168.1.132:16301"]
    if password:
        args += ["+password", password]
    cache_directory = m.ROOT / "artifacts/candidate-client/Zomboid"
    launched = client_launch.launch_client(
        args,
        project_root=m.ROOT,
        cache_directory=cache_directory,
        world=receipt["world"],
        artifact_directory=target,
    )
    print(
        "Pinned client launch requested; logs and process identity are recorded under "
        f"{launched.manifest['launch_directory']}. Waiting for the server to report loading complete."
    )
    try:
        if not _wait_user_log(
            target, seen, "loading time was", time.time() + 600, launched=launched
        ):
            raise RuntimeError("Client did not finish loading within 10 minutes")

        connected = _matching_user_log(target, seen, "fully connected")
        if not connected:
            print(
                "No desktop input was sent. Click “Click to Start” in the pinned Project "
                "Zomboid window launched for this run; I will keep waiting for the server "
                "connection."
            )
        deadline = time.time() + 90
        line = connected
        while not line and time.time() < deadline:
            launched.assert_running()
            line = _matching_user_log(target, seen, "fully connected")
            if not line:
                time.sleep(1)
        launched.assert_running()
        if not line:
            raise RuntimeError("Client did not connect within 90 seconds after loading")

        # 42.21 separates self-only commands from targeted operator commands.
        # Protect the spectator immediately, before any encounter is submitted.
        for command, confirmation in (
            ("setaccesslevel akr admin", "User akr is now admin"),
            ("godmodeplayer akr -true", "User akr is now invincible."),
            ("invisibleplayer akr -true", "User akr is now invisible."),
        ):
            result = scenario.test_rcon(m, command)
            if confirmation not in result:
                raise RuntimeError("Spectator protection not confirmed: " + command.split()[0])
        launched.record_status("connected-and-protected")
        print(line)
        print("Spectator admin/god/invisible/ghost enabled and replicated before testing")
    except Exception:
        if launched.process.poll() is None:
            launched.record_status("join-failed-client-still-running")
        raise
    finally:
        launched.release_lock()


def dispatch(m, command, args):
    if args:
        raise ValueError("Pedestrian deployment commands take no arguments")
    if command == "pedestrian-test-create":
        create(m)
    elif command == "pedestrian-test-start":
        start(m)
    elif command == "pedestrian-test-join":
        join(m)
    elif command == "pedestrian-test-stop":
        receipt, _ = scenario.test_receipt(m)
        if receipt.get("experiment") != "pedestrian":
            raise RuntimeError("Not a pedestrian test world")
        scenario.stop_test(m)
    else:
        raise ValueError("Unknown pedestrian operation")
