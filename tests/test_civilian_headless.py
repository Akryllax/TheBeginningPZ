"""Deployment boundary checks; the separate native run supplies actual engine evidence."""

import hashlib
import json
from pathlib import Path
from types import SimpleNamespace

import pytest
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import civilian_headless as headless  # noqa: E402 - project-local scripts path added above


@pytest.mark.parametrize(
    "house,navigation_check,rest,planner",
    [
        (False, False, False, False),
        (True, False, False, True),
        (False, True, False, False),
        (False, False, True, True),
    ],
)
def test_prepare_keeps_existing_world_receipt_and_pins_isolated_config(
    tmp_path, monkeypatch, house, navigation_check, rest, planner
):
    root = tmp_path
    source = root / "data/Zomboid/Server"
    source.mkdir(parents=True)
    (source / "normal.ini").write_text(
        "DefaultPort=16271\nRCONPort=27025\nMods=Original\nPauseEmpty=true\n"
    )
    keys = [
        "PopulationMultiplier",
        "PopulationStartMultiplier",
        "PopulationPeakMultiplier",
        "RespawnHours",
        "Helicopter",
        "MetaEvent",
        "SleepingEvent",
        "SurvivorHouseChance",
        "VehicleStoryChance",
        "ZoneStoryChance",
        "Transmission",
        "Mortality",
    ]
    (source / "normal_SandboxVars.lua").write_text(
        "SandboxVars={\n" + "".join(f" {k}=1,\n" for k in keys) + "}\n"
    )
    game = root / "data/game-files"
    game.mkdir(parents=True)
    (game / "ProjectZomboid64.json").write_text(json.dumps({"vmArgs": ["-Xmx8g", "-Xms2g"]}))
    for name in ("AKRCore", "AKRPopulation", "AKRResidents"):
        (root / "mods" / name).mkdir(parents=True)
    agent = root / "artifacts/scenario-agent"
    agent.mkdir(parents=True)
    (agent / "akr-scenario-agent.jar").write_bytes(b"fixture")
    (agent / "manifest.json").write_text(
        json.dumps({"jar_sha256": hashlib.sha256(b"fixture").hexdigest()})
    )
    old = root / "artifacts/scenario-tests/current.json"
    old.parent.mkdir(parents=True)
    old.write_text("existing-test-session")

    class Socket:
        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def setsockopt(self, *args):
            pass

        def bind(self, address):
            assert address == ("127.0.0.1", 27065)

    monkeypatch.setattr(headless.socket, "socket", Socket)
    m = SimpleNamespace(
        ROOT=root, WORLD="normal", PODMAN="podman", run=lambda *a, **k: SimpleNamespace(stdout="")
    )
    data, target = headless.prepare(
        m,
        planner=planner,
        house=house,
        navigation_check=navigation_check,
        rest=rest,
    )
    assert old.read_text() == "existing-test-session"
    assert (source / "normal.ini").read_text().startswith("DefaultPort=16271")
    ini = (target / "Zomboid/Server" / (data["world"] + ".ini")).read_text()
    assert "PauseEmpty=false" in ini and "DefaultPort=16311" in ini and "Open=false" in ini
    assert data["container"] == "akr-civilian-headless-pz42-21" and data["clients"] == 0
    assert f"headless.house={str(house).lower()}" in (target / "scenario.properties").read_text()
    assert (
        f"headless.navigation_check={str(navigation_check).lower()}"
        in (target / "scenario.properties").read_text()
    )
    assert f"headless.rest={str(rest).lower()}" in (target / "scenario.properties").read_text()
    assert "headless.enabled=true" in (target / "scenario.properties").read_text()
    assert json.loads((target / "ProjectZomboid64.json").read_text())["vmArgs"] == [
        "-Xms512m",
        "-Xmx3g",
    ]


def test_invalid_command_does_not_operate_services():
    with pytest.raises(RuntimeError, match="Usage"):
        headless.dispatch(None, ["deploy"])


def test_receipt_cannot_target_a_different_container(tmp_path):
    base = tmp_path / "artifacts/civilian-headless"
    base.mkdir(parents=True)
    (base / "current.json").write_text(
        json.dumps({"path": str(base / "x"), "container": "akr-scenario-test"})
    )
    with pytest.raises(RuntimeError, match="Invalid headless receipt"):
        headless.receipt(SimpleNamespace(ROOT=tmp_path))


@pytest.mark.parametrize("depth", [0, 1, 3, 6])
def test_depth_dispatch_is_explicit_and_bounded(monkeypatch, depth):
    calls = []
    monkeypatch.setattr(headless, "run", lambda *args: calls.append(args))
    headless.dispatch(None, ["house", f"prefetch={depth}"])
    assert calls == [(None, False, False, True, True, depth)]


@pytest.mark.parametrize(
    "args",
    [
        ["house", "prefetch=-1"],
        ["house", "prefetch=7"],
        ["house", "prefetch=no"],
        ["stop", "prefetch=3"],
    ],
)
def test_depth_dispatch_rejects_invalid_or_nonfixture_options(args):
    with pytest.raises(RuntimeError):
        headless.dispatch(None, args)


def test_travel_dispatch_uses_separate_native_planner_fixture(monkeypatch):
    calls = []
    monkeypatch.setattr(headless, "run", lambda *args, **kwargs: calls.append((args, kwargs)))
    headless.dispatch(None, ["travel"])
    assert calls == [((None,), {"planner": True, "travel_only": True})]


def test_courtesy_pair_is_separate_from_population_qualification(monkeypatch):
    calls = []
    monkeypatch.setattr(headless, "run", lambda *args, **kwargs: calls.append((args, kwargs)))
    headless.dispatch(None, ["courtesy"])
    assert calls == [((None,), {"planner": True, "street_count": 2})]
    for args in (["courtesy", "32"], ["street", "2"]):
        with pytest.raises(RuntimeError):
            headless.dispatch(None, args)
    assert len(calls) == 1


@pytest.mark.parametrize(
    "action,expected",
    [
        ("navigation-check", {"navigation_check": True}),
        ("rest", {"planner": True, "rest": True}),
    ],
)
def test_native_fixture_dispatch_is_opt_in_and_separate(monkeypatch, action, expected):
    calls = []
    monkeypatch.setattr(headless, "run", lambda *args, **kwargs: calls.append((args, kwargs)))
    headless.dispatch(None, [action])
    assert calls == [((None,), expected)]


def test_rest_fixture_requires_planner_worker(tmp_path, monkeypatch):
    monkeypatch.setattr(headless, "running", lambda m: "")
    with pytest.raises(RuntimeError, match="rest_requires_planner"):
        headless.prepare(SimpleNamespace(ROOT=tmp_path), rest=True)


def test_navigation_report_does_not_promote_unavailable_door_to_pass():
    report = {
        "status": "passed",
        "navigation_cases": [
            {"name": "opposing_doorway", "status": "unavailable", "reason": "no_door"},
            {"name": "static_obstacle", "status": "unavailable", "reason": "no_pole"},
        ],
    }
    with pytest.raises(RuntimeError, match="qualification unavailable: no_door"):
        headless.validate_result(report, navigation_check=True)


def test_navigation_report_rejects_static_fixture_unavailability():
    report = {
        "status": "passed",
        "navigation_cases": [
            {"name": "opposing_doorway", "status": "passed"},
            {"name": "static_obstacle", "status": "unavailable", "reason": "no_pole"},
        ],
    }
    with pytest.raises(RuntimeError, match="passed static_obstacle"):
        headless.validate_result(report, navigation_check=True)
    report["navigation_cases"][1]["status"] = "passed"
    headless.validate_result(report, navigation_check=True)


@pytest.mark.parametrize("occupied,parked", [(1, 4), (0, 3)])
def test_partial_cleanup_rejects_incomplete_body_reconciliation(occupied, parked):
    with pytest.raises(RuntimeError, match="reconcile"):
        headless.validate_result(
            {
                "status": "passed",
                "occupied": occupied,
                "parked": parked,
                "constructed": 4,
                "cases": [{"name": "partial_setup_cleanup", "status": "passed"}],
            },
            cleanup_check=True,
        )


def test_partial_cleanup_requires_expected_failure_receipt():
    with pytest.raises(RuntimeError, match="reconcile"):
        headless.validate_result(
            {"status": "passed", "occupied": 0, "parked": 4, "constructed": 4}, cleanup_check=True
        )
    headless.validate_result(
        {
            "status": "passed",
            "occupied": 0,
            "parked": 4,
            "constructed": 4,
            "cases": [{"name": "partial_setup_cleanup", "status": "passed"}],
        },
        cleanup_check=True,
    )
