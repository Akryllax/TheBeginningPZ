"""Fail-closed process handling for the pinned local game client."""

from __future__ import annotations

from dataclasses import asdict, dataclass
import fcntl
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from typing import Callable


class LaunchSafetyError(RuntimeError):
    """A client launch cannot be proven safe to continue."""


class ExistingClientError(LaunchSafetyError):
    pass


class ClientExitedError(LaunchSafetyError):
    pass


@dataclass(frozen=True)
class ProcessInfo:
    pid: int
    parent_pid: int
    process_group_id: int
    session_id: int
    start_time_ticks: int
    comm: str
    executable: str
    arguments: tuple[str, ...]


@dataclass(frozen=True)
class ProcessIdentity:
    pid: int
    start_time_ticks: int
    process_group_id: int
    session_id: int


def _read_process(proc_entry: Path) -> ProcessInfo | None:
    try:
        pid = int(proc_entry.name)
        stat = (proc_entry / "stat").read_text(errors="replace")
        # comm is parenthesized and may itself contain spaces or parentheses.
        close = stat.rfind(")")
        if close < 0:
            return None
        prefix = stat[: stat.find(" ")]
        stat_pid = int(prefix)
        tail = stat[close + 1 :].split()
        if stat_pid != pid or len(tail) < 20:
            return None
        parent_pid = int(tail[1])
        process_group_id = int(tail[2])
        session_id = int(tail[3])
        start_time_ticks = int(tail[19])
        comm = stat[stat.find("(") + 1 : close]
    except (OSError, ValueError, IndexError):
        # A process can exit while /proc is being sampled.
        return None

    try:
        arguments = tuple(
            item.decode(errors="replace")
            for item in (proc_entry / "cmdline").read_bytes().split(b"\0")
            if item
        )
    except OSError:
        arguments = ()
    try:
        executable = str((proc_entry / "exe").resolve(strict=True))
    except OSError:
        executable = ""
    return ProcessInfo(
        pid=pid,
        parent_pid=parent_pid,
        process_group_id=process_group_id,
        session_id=session_id,
        start_time_ticks=start_time_ticks,
        comm=comm,
        executable=executable,
        arguments=arguments,
    )


def read_processes(proc_root: Path = Path("/proc")) -> dict[int, ProcessInfo]:
    """Read a process snapshot. Failure to enumerate /proc is a hard safety error."""
    try:
        entries = list(proc_root.iterdir())
    except OSError as exc:
        raise LaunchSafetyError(f"Cannot inspect process table at {proc_root}: {exc}") from exc
    result: dict[int, ProcessInfo] = {}
    for entry in entries:
        if not entry.name.isdecimal():
            continue
        process = _read_process(entry)
        if process is not None:
            result[process.pid] = process
    return result


def _looks_like_game_client(process: ProcessInfo) -> bool:
    # The server uses the same native executable but includes -servername. Do not
    # treat that explicit server command as an already-running desktop client.
    if "-servername" in process.arguments:
        return False

    executable_name = Path(process.executable).name
    argument_names = {Path(argument).name for argument in process.arguments}
    if (
        executable_name == "ProjectZomboid64"
        or "ProjectZomboid64" in argument_names
        or (
            process.comm.startswith("ProjectZomboid")
            and not process.arguments
            and not process.executable
        )
    ):
        return True
    # Retain coverage for Java-based client launchers while excluding the server
    # form above. Do not retain or print these arguments; they can contain secrets.
    joined = "\0".join(process.arguments)
    return "projectzomboid.jar" in joined and "zombie.gameStates.MainScreenState" in joined


def existing_game_clients(proc_root: Path = Path("/proc")) -> list[ProcessInfo]:
    return [
        process
        for process in read_processes(proc_root).values()
        if _looks_like_game_client(process)
    ]


def require_no_existing_client(proc_root: Path = Path("/proc")) -> None:
    clients = existing_game_clients(proc_root)
    if clients:
        pids = ", ".join(str(process.pid) for process in sorted(clients, key=lambda item: item.pid))
        raise ExistingClientError(
            "A Project Zomboid client is already running (PID(s): "
            f"{pids}). Close it manually before launching the disposable client."
        )


def _identity_from_process(process: ProcessInfo, expected_pid: int) -> ProcessIdentity:
    if process.pid != expected_pid or process.session_id != expected_pid:
        raise LaunchSafetyError(
            "Pinned client did not start as the leader of its requested isolated session"
        )
    return ProcessIdentity(
        pid=process.pid,
        start_time_ticks=process.start_time_ticks,
        process_group_id=process.process_group_id,
        session_id=process.session_id,
    )


def _write_private_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(path.parent, 0o700)
    fd, temporary = tempfile.mkstemp(prefix=".launch-", suffix=".json", dir=path.parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as output:
            json.dump(value, output, indent=2, sort_keys=True)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
        os.chmod(path, 0o600)
    finally:
        try:
            os.unlink(temporary)
        except FileNotFoundError:
            pass


def _open_private_log(path: Path):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    return os.fdopen(descriptor, "wb")


class ClientLaunch:
    def __init__(
        self,
        process: subprocess.Popen,
        identity: ProcessIdentity,
        proc_root: Path,
        manifest_path: Path,
        manifest: dict,
        launch_lock,
    ):
        self.process = process
        self.identity = identity
        self.proc_root = proc_root
        self.manifest_path = manifest_path
        self.manifest = manifest
        self.launch_lock = launch_lock

    @property
    def pid(self) -> int:
        return self.identity.pid

    def record_status(self, status: str, detail: str | None = None) -> None:
        self.manifest["status"] = status
        self.manifest.pop("detail", None)
        if detail:
            self.manifest["detail"] = detail
        _write_private_json(self.manifest_path, self.manifest)

    def assert_running(self) -> None:
        return_code = self.process.poll()
        if return_code is not None:
            self.record_status("exited", f"exit_code={return_code}")
            raise ClientExitedError(
                "Pinned client process exited before the server connection was confirmed "
                f"(exit code {return_code}); inspect {self.manifest['stdout_log']} and "
                f"{self.manifest['stderr_log']}"
            )

        current = _read_process(self.proc_root / str(self.identity.pid))
        if (
            current is None
            or current.start_time_ticks != self.identity.start_time_ticks
            or current.session_id != self.identity.session_id
            or current.process_group_id != self.identity.process_group_id
        ):
            self.record_status("identity-lost")
            raise LaunchSafetyError(
                "Pinned client process identity changed or became unavailable; refusing to "
                "continue the join"
            )

    def release_lock(self) -> None:
        if self.launch_lock is not None:
            self.launch_lock.close()
            self.launch_lock = None


def _acquire_launch_lock(cache_directory: Path):
    cache_directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    lock_path = cache_directory / ".dayone-client-launch.lock"
    descriptor = os.open(lock_path, os.O_RDWR | os.O_CREAT, 0o600)
    try:
        os.fchmod(descriptor, 0o600)
        fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError as exc:
        os.close(descriptor)
        raise ExistingClientError(
            "Another pedestrian client join is already starting with this cache directory"
        ) from exc
    except BaseException:
        os.close(descriptor)
        raise
    return os.fdopen(descriptor, "a+")


def launch_client(
    arguments: list[str],
    *,
    project_root: Path,
    cache_directory: Path,
    world: str,
    artifact_directory: Path,
    environment: dict[str, str] | None = None,
    proc_root: Path = Path("/proc"),
    popen_factory: Callable = subprocess.Popen,
    now_ns: Callable[[], int] = time.time_ns,
    sleep: Callable[[float], None] = time.sleep,
    identity_timeout: float = 3.0,
) -> ClientLaunch:
    """Launch exactly once after a process-table refusal check; never signal peers."""
    launch_lock = _acquire_launch_lock(cache_directory)
    transferred_lock = False
    try:
        require_no_existing_client(proc_root)
        launch_parent = artifact_directory / "client-launches"
        launch_parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        os.chmod(launch_parent, 0o700)
        launch_directory = launch_parent / f"launch-{now_ns()}"
        launch_directory.mkdir(exist_ok=False, mode=0o700)
        os.chmod(launch_directory, 0o700)
        stdout_path = launch_directory / "stdout.log"
        stderr_path = launch_directory / "stderr.log"
        manifest_path = launch_directory / "launch.json"
        manifest = {
            "status": "launching",
            "project_root": str(project_root.resolve()),
            "cache_directory": str(cache_directory.resolve()),
            "world": world,
            "launch_directory": str(launch_directory.resolve()),
            "stdout_log": str(stdout_path.resolve()),
            "stderr_log": str(stderr_path.resolve()),
        }
        _write_private_json(manifest_path, manifest)

        try:
            with _open_private_log(stdout_path) as stdout, _open_private_log(stderr_path) as stderr:
                process = popen_factory(
                    arguments,
                    stdout=stdout,
                    stderr=stderr,
                    start_new_session=True,
                    env=environment,
                )
        except BaseException:
            manifest["status"] = "launch-failed"
            _write_private_json(manifest_path, manifest)
            raise

        deadline = time.monotonic() + identity_timeout
        identity = None
        while time.monotonic() < deadline:
            return_code = process.poll()
            if return_code is not None:
                manifest["status"] = "exited-during-launch"
                manifest["exit_code"] = return_code
                _write_private_json(manifest_path, manifest)
                raise ClientExitedError(
                    f"Pinned client exited during launch (exit code {return_code}); "
                    f"inspect {stdout_path} and {stderr_path}"
                )
            snapshot = read_processes(proc_root)
            leader = snapshot.get(process.pid)
            if leader is not None:
                identity = _identity_from_process(leader, process.pid)
                break
            sleep(0.02)

        if identity is None:
            manifest["status"] = "identity-unavailable"
            _write_private_json(manifest_path, manifest)
            raise LaunchSafetyError(
                "Cannot prove the launched client process/session identity; no desktop input "
                f"will be sent. Inspect {stdout_path} and {stderr_path}."
            )
        manifest["process_identity"] = asdict(identity)
        manifest["status"] = "running"
        _write_private_json(manifest_path, manifest)
        launch = ClientLaunch(process, identity, proc_root, manifest_path, manifest, launch_lock)
        transferred_lock = True
        return launch
    finally:
        if not transferred_lock:
            launch_lock.close()
