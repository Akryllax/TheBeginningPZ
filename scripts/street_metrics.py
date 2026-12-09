"""Out-of-process sampling and bounded render-window extraction for the opt-in street test."""

import json
import re
import subprocess
import time


def sample(podman, container):
    """Capture host/container costs outside the game thread; retain missing-sample evidence."""
    try:
        result = subprocess.run(
            [str(podman), "stats", "--no-stream", "--format", "json", container],
            capture_output=True,
            text=True,
            timeout=3,
        )
        if result.returncode:
            return {"time": time.time(), "available": False, "exit_code": result.returncode}
        return {"time": time.time(), "available": True, "container": json.loads(result.stdout)}
    except (OSError, subprocess.TimeoutExpired, ValueError) as error:
        return {"time": time.time(), "available": False, "error": type(error).__name__}


def render_windows(text):
    """Keep baseline/settling/active render callback histograms separately, with overflow explicit."""
    rows = []
    for line in text.splitlines():
        if "[AKRFrameWindow]" not in line:
            continue
        values = dict(re.findall(r"([a-z0-9_]+)=([^\s]+)", line))
        try:
            row = {
                k: int(values[k]) for k in ("phase", "actors", "n", "max_ms", "p95_ms", "p99_ms")
            }
            row["bins"] = {
                int(k): int(v) for k, v in (item.split(":") for item in values["bins"].split(","))
            }
            row["overflow_samples"] = row["bins"].get(250, 0)
            rows.append(row)
        except (KeyError, ValueError):
            rows.append({"unparsed": True})
    return {"measurement": "render_callback_interval_including_debug_overlay", "windows": rows}


def client_diagnostics(text):
    """Separate update gaps and network warnings from render cadence and ERROR counts."""
    updates = []
    warnings = {"null_object_packets": 0, "other": 0}
    examples = []
    for line in text.splitlines():
        if "WARN" in line:
            key = "null_object_packets" if "object is null" in line else "other"
            warnings[key] += 1
            if len(examples) < 8:
                examples.append(line[-320:])
        if "[AKRUpdateWindow]" not in line:
            continue
        values = dict(re.findall(r"([a-z0-9_]+)=([^\s]+)", line))
        try:
            updates.append(
                {
                    **{k: int(values[k]) for k in ("t", "n", "max_gap_ms")},
                    "stage": values["stage"],
                    "world_hours_advanced": float(values["world_hours_advanced"]),
                }
            )
        except (ValueError, KeyError):
            updates.append({"unparsed": True})
    return {
        "measurement": "client_OnTick_callback_gap_and_world_clock_progress",
        "update_windows": updates,
        "update_measurement_available": bool(updates),
        "warning_counts": warnings,
        "warning_examples": examples,
    }
