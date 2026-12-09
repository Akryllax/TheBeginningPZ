"""Focused command and plan checks for watched civilian stabilization."""

from pathlib import Path
import sys

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import client_launch  # noqa: E402 - project-local scripts path added above
import civilian_encounter as encounter  # noqa: E402 - project-local scripts path added above
import pedestrian_ops  # noqa: E402 - project-local scripts path added above


def test_furniture_rest_is_one_bounded_hunter_free_case():
    case = encounter.planned_cases("rest")[0]
    assert case["scenario"] == "FURNITURE_REST"
    assert case["actors"] == 1
    assert case["timeout_seconds"] <= 300
    assert encounter.hunter_count(case) == 0


def test_stabilization_plan_has_the_fixed_cases_and_counts():
    cases = encounter.planned_cases("stabilization")
    assert [(case["scenario"], case["actors"]) for case in cases] == [
        ("FURNITURE_REST", 1),
        ("HOUSE_BLOCKED", 1),
        ("HOUSE_ROUTINE", 4),
        ("STREET_ROUTINE", 4),
    ]
    assert [case["timeout_seconds"] for case in cases] == [300, 300, 300, 180]
    assert sum(case["actors"] for case in cases) == 10
    assert all(encounter.hunter_count(case) == 0 for case in cases)
    assert all(case["hold_seconds"] == 8 for case in cases)
    assert encounter.has_street_case(cases)
    assert not encounter.has_street_case(encounter.planned_cases("batch"))
    with pytest.raises(ValueError, match="own counts"):
        encounter.planned_cases("stabilization", 4)


def test_street_definition_keeps_legacy_default_and_accepts_four_actor_duration():
    legacy = encounter.street_definition()
    assert (legacy["scenario"], legacy["actors"], legacy["timeout_seconds"]) == (
        "STREET_ROUTINE",
        32,
        600,
    )
    focused = encounter.street_definition(4, 180, 7)
    assert (focused["actors"], focused["timeout_seconds"], focused["seed"]) == (4, 180, 7)
    with pytest.raises(ValueError, match="4 or 32"):
        encounter.street_definition(1)
    with pytest.raises(ValueError, match="duration"):
        encounter.street_definition(4, 59)
    with pytest.raises(ValueError, match="duration"):
        encounter.street_definition(4, 1201)


def test_street_command_parsing_defaults_to_32_and_allows_four():
    legacy = encounter.parse_street_arguments([])
    focused = encounter.parse_street_arguments(
        ["--actors", "4", "--duration", "180", "--seed", "7"]
    )
    assert (legacy.actors, legacy.duration, legacy.seed) == (32, 600, 1)
    assert (focused.actors, focused.duration, focused.seed) == (4, 180, 7)


def test_32_actor_street_run_requires_dedicated_profile():
    encounter.require_street_profile(4, {"scope": "moving_encounter"})
    with pytest.raises(ValueError, match="street-create"):
        encounter.require_street_profile(32, {"scope": "moving_encounter"})
    encounter.require_street_profile(32, {"scope": "moving_encounter", "street": True})


def test_dispatch_routes_rest_and_four_actor_street_without_stress_profile(monkeypatch, tmp_path):
    receipt = {"watched_combat": {"scope": "moving_encounter"}}
    monkeypatch.setattr(encounter, "context", lambda _m: (receipt, tmp_path))
    calls = []
    monkeypatch.setattr(encounter, "run", lambda *args, **kwargs: calls.append((args, kwargs)))

    encounter.dispatch(object(), ["run", "rest"])
    encounter.dispatch(object(), ["run", "street", "--actors", "4", "--duration", "180"])

    assert calls[0][0][1:] == ("rest", 1)
    assert calls[1][0][1] == "street"
    assert calls[1][1] == {"actors": 4, "duration": 180, "seed": 1}


def test_dispatch_rejects_legacy_32_actor_run_without_street_profile(monkeypatch, tmp_path):
    receipt = {"watched_combat": {"scope": "moving_encounter"}}
    monkeypatch.setattr(encounter, "context", lambda _m: (receipt, tmp_path))
    monkeypatch.setattr(encounter, "run", lambda *_args, **_kwargs: None)

    with pytest.raises(ValueError, match="street-create"):
        encounter.dispatch(object(), ["run", "street"])


@pytest.mark.parametrize(
    "join_error",
    [
        RuntimeError("launch failed"),
        client_launch.ExistingClientError("client already running"),
    ],
)
def test_join_launch_failure_is_propagated_without_readiness_retry(
    monkeypatch, tmp_path, join_error
):
    monkeypatch.setattr(encounter, "context", lambda _m: ({}, tmp_path))
    handshake_calls = []
    join_calls = []

    def ready_handshake(_m, target):
        handshake_calls.append(target)
        return None, None, type("Hello", (), {"phase": "READY"})()

    def refused_join(_m):
        join_calls.append(True)
        raise join_error

    monkeypatch.setattr(encounter, "handshake", ready_handshake)
    monkeypatch.setattr(pedestrian_ops, "join", refused_join)
    monkeypatch.setattr(
        encounter.time,
        "sleep",
        lambda _seconds: pytest.fail("join failure must not enter readiness retry"),
    )

    with pytest.raises(type(join_error), match=str(join_error)):
        encounter.dispatch(object(), ["join"])

    assert handshake_calls == [tmp_path]
    assert join_calls == [True]
