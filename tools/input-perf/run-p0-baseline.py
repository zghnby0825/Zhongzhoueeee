#!/usr/bin/env python3
"""Plan or execute the disposable-emulator P0 input-performance baseline.

This script only orchestrates the existing measurement drivers. Its default mode
writes a dry-run plan and an invalid, machine-readable summary; it never touches a
device unless --execute-destructive-device-run is explicitly present.
"""
from __future__ import annotations

import argparse
import datetime as _datetime
import hashlib
import importlib.util
import json
import os
import platform
import re
import subprocess
import sys
import traceback
from pathlib import Path
from typing import Any

TOOL_DIR = Path(__file__).resolve().parent
_SPEC = importlib.util.spec_from_file_location("p0_report", TOOL_DIR / "p0_report.py")
if _SPEC is None or _SPEC.loader is None:
    raise RuntimeError("Cannot load p0_report.py")
p0_report = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(p0_report)

LABELS = ("before", "after")
SAMPLING_ORDER = {"labels": list(LABELS), "grouping": "all_trials_per_product", "order_confounded": True}
SCENARIOS = ("cadence_fresh_process", "rebind_immediate_input", "backend_completion_replay")
LOCAL_LONG_LIVED_SERIAL = "emulator-5574"
LOCAL_LONG_LIVED_AVD = "rime"
SERIAL = re.compile(r"emulator-\d+\Z")
AVD_NAME = re.compile(r"[A-Za-z0-9_.-]+\Z")
HEX40 = re.compile(r"[a-f0-9]{40}\Z")
HEX64 = re.compile(r"[a-f0-9]{64}\Z")


def utc_now() -> str:
    return _datetime.datetime.now(_datetime.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with Path(path).open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def write_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def artifact_record(path: Path) -> dict[str, str]:
    return {"path": str(path), "sha256": sha256_file(path)}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Exact disposable CI emulator serial; never a default device")
    parser.add_argument("--expected-avd-name", required=True, help="Exact disposable CI AVD name to verify before any device change")
    parser.add_argument("--apks", type=Path, required=True, help="Directory containing products.json, before/after APK pairs and commit records")
    parser.add_argument("--fixture", type=Path, required=True, help="Pinned frozen input fixture ZIP")
    parser.add_argument("--fixture-manifest", type=Path, required=True, help="Manifest containing fixture_sha256")
    parser.add_argument("--host", type=Path, required=True, help="Neutral editor host APK used by run-cadence.py")
    parser.add_argument("--output", type=Path, required=True, help="Empty output directory for plan, evidence and p0-summary.json")
    parser.add_argument("--trials", type=int, default=3, help="Fresh-process cadence trials per product, 1..100")
    parser.add_argument(
        "--execute-destructive-device-run",
        action="store_true",
        help="Actually execute child benchmarks that install/uninstall apps, clear app data and change settings on the explicitly verified disposable CI emulator; never use on rime/emulator-5574 or a personal AVD",
    )
    return parser


def cli_validation_errors(args: argparse.Namespace) -> list[dict[str, str]]:
    errors: list[dict[str, str]] = []
    if not SERIAL.fullmatch(args.serial):
        errors.append(p0_report.issue("invalid_serial", "$.serial", "--serial must explicitly match emulator-<number>"))
    if args.serial == LOCAL_LONG_LIVED_SERIAL or args.expected_avd_name == LOCAL_LONG_LIVED_AVD:
        errors.append(p0_report.issue(
            "non_disposable_local_avd",
            "$.device",
            "P0 baseline is restricted to disposable CI emulators; refusing the long-lived local rime/emulator-5574 AVD",
        ))
    if not AVD_NAME.fullmatch(args.expected_avd_name):
        errors.append(p0_report.issue("invalid_avd_name", "$.expected_avd_name", "--expected-avd-name must be an exact nonempty safe AVD name"))
    if not 0 < args.trials <= 100:
        errors.append(p0_report.issue("invalid_trials", "$.trials", "--trials must be between 1 and 100"))
    return errors


def script_identity(errors: list[dict[str, str]]) -> dict[str, dict[str, str]]:
    result: dict[str, dict[str, str]] = {}
    for name in ("run-p0-baseline.py", "run-cadence.py", "compare-rebind.py", "compare-apks.py", "p0_report.py", "legacy_perf.py", "touch_timing.py"):
        path = TOOL_DIR / name
        if path.is_file():
            result[name] = artifact_record(path)
        else:
            errors.append(p0_report.issue("artifact_missing", str(path), "Required performance tool script is missing"))
    return result


def _file_record(path: Path, errors: list[dict[str, str]], *, code_path: str | None = None) -> dict[str, str] | None:
    if not path.is_file():
        errors.append(p0_report.issue("artifact_missing", code_path or str(path), "Required input artifact is missing"))
        return None
    return artifact_record(path)


def collect_input_provenance(args: argparse.Namespace) -> tuple[dict[str, Any], dict[str, str], list[dict[str, str]]]:
    """Hash and statically cross-check all input artifacts without querying a device."""
    errors: list[dict[str, str]] = []
    provenance: dict[str, Any] = {"apks": {}, "sources": {}}
    paths = {
        "products_manifest": args.apks / "products.json",
        "harness": TOOL_DIR / "CadenceCandidateTapTest.kt",
        "fixture": args.fixture,
        "fixture_manifest": args.fixture_manifest,
        "neutral_host_apk": args.host,
    }
    records: dict[str, dict[str, str]] = {}
    for key, path in paths.items():
        record = _file_record(path, errors, code_path=f"$.provenance.{key}")
        if record is not None:
            records[key] = record
            provenance[key] = record
    products: dict[str, Any] | None = None
    products_path = paths["products_manifest"]
    if products_path.is_file():
        try:
            loaded = json.loads(products_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                products = loaded
            else:
                errors.append(p0_report.issue("artifact_invalid", str(products_path), "products.json must contain a JSON object"))
        except (OSError, json.JSONDecodeError) as error:
            errors.append(p0_report.issue("artifact_invalid", str(products_path), f"products.json cannot be read: {error}"))
    if products is not None:
        if products.get("protocol") != p0_report.CADENCE_PROTOCOL:
            errors.append(p0_report.issue("protocol_mismatch", str(products_path), "products.json must pin the fixed-cadence cached-targets v2 protocol"))
        harness_record = records.get("harness")
        if harness_record and products.get("harness_sha256") != harness_record["sha256"]:
            errors.append(p0_report.issue("artifact_hash_mismatch", str(products_path), "CadenceCandidateTapTest.kt does not match products.json harness_sha256"))
        manifest_apks = products.get("apks")
        if not isinstance(manifest_apks, dict):
            errors.append(p0_report.issue("artifact_invalid", str(products_path), "products.json must contain an apks object"))
            manifest_apks = {}
        manifest_sources = products.get("sources")
        if not isinstance(manifest_sources, dict):
            errors.append(p0_report.issue("artifact_invalid", str(products_path), "products.json must contain a sources object"))
            manifest_sources = {}
        for label in LABELS:
            label_record: dict[str, Any] = {}
            for part, filename in (("product_apk", label + ".apk"), ("test_apk", label + "-tests.apk")):
                path = args.apks / filename
                record = _file_record(path, errors, code_path=f"$.provenance.apks.{label}.{part}")
                if record is not None:
                    label_record[part] = record
                    expected_hash = manifest_apks.get(filename)
                    if not isinstance(expected_hash, str) or not HEX64.fullmatch(expected_hash):
                        errors.append(p0_report.issue("artifact_invalid", str(products_path), f"products.json lacks a SHA-256 entry for {filename}"))
                    elif expected_hash != record["sha256"]:
                        errors.append(p0_report.issue("artifact_hash_mismatch", str(path), f"{filename} does not match products.json"))
            if label_record:
                provenance["apks"][label] = label_record
            source = manifest_sources.get(label)
            if not isinstance(source, str) or not HEX40.fullmatch(source):
                errors.append(p0_report.issue("invalid_source_revision", str(products_path), f"products.json lacks a 40-character source revision for {label}"))
            else:
                provenance["sources"][label] = source
                commit_path = args.apks / (label + "-commit.txt")
                if not commit_path.is_file():
                    errors.append(p0_report.issue("artifact_missing", str(commit_path), "Commit record is missing"))
                else:
                    try:
                        commit = commit_path.read_text(encoding="utf-8").strip()
                    except OSError as error:
                        errors.append(p0_report.issue("artifact_invalid", str(commit_path), f"Commit record cannot be read: {error}"))
                    else:
                        if commit != source:
                            errors.append(p0_report.issue("artifact_hash_mismatch", str(commit_path), "Commit record does not match products.json source revision"))
    fixture_manifest_path = paths["fixture_manifest"]
    fixture_record = records.get("fixture")
    if fixture_manifest_path.is_file():
        try:
            fixture_manifest = json.loads(fixture_manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as error:
            errors.append(p0_report.issue("artifact_invalid", str(fixture_manifest_path), f"Fixture manifest cannot be read: {error}"))
        else:
            expected_fixture = fixture_manifest.get("fixture_sha256") if isinstance(fixture_manifest, dict) else None
            if not isinstance(expected_fixture, str) or not HEX64.fullmatch(expected_fixture):
                errors.append(p0_report.issue("artifact_invalid", str(fixture_manifest_path), "Fixture manifest lacks fixture_sha256"))
            elif fixture_record and expected_fixture != fixture_record["sha256"]:
                errors.append(p0_report.issue("artifact_hash_mismatch", str(args.fixture), "Fixture ZIP does not match its manifest"))
    scripts = script_identity(errors)
    orchestrator = scripts.get("run-p0-baseline.py", {"path": str(TOOL_DIR / "run-p0-baseline.py"), "sha256": "0" * 64})
    tools = {
        name: scripts[name]
        for name in ("run-cadence.py", "compare-rebind.py", "compare-apks.py")
        if name in scripts
    }
    environment = {
        "host": host_environment(),
        "device": {
            "serial": args.serial,
            "expected_avd_name": args.expected_avd_name,
        },
    }
    provenance["environment"] = environment
    identity = {
        "run_id": "p0-" + utc_now().replace(":", "").replace(".", ""),
        "created_utc": utc_now(),
        "mode": "execute" if args.execute_destructive_device_run else "dry_run",
        "host": host_environment(),
        "device": {
            "serial": args.serial,
            "expected_avd_name": args.expected_avd_name,
        },
        "orchestrator": orchestrator,
        "tools": tools,
    }
    return provenance, identity, errors


def host_environment() -> dict[str, Any]:
    env = {}
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(name):
            env[name] = os.environ[name]
    return {
        "os": platform.system() or os.name,
        "platform": platform.platform(),
        "python_version": platform.python_version(),
        "machine": platform.machine() or "unknown",
        "env": env,
    }


def scenario_skeleton(family: str, expected: dict[str, int], artifact_prefix: str) -> dict[str, Any]:
    return {
        "namespace": family + ".no_trace",
        "family": family,
        "trace_mode": "no_trace",
        "measurement_semantics": p0_report.SCENARIO_FAMILIES[family]["semantics"],
        "coverage": {"expected": expected, "completed": {}},
        "metrics": {label: {} for label in LABELS},
        "evidence_checks": {"child_passed": False},
        "collection_errors": [],
        "artifacts": {"output_prefix": artifact_prefix},
    }


def cadence_expected(trials: int) -> dict[str, int]:
    return {
        "before_trials": trials,
        "after_trials": trials,
        "before_rounds": trials * 6,
        "after_rounds": trials * 6,
    }


def rebind_expected() -> dict[str, int]:
    return {"before_rounds": 6, "after_rounds": 6}


def backend_expected() -> dict[str, int]:
    return {
        "before_words": 100,
        "after_words": 100,
        "before_commit_events": 100,
        "after_commit_events": 100,
    }


def build_steps(args: argparse.Namespace) -> list[dict[str, Any]]:
    cadence_out = args.output / "cadence"
    rebind_out = args.output / "rebind"
    backend_out = args.output / "backend"
    python = sys.executable
    cadence = [
        python,
        str(TOOL_DIR / "run-cadence.py"),
        "--serial", args.serial,
        "--expected-avd-name", args.expected_avd_name,
        "--allow-destructive-reset",
        "--apks", str(args.apks),
        "--fixture", str(args.fixture),
        "--host", str(args.host),
        "--output", str(cadence_out),
        "--trials", str(args.trials),
        "--order", ",".join(LABELS),
        "--fixture-manifest", str(args.fixture_manifest),
    ]
    rebind = [
        python,
        str(TOOL_DIR / "compare-rebind.py"),
        "--apks", str(args.apks),
        "--fixture", str(args.fixture),
        "--output", str(rebind_out),
        "--serial", args.serial,
        "--expected-avd-name", args.expected_avd_name,
        "--allow-destructive-reset",
    ]
    backend = [
        python,
        str(TOOL_DIR / "compare-apks.py"),
        str(args.apks / "before.apk"),
        str(args.apks / "after.apk"),
        str(args.apks / "before-tests.apk"),
        "--wanxiang", str(args.fixture),
        "--output", str(backend_out),
        "--after-tests", str(args.apks / "after-tests.apk"),
        "--serial", args.serial,
        "--expected-avd-name", args.expected_avd_name,
        "--allow-destructive-reset",
    ]
    return [
        {
            "order": 1,
            "scenario": "cadence_fresh_process",
            "script": str(TOOL_DIR / "run-cadence.py"),
            "argv": cadence,
            "output_dir": str(cadence_out),
            "measurement_owner": "run-cadence.py",
        },
        {
            "order": 2,
            "scenario": "rebind_immediate_input",
            "script": str(TOOL_DIR / "compare-rebind.py"),
            "argv": rebind,
            "output_dir": str(rebind_out),
            "measurement_owner": "compare-rebind.py",
        },
        {
            "order": 3,
            "scenario": "backend_completion_replay",
            "script": str(TOOL_DIR / "compare-apks.py"),
            "argv": backend,
            "output_dir": str(backend_out),
            "measurement_owner": "compare-apks.py",
        },
    ]


def build_plan(args: argparse.Namespace, steps: list[dict[str, Any]], preflight_errors: list[dict[str, str]]) -> dict[str, Any]:
    return {
        "schema": {"id": "org.fcitx.zhongzhou.input-perf.p0-plan", "version": 1},
        "created_utc": utc_now(),
        "mode": "execute" if args.execute_destructive_device_run else "dry_run",
        "destructive_execution_requested": bool(args.execute_destructive_device_run),
        "device": {"serial": args.serial, "expected_avd_name": args.expected_avd_name},
        "disposable_emulator_required": True,
        "local_long_lived_avd_forbidden": {"serial": LOCAL_LONG_LIVED_SERIAL, "avd_name": LOCAL_LONG_LIVED_AVD},
        "preflight_errors": preflight_errors,
        "steps": steps,
        "sampling_order": SAMPLING_ORDER,
        "refusal": None if args.execute_destructive_device_run else {
            "code": "execution_not_authorized",
            "message": "Dry-run plan only; child benchmarks would install/uninstall apps, clear app data and change settings. Re-run with --execute-destructive-device-run only on a verified disposable CI emulator.",
        },
    }


def adb_call(serial: str, *parts: str, timeout: int = 30) -> subprocess.CompletedProcess[str]:
    command = ["adb", "-s", serial, *map(str, parts)]
    try:
        return subprocess.run(command, text=True, capture_output=True, check=False, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise RuntimeError(f"adb preflight command failed before any benchmark child ran: {' '.join(command)}: {error}") from error


def verify_device_identity(args: argparse.Namespace) -> dict[str, Any]:
    """Read-only serial/state/AVD verification immediately before destructive child runs."""
    serial_result = adb_call(args.serial, "get-serialno")
    if serial_result.returncode != 0 or serial_result.stdout.strip() != args.serial:
        raise RuntimeError("Connected serial does not match --serial; no benchmark child started")
    state_result = adb_call(args.serial, "get-state")
    if state_result.returncode != 0 or state_result.stdout.strip() != "device":
        raise RuntimeError("The named disposable emulator is not online; no benchmark child started")
    name_result = adb_call(args.serial, "emu", "avd", "name")
    # Windows emulator-console output can use CR-CR-LF, which universal
    # newline decoding turns into empty lines. Compare every nonempty field.
    lines = [line.strip() for line in name_result.stdout.splitlines() if line.strip()]
    if lines and lines[-1] == "OK":
        lines.pop()
    if name_result.returncode != 0 or lines != [args.expected_avd_name]:
        raise RuntimeError("AVD name does not match --expected-avd-name; no benchmark child started")
    properties: dict[str, str] = {}
    for prop in ("ro.build.version.release", "ro.build.version.sdk", "ro.product.model", "ro.build.fingerprint"):
        result = adb_call(args.serial, "shell", "getprop", prop)
        if result.returncode == 0:
            properties[prop] = result.stdout.strip()
    return {
        "serial": args.serial,
        "expected_avd_name": args.expected_avd_name,
        "observed_avd_name": lines[0],
        "state": "device",
        "properties": properties,
    }


def run_child_step(step: dict[str, Any], log_dir: Path) -> dict[str, Any]:
    log_path = log_dir / (step["scenario"] + ".log")
    started = utc_now()
    try:
        completed = subprocess.run(
            step["argv"],
            text=True,
            capture_output=True,
            check=False,
            timeout=7200,
        )
        output = (completed.stdout or "") + (completed.stderr or "")
        result = {
            "returncode": completed.returncode,
            "passed": completed.returncode == 0,
            "started_utc": started,
            "finished_utc": utc_now(),
            "log": str(log_path),
        }
    except subprocess.TimeoutExpired as error:
        output = "TIMEOUT after 7200 seconds\n" + str(error) + "\n"
        if error.stdout:
            output += str(error.stdout)
        if error.stderr:
            output += str(error.stderr)
        result = {
            "returncode": None,
            "passed": False,
            "started_utc": started,
            "finished_utc": utc_now(),
            "log": str(log_path),
            "exception": "timeout",
        }
    except Exception as error:  # Preserve orchestration evidence even for spawn failures.
        output = "CHILD SPAWN FAILURE\n" + traceback.format_exc()
        result = {
            "returncode": None,
            "passed": False,
            "started_utc": started,
            "finished_utc": utc_now(),
            "log": str(log_path),
            "exception": repr(error),
        }
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.write_text(output, encoding="utf-8")
    return result


def initial_scenarios(args: argparse.Namespace) -> dict[str, Any]:
    return {
        "cadence_fresh_process.no_trace": scenario_skeleton("cadence_fresh_process", cadence_expected(args.trials), "cadence"),
        "rebind_immediate_input.no_trace": scenario_skeleton("rebind_immediate_input", rebind_expected(), "rebind"),
        "backend_completion_replay.no_trace": scenario_skeleton("backend_completion_replay", backend_expected(), "backend"),
    }


def make_summary(
    args: argparse.Namespace,
    identity: dict[str, Any],
    provenance: dict[str, Any],
    scenarios: dict[str, Any],
    collection_errors: list[dict[str, str]],
) -> dict[str, Any]:
    return {
        "schema": {"id": p0_report.SCHEMA_ID, "version": p0_report.SCHEMA_VERSION},
        "valid": False,
        "errors": [],
        "warnings": [],
        "identity": identity,
        "provenance": provenance,
        "scenarios": scenarios,
        "collection_errors": collection_errors,
        "extensions": {"sampling_order": SAMPLING_ORDER},
    }


def finalize_and_write_summary(args: argparse.Namespace, summary: dict[str, Any]) -> dict[str, Any]:
    final = p0_report.finalize_summary_document(summary)
    write_json(args.output / "p0-summary.json", final)
    return final


def run_baseline(args: argparse.Namespace) -> int:
    if args.output.exists() and any(args.output.iterdir()):
        raise ValueError("Output directory must be empty; preserve prior measurements and evidence.")
    args.output.mkdir(parents=True, exist_ok=True)
    preflight_errors = cli_validation_errors(args)
    provenance, identity, input_errors = collect_input_provenance(args)
    all_static_errors = [*preflight_errors, *input_errors]
    steps = build_steps(args)
    write_json(args.output / "plan.json", build_plan(args, steps, all_static_errors))
    collection_errors = [dict(error) for error in all_static_errors]
    scenarios = initial_scenarios(args)
    summary = make_summary(args, identity, provenance, scenarios, collection_errors)
    if all_static_errors:
        final = finalize_and_write_summary(args, summary)
        return 2
    if not args.execute_destructive_device_run:
        collection_errors.append(p0_report.issue(
            "execution_not_authorized",
            "$.collection_errors",
            "Dry-run only: no device query, installation, reset, settings change or measurement was executed; measurement coverage is invalid rather than zero",
        ))
        final = finalize_and_write_summary(args, summary)
        return 0

    try:
        device_details = verify_device_identity(args)
    except RuntimeError as error:
        collection_errors.append(p0_report.issue("device_preflight_failed", "$.provenance.environment.device", str(error)))
        final = finalize_and_write_summary(args, summary)
        return 2
    provenance["environment"]["device"].update(device_details)
    identity["device"]["observed_avd_name"] = device_details["observed_avd_name"]

    statuses: dict[str, dict[str, Any]] = {}
    failed_scenario: str | None = None
    for step in steps:
        status = run_child_step(step, args.output / "child-logs")
        statuses[step["scenario"]] = status
        if not status.get("passed"):
            failed_scenario = step["scenario"]
            collection_errors.append(p0_report.issue(
                "child_failed",
                status.get("log", step["script"]),
                f"{step['measurement_owner']} did not complete successfully; partial artifacts are preserved and coverage remains invalid rather than zero",
            ))
            break
    if failed_scenario is not None:
        for step in steps:
            if step["scenario"] not in statuses:
                collection_errors.append(p0_report.issue(
                    "scenario_not_executed",
                    step["script"],
                    f"Scenario {step['scenario']} was not started after {failed_scenario} failed",
                ))
    write_json(args.output / "child-status.json", statuses)

    sources = provenance.get("sources", {}) if isinstance(provenance.get("sources"), dict) else {}
    scenarios = {
        "cadence_fresh_process.no_trace": p0_report.build_cadence_scenario(
            args.output / "cadence",
            expected_trials=args.trials,
            expected_sources=sources,
            child_passed=statuses.get("cadence_fresh_process", {}).get("passed") is True,
            artifact_prefix="cadence",
        ),
        "rebind_immediate_input.no_trace": p0_report.build_rebind_scenario(
            args.output / "rebind",
            expected_sources=sources,
            child_passed=statuses.get("rebind_immediate_input", {}).get("passed") is True,
            artifact_prefix="rebind",
        ),
        "backend_completion_replay.no_trace": p0_report.build_backend_scenario(
            args.output / "backend",
            expected_sources=sources,
            child_passed=statuses.get("backend_completion_replay", {}).get("passed") is True,
            artifact_prefix="backend",
        ),
    }
    summary = make_summary(args, identity, provenance, scenarios, collection_errors)
    final = finalize_and_write_summary(args, summary)
    return 0 if final["valid"] else 2


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return run_baseline(args)
    except (ValueError, OSError) as error:
        rendered = json.dumps({"valid": False, "errors": [{"code": "orchestrator_error", "path": "$", "message": str(error)}]}, ensure_ascii=False, indent=2)
        sys.stderr.write(rendered + "\n")
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
