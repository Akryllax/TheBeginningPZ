import json
from pathlib import Path
import shutil
import sys
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import client_launch  # noqa: E402 - project-local scripts path added above
import pedestrian_ops  # noqa: E402 - project-local scripts path added above


def add_process(
    proc_root,
    pid,
    *,
    parent_pid=1,
    process_group_id=None,
    session_id=None,
    start_time=100,
    comm="bash",
    executable="/usr/bin/bash",
    arguments=("bash",),
):
    process_group_id = pid if process_group_id is None else process_group_id
    session_id = pid if session_id is None else session_id
    entry = Path(proc_root) / str(pid)
    entry.mkdir(parents=True)
    tail = ["S", str(parent_pid), str(process_group_id), str(session_id)]
    tail += ["0"] * 15
    tail += [str(start_time)]
    (entry / "stat").write_text(f"{pid} ({comm}) " + " ".join(tail))
    (entry / "cmdline").write_bytes(b"\0".join(arg.encode() for arg in arguments) + b"\0")
    (entry / "exe").symlink_to(executable)


class FakeProcess:
    def __init__(self, pid=100, return_code=None):
        self.pid = pid
        self.return_code = return_code

    def poll(self):
        return self.return_code


def launch_in_fake_proc(tmp_path, monkeypatch=None):
    proc_root = tmp_path / "proc"
    proc_root.mkdir()
    add_process(proc_root, 100, start_time=1234, comm="runtime-shell")
    process = FakeProcess()
    observed = {}

    def fake_popen(arguments, **kwargs):
        observed["arguments"] = arguments
        observed["kwargs"] = kwargs
        add_process(
            proc_root,
            200,
            parent_pid=100,
            process_group_id=100,
            session_id=100,
            start_time=5678,
            comm="ProjectZomboid64",
            executable="/pinned/client/ProjectZomboid64",
            arguments=("/pinned/client/ProjectZomboid64", "+connect", "127.0.0.1:1"),
        )
        return process

    session = client_launch.launch_client(
        ["/project/scripts/launch-pinned-client", "+connect", "127.0.0.1:1", "+password", "secret"],
        project_root=tmp_path,
        cache_directory=tmp_path / "cache",
        world="AKR_DayOne_Test",
        artifact_directory=tmp_path / "test-artifacts",
        proc_root=proc_root,
        popen_factory=fake_popen,
        now_ns=lambda: 123,
        sleep=lambda _delay: None,
    )
    return session, process, observed, proc_root


def test_existing_unrelated_game_client_refuses_without_launch_or_signal(tmp_path, monkeypatch):
    proc_root = tmp_path / "proc"
    proc_root.mkdir()
    add_process(
        proc_root,
        41,
        comm="ProjectZomboid6",
        executable="/other/build/ProjectZomboid64",
        arguments=("/other/build/ProjectZomboid64", "+connect", "remote"),
    )
    calls = []

    def fake_popen(*args, **kwargs):
        calls.append((args, kwargs))
        raise AssertionError("preflight must reject before launch")

    monkeypatch.setattr(client_launch.os, "kill", lambda *_a, **_k: pytest.fail("must not signal"))
    with pytest.raises(client_launch.ExistingClientError, match=r"PID\(s\): 41"):
        client_launch.launch_client(
            ["launch-pinned-client"],
            project_root=tmp_path,
            cache_directory=tmp_path / "cache",
            world="test-world",
            artifact_directory=tmp_path / "artifacts",
            proc_root=proc_root,
            popen_factory=fake_popen,
        )
    assert calls == []


def test_server_using_same_native_binary_is_not_mistaken_for_client(tmp_path):
    proc_root = tmp_path / "proc"
    proc_root.mkdir()
    add_process(
        proc_root,
        52,
        comm="ProjectZomboid6",
        executable="/pzserver/ProjectZomboid64",
        arguments=("/pzserver/ProjectZomboid64", "-servername", "AKR_DayOne"),
    )
    client_launch.require_no_existing_client(proc_root)


def test_native_client_comm_is_refused_when_cmdline_and_executable_are_unavailable(tmp_path):
    proc_root = tmp_path / "proc"
    proc_root.mkdir()
    add_process(proc_root, 53, comm="ProjectZomboid64", arguments=())
    (proc_root / "53" / "exe").unlink()

    with pytest.raises(client_launch.ExistingClientError, match=r"PID\(s\): 53"):
        client_launch.require_no_existing_client(proc_root)


def test_launch_is_single_session_private_and_manifest_omits_password(tmp_path, monkeypatch):
    monkeypatch.setattr(client_launch.os, "kill", lambda *_a, **_k: pytest.fail("must not signal"))
    session, _, observed, _ = launch_in_fake_proc(tmp_path)
    assert observed["kwargs"]["start_new_session"] is True
    assert observed["kwargs"]["env"] is None
    manifest = json.loads(session.manifest_path.read_text())
    assert manifest["world"] == "AKR_DayOne_Test"
    assert manifest["project_root"] == str(tmp_path.resolve())
    assert manifest["cache_directory"] == str((tmp_path / "cache").resolve())
    assert manifest["process_identity"] == {
        "pid": 100,
        "start_time_ticks": 1234,
        "process_group_id": 100,
        "session_id": 100,
    }
    assert "secret" not in session.manifest_path.read_text()
    assert Path(manifest["stdout_log"]).stat().st_mode & 0o777 == 0o600
    assert Path(manifest["stderr_log"]).stat().st_mode & 0o777 == 0o600
    assert Path(manifest["launch_directory"]).stat().st_mode & 0o777 == 0o700


def test_stale_reused_leader_identity_stops_join(tmp_path):
    session, _, _, proc_root = launch_in_fake_proc(tmp_path)
    # A recycled PID must not be mistaken for the process captured at launch.
    shutil.rmtree(proc_root / "100")
    shutil.rmtree(proc_root / "200")
    add_process(proc_root, 100, start_time=9999, comm="other-shell")
    add_process(
        proc_root,
        200,
        parent_pid=100,
        process_group_id=100,
        session_id=100,
        comm="ProjectZomboid64",
        executable="/other/ProjectZomboid64",
        arguments=("/other/ProjectZomboid64",),
    )
    with pytest.raises(client_launch.LaunchSafetyError, match="identity changed"):
        session.assert_running()
    assert json.loads(session.manifest_path.read_text())["status"] == "identity-lost"


def test_child_exit_is_reported_before_readiness_wait_continues(tmp_path):
    session, process, _, _ = launch_in_fake_proc(tmp_path)
    process.return_code = 23
    with pytest.raises(client_launch.ClientExitedError, match="exit code 23"):
        session.assert_running()
    assert json.loads(session.manifest_path.read_text())["status"] == "exited"


def test_same_cache_rejects_concurrent_join_before_second_launch(tmp_path):
    first, _, _, proc_root = launch_in_fake_proc(tmp_path)
    popen_calls = []
    with pytest.raises(client_launch.ExistingClientError, match="already starting"):
        client_launch.launch_client(
            ["launch-pinned-client"],
            project_root=tmp_path,
            cache_directory=tmp_path / "cache",
            world="other-world",
            artifact_directory=tmp_path / "other-artifacts",
            proc_root=proc_root,
            popen_factory=lambda *args, **kwargs: popen_calls.append((args, kwargs)),
        )
    assert popen_calls == []
    first.release_lock()


def test_prelaunch_failure_releases_cache_lock(tmp_path):
    proc_root = tmp_path / "proc"
    proc_root.mkdir()
    artifact_file = tmp_path / "not-a-directory"
    artifact_file.write_text("occupied")
    with pytest.raises(NotADirectoryError):
        client_launch.launch_client(
            ["launch-pinned-client"],
            project_root=tmp_path,
            cache_directory=tmp_path / "cache",
            world="test-world",
            artifact_directory=artifact_file,
            proc_root=proc_root,
        )

    lock = client_launch._acquire_launch_lock(tmp_path / "cache")
    lock.close()


def test_join_manual_start_path_sends_no_window_or_mouse_input(tmp_path, monkeypatch, capsys):
    root = tmp_path
    target = root / "test-target"
    server_dir = target / "Zomboid/Server"
    server_dir.mkdir(parents=True)
    (server_dir / "AKR_DayOne_Test.ini").write_text("Password=private-password\n")
    (root / "artifacts/candidate-client/Zomboid/mods/AKRDevConnect").mkdir(parents=True)
    receipt = {"experiment": "pedestrian", "world": "AKR_DayOne_Test"}
    process = FakeProcess()
    calls = {"launch": 0, "desktop": []}

    class FakeLaunch:
        manifest = {"launch_directory": str(target / "client-launches/one")}
        proc_root = tmp_path / "unused-proc"

        def __init__(self):
            self.process = process

        def assert_running(self):
            assert self.process.poll() is None

        def record_status(self, status):
            calls["status"] = status

        def release_lock(self):
            calls["released"] = True

    launch = FakeLaunch()

    def fake_launch_client(arguments, **kwargs):
        calls["launch"] += 1
        calls["arguments"] = arguments
        calls["launch_kwargs"] = kwargs
        return launch

    connected = iter((None, "User akr fully connected"))
    monkeypatch.setattr(client_launch, "launch_client", fake_launch_client)
    monkeypatch.setattr(client_launch.subprocess, "run", lambda *a, **k: calls["desktop"].append(a))
    monkeypatch.setattr(
        client_launch.os, "kill", lambda *a, **k: calls["desktop"].append(("kill", a))
    )
    monkeypatch.setattr(pedestrian_ops.scenario, "test_receipt", lambda _m: (receipt, target))
    monkeypatch.setattr(
        pedestrian_ops.scenario,
        "test_rcon",
        lambda _m, command: {
            "setaccesslevel akr admin": "User akr is now admin",
            "godmodeplayer akr -true": "User akr is now invincible.",
            "invisibleplayer akr -true": "User akr is now invisible.",
        }[command],
    )
    monkeypatch.setattr(pedestrian_ops, "_user_log_lines", lambda _target: set())
    monkeypatch.setattr(
        pedestrian_ops,
        "_wait_user_log",
        lambda *_args, **_kwargs: "Server reported loading time was 1s",
    )
    monkeypatch.setattr(
        pedestrian_ops,
        "_matching_user_log",
        lambda *_args, **_kwargs: next(connected),
    )
    pedestrian_ops.join(SimpleNamespace(ROOT=root))

    output = capsys.readouterr().out
    assert calls["launch"] == 1
    assert "+password" in calls["arguments"]
    assert "private-password" in calls["arguments"]
    assert "No desktop input was sent" in output
    assert "Click “Click to Start”" in output
    assert calls["desktop"] == []
    assert calls["status"] == "connected-and-protected"
    assert calls["released"] is True
