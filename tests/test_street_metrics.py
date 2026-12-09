"""Check that stress evidence preserves phase separation and missing measurements."""

import json
from pathlib import Path
import sys
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import street_metrics


def test_render_windows_keep_phases_and_overflow():
    text = "\n".join(
        f"[AKRFrameWindow] phase={phase} actors=32 n=3 max_ms=300 p95_ms=300 p99_ms=300 bins=16:2,250:1"
        for phase in (10, 11, 6)
    )
    report = street_metrics.render_windows(text)
    assert [row["phase"] for row in report["windows"]] == [10, 11, 6]
    assert all(row["overflow_samples"] == 1 for row in report["windows"])
    assert street_metrics.render_windows("no windows")["windows"] == []


def test_missing_stats_are_not_zero_usage(monkeypatch):
    monkeypatch.setattr(
        street_metrics.subprocess, "run", lambda *a, **k: SimpleNamespace(returncode=1)
    )
    assert street_metrics.sample("podman", "test")["available"] is False
    monkeypatch.setattr(
        street_metrics.subprocess,
        "run",
        lambda *a, **k: SimpleNamespace(returncode=0, stdout=json.dumps([{"mem_usage": "4GB"}])),
    )
    assert street_metrics.sample("podman", "test")["container"][0]["mem_usage"] == "4GB"


def test_update_gap_and_warning_counts_do_not_disappear_into_render_metrics():
    text = "\n".join(
        [
            "[AKRUpdateWindow] t=123 stage=CLEANING n=48 max_gap_ms=4100 world_hours_advanced=0.004",
            "WARN : Multiplayer ObjectModDataPacket.parse: object is null",
            "WARN : Multiplayer another warning",
        ]
    )
    result = street_metrics.client_diagnostics(text)
    assert result["update_windows"][0]["max_gap_ms"] == 4100
    assert result["warning_counts"] == {"null_object_packets": 1, "other": 1}
    assert result["update_measurement_available"] is True
    assert street_metrics.client_diagnostics("")["update_measurement_available"] is False
