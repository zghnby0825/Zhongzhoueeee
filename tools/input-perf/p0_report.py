#!/usr/bin/env python3
"""Versioned P0 performance summary schema, validation, and artifact extraction.

The schema is deliberately small and strict about evidence: missing coverage or
missing samples are invalid, never zero; trace and untraced measurements live in
separate scenario namespaces; every metric keeps its own unit and semantics.
"""
from __future__ import annotations

import argparse
import copy
import json
import math
import re
import sys
from pathlib import Path
from typing import Any

SCHEMA_ID = "org.fcitx.zhongzhou.input-perf.p0-summary"
SCHEMA_VERSION = 1
LABELS = ("before", "after")
TRACE_MODES = ("no_trace", "trace")
CADENCE_PROTOCOL = "fixed_cadence_100ms_input_manager_async_cached_targets_v2"
BACKEND_METRIC_SEMANTIC = (
    "sendKey completion including adapter and native owner; not input-to-display latency"
)
REBIND_METRIC_SEMANTIC = (
    "UI-injected touch through observed backend/view/editor state; includes injection "
    "and polling; not frame presentation latency"
)
CADENCE_SCENARIO_SEMANTIC = (
    "fixed-cadence UI-injected first input and candidate taps after a fresh process; "
    "editor draw is an editor CPU-side callback timing, not input-to-photon latency"
)
REBIND_SCENARIO_SEMANTIC = (
    "immediate typing and first candidate commit after restartInput/rebind; observed "
    "backend/view/editor state includes injection and polling, not frame presentation latency"
)
BACKEND_SCENARIO_SEMANTIC = (
    "warm backend sendKey completion replay with ART allocation diagnostics; adapter "
    "and native-owner completion timing, not input-to-display latency"
)


def _ms_samples(semantics: str, nullable: bool = False) -> dict[str, Any]:
    return {
        "kind": "samples",
        "unit": "ms",
        "semantics": semantics,
        "nullable": nullable,
    }


def _ms_aggregate(semantics: str) -> dict[str, Any]:
    return {
        "kind": "aggregate",
        "unit": "ms",
        "semantics": semantics,
    }


def _count_aggregate(semantics: str) -> dict[str, Any]:
    return {
        "kind": "aggregate",
        "unit": "count",
        "semantics": semantics,
    }


METRIC_CATALOG: dict[str, dict[str, Any]] = {
    "injection_up_to_ime_dispatch": _ms_samples(
        "InputManager injection touch-up to IME dispatch; injection pipeline timing, not input-to-display latency"
    ),
    "ime_dispatch_up_to_commit_collector": _ms_samples(
        "IME touch-up dispatch to commit collection inside the harness; backend/adapter observed timing, not input-to-display latency"
    ),
    "ime_dispatch_up_to_editor_input_connection": _ms_samples(
        "IME touch-up dispatch to the editor InputConnection callback; editor-side observed timing, not frame presentation latency"
    ),
    "ime_dispatch_up_to_editor_change": _ms_samples(
        "IME touch-up dispatch to the editor text-change callback; editor CPU-side timing, not frame presentation latency"
    ),
    "ime_dispatch_up_to_editor_draw": _ms_samples(
        "IME touch-up dispatch to the editor draw callback; editor CPU-side callback timing, not input-to-photon latency"
    ),
    "ime_touch_up_handler": _ms_samples(
        "IME touch-up handler duration inside the instrumented input path; handler timing only, not end-to-end latency"
    ),
    "n_dispatch_up_to_preedit_collector": _ms_samples(
        "n-key touch-up dispatch to preedit collection; may be null when rapid input validly coalesces preedit, never zero-filled",
        nullable=True,
    ),
    "i_planned_up_to_dispatch": _ms_samples(
        "planned i-key touch-up time to actual IME dispatch; fixed-cadence scheduling accuracy, not user-perceived latency"
    ),
    "i_actual_inject_up_to_dispatch": _ms_samples(
        "actual injected i-key touch-up to IME dispatch; injection-to-dispatch timing only"
    ),
    "i_up_submission_lateness": _ms_samples(
        "actual i-key injection submission relative to the fixed-cadence plan; positive means late, negative means early"
    ),
    "first_touch_to_preedit_observed_ms": _ms_samples(
        "UI-injected first touch to observed preedit state; includes injection and polling; not frame presentation latency"
    ),
    "first_touch_to_candidate_view_bound_ms": _ms_samples(
        "UI-injected first touch to observed candidate-view binding; includes injection and polling; not frame presentation latency"
    ),
    "candidate_touch_to_editor_observed_ms": _ms_samples(
        "UI-injected candidate touch to observed editor text; includes injection and polling; not frame presentation latency"
    ),
    "p50_ms": _ms_aggregate(
        "sendKey completion p50 including adapter and native owner; not input-to-display latency"
    ),
    "p95_ms": _ms_aggregate(
        "sendKey completion p95 including adapter and native owner; not input-to-display latency"
    ),
    "p99_ms": _ms_aggregate(
        "sendKey completion p99 including adapter and native owner; not input-to-display latency"
    ),
    "entry_identity_changes": _count_aggregate(
        "input-method entry identity changes during warm replay; diagnostic count, not a latency"
    ),
    "art_objects_allocated": _count_aggregate(
        "ART objects allocated during warm replay; allocation diagnostic count, not a latency"
    ),
    "art_bytes_allocated": {
        "kind": "aggregate",
        "unit": "bytes",
        "semantics": "ART bytes allocated during warm replay; allocation diagnostic, not a latency",
    },
}

CADENCE_METRICS = (
    "injection_up_to_ime_dispatch",
    "ime_dispatch_up_to_commit_collector",
    "ime_dispatch_up_to_editor_input_connection",
    "ime_dispatch_up_to_editor_change",
    "ime_dispatch_up_to_editor_draw",
    "ime_touch_up_handler",
    "n_dispatch_up_to_preedit_collector",
    "i_planned_up_to_dispatch",
    "i_actual_inject_up_to_dispatch",
    "i_up_submission_lateness",
)
REBIND_METRICS = (
    "first_touch_to_preedit_observed_ms",
    "first_touch_to_candidate_view_bound_ms",
    "candidate_touch_to_editor_observed_ms",
)
BACKEND_METRICS = (
    "p50_ms",
    "p95_ms",
    "p99_ms",
    "entry_identity_changes",
    "art_objects_allocated",
    "art_bytes_allocated",
)

SCENARIO_FAMILIES: dict[str, dict[str, Any]] = {
    "cadence_fresh_process": {
        "metrics": CADENCE_METRICS,
        "semantics": CADENCE_SCENARIO_SEMANTIC,
    },
    "rebind_immediate_input": {
        "metrics": REBIND_METRICS,
        "semantics": REBIND_SCENARIO_SEMANTIC,
    },
    "backend_completion_replay": {
        "metrics": BACKEND_METRICS,
        "semantics": BACKEND_SCENARIO_SEMANTIC,
    },
}
REQUIRED_SCENARIO_NAMESPACES = tuple(
    family + ".no_trace" for family in SCENARIO_FAMILIES
)

HEX64 = re.compile(r"[a-f0-9]{64}\Z")
HEX40 = re.compile(r"[a-f0-9]{40}\Z")
SERIAL = re.compile(r"emulator-\d+\Z")
AVD_NAME = re.compile(r"[A-Za-z0-9_.-]+\Z")
UTC_TIMESTAMP = re.compile(
    r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z\Z"
)
NAMESPACE = re.compile(r"([a-z][a-z0-9_]*)\.(no_trace|trace)\Z")

TOP_FIELDS = {
    "schema",
    "valid",
    "errors",
    "warnings",
    "identity",
    "provenance",
    "scenarios",
    "collection_errors",
    "extensions",
}
SCENARIO_FIELDS = {
    "namespace",
    "family",
    "trace_mode",
    "measurement_semantics",
    "coverage",
    "metrics",
    "evidence_checks",
    "collection_errors",
    "artifacts",
    "extensions",
}
METRIC_FIELDS = {
    "kind",
    "unit",
    "semantics",
    "nullable",
    "samples",
    "sample_count",
    "missing_sample_count",
    "value",
    "extensions",
}
IDENTITY_TOOLS = ("run-cadence.py", "compare-rebind.py", "compare-apks.py")


def issue(code: str, path: str, message: str) -> dict[str, str]:
    return {"code": code, "path": path, "message": message}


def warning_issue(code: str, path: str, message: str) -> dict[str, str]:
    return {"code": code, "path": path, "message": message}


def _is_number(value: Any) -> bool:
    return type(value) is int or (isinstance(value, float) and math.isfinite(value))


def _require_object(value: Any, path: str, errors: list[dict[str, str]]) -> bool:
    if not isinstance(value, dict):
        errors.append(issue("invalid_type", path, "Expected an object"))
        return False
    return True


def _require_string(value: Any, path: str, errors: list[dict[str, str]], *, nonempty: bool = True) -> bool:
    if not isinstance(value, str) or (nonempty and not value):
        errors.append(issue("invalid_type", path, "Expected a nonempty string"))
        return False
    return True


def _unknown_fields(value: dict[str, Any], allowed: set[str], path: str, warnings: list[dict[str, str]]) -> None:
    for key in sorted(set(value) - allowed):
        warnings.append(warning_issue(
            "unknown_extension_field",
            f"{path}.{key}",
            "Unknown extension field; ignored for validity",
        ))


def _validate_artifact(record: Any, path: str, errors: list[dict[str, str]]) -> None:
    if not _require_object(record, path, errors):
        return
    if not _require_string(record.get("path"), path + ".path", errors):
        return
    digest = record.get("sha256")
    if not isinstance(digest, str) or not HEX64.fullmatch(digest):
        errors.append(issue("invalid_hash", path + ".sha256", "Expected a lowercase SHA-256 hex digest"))


def _validate_identity(identity: Any, errors: list[dict[str, str]], warnings: list[dict[str, str]]) -> None:
    path = "$.identity"
    if not _require_object(identity, path, errors):
        return
    required = ("run_id", "created_utc", "mode", "host", "device", "orchestrator", "tools")
    for key in required:
        if key not in identity:
            errors.append(issue("missing_required_field", f"{path}.{key}", "Required identity field is missing"))
    if "run_id" in identity:
        _require_string(identity.get("run_id"), path + ".run_id", errors)
    created = identity.get("created_utc")
    if "created_utc" in identity and (not isinstance(created, str) or not UTC_TIMESTAMP.fullmatch(created)):
        errors.append(issue("invalid_timestamp", path + ".created_utc", "Expected an ISO-8601 UTC timestamp ending in Z"))
    if "mode" in identity and identity.get("mode") not in ("dry_run", "execute"):
        errors.append(issue("invalid_mode", path + ".mode", "Mode must be dry_run or execute"))
    host = identity.get("host")
    if "host" in identity:
        if _require_object(host, path + ".host", errors):
            for key in ("os", "python_version", "machine"):
                if key not in host:
                    errors.append(issue("missing_required_field", f"{path}.host.{key}", "Required host identity field is missing"))
                else:
                    _require_string(host.get(key), f"{path}.host.{key}", errors)
    device = identity.get("device")
    if "device" in identity:
        if _require_object(device, path + ".device", errors):
            serial = device.get("serial")
            avd = device.get("expected_avd_name")
            if not isinstance(serial, str) or not SERIAL.fullmatch(serial):
                errors.append(issue("invalid_serial", path + ".device.serial", "Serial must explicitly match emulator-<number>"))
            if not isinstance(avd, str) or not AVD_NAME.fullmatch(avd):
                errors.append(issue("invalid_avd_name", path + ".device.expected_avd_name", "Expected exact nonempty AVD name"))
            if serial == "emulator-5574" or avd == "rime":
                errors.append(issue(
                    "non_disposable_local_avd",
                    path + ".device",
                    "P0 evidence must come from a disposable CI emulator, not the long-lived local rime/emulator-5574 AVD",
                ))
    orchestrator = identity.get("orchestrator")
    if "orchestrator" in identity:
        _validate_artifact(orchestrator, path + ".orchestrator", errors)
    tools = identity.get("tools")
    if "tools" in identity:
        if _require_object(tools, path + ".tools", errors):
            for name in IDENTITY_TOOLS:
                if name not in tools:
                    errors.append(issue("missing_required_field", f"{path}.tools.{name}", "Required child-tool identity is missing"))
                else:
                    _validate_artifact(tools[name], f"{path}.tools.{name}", errors)
            for name in sorted(set(tools) - set(IDENTITY_TOOLS)):
                warnings.append(warning_issue(
                    "unknown_extension_field",
                    f"{path}.tools.{name}",
                    "Additional tool identity; ignored for validity",
                ))


def _validate_provenance(provenance: Any, errors: list[dict[str, str]], warnings: list[dict[str, str]]) -> None:
    path = "$.provenance"
    if not _require_object(provenance, path, errors):
        return
    artifact_keys = ("products_manifest", "harness", "fixture", "fixture_manifest", "neutral_host_apk")
    for key in artifact_keys:
        if key not in provenance:
            errors.append(issue("missing_required_field", f"{path}.{key}", "Required provenance artifact is missing"))
        else:
            _validate_artifact(provenance[key], f"{path}.{key}", errors)
    apks = provenance.get("apks")
    if not isinstance(apks, dict):
        errors.append(issue("missing_required_field", path + ".apks", "APK provenance is missing"))
    else:
        for label in LABELS:
            label_record = apks.get(label)
            label_path = f"{path}.apks.{label}"
            if not isinstance(label_record, dict):
                errors.append(issue("missing_required_field", label_path, "APK provenance label is missing"))
                continue
            for part in ("product_apk", "test_apk"):
                if part not in label_record:
                    errors.append(issue("missing_required_field", f"{label_path}.{part}", "APK provenance entry is missing"))
                else:
                    _validate_artifact(label_record[part], f"{label_path}.{part}", errors)
    sources = provenance.get("sources")
    if not isinstance(sources, dict):
        errors.append(issue("missing_required_field", path + ".sources", "Source revision provenance is missing"))
    else:
        for label in LABELS:
            revision = sources.get(label)
            if not isinstance(revision, str) or not HEX40.fullmatch(revision):
                errors.append(issue("invalid_source_revision", f"{path}.sources.{label}", "Expected a 40-character lowercase commit SHA"))
    environment = provenance.get("environment")
    env_path = path + ".environment"
    if not isinstance(environment, dict):
        errors.append(issue("missing_required_field", env_path, "Host/device environment provenance is missing"))
    else:
        host = environment.get("host")
        if not isinstance(host, dict):
            errors.append(issue("missing_required_field", env_path + ".host", "Host environment is missing"))
        else:
            for key in ("os", "python_version", "machine"):
                if key not in host:
                    errors.append(issue("missing_required_field", f"{env_path}.host.{key}", "Host environment field is missing"))
                else:
                    _require_string(host.get(key), f"{env_path}.host.{key}", errors)
        device = environment.get("device")
        if not isinstance(device, dict):
            errors.append(issue("missing_required_field", env_path + ".device", "Device environment is missing"))
        else:
            if not isinstance(device.get("serial"), str) or not SERIAL.fullmatch(device.get("serial")):
                errors.append(issue("invalid_serial", env_path + ".device.serial", "Serial must explicitly match emulator-<number>"))
            if not isinstance(device.get("expected_avd_name"), str) or not AVD_NAME.fullmatch(device.get("expected_avd_name")):
                errors.append(issue("invalid_avd_name", env_path + ".device.expected_avd_name", "Expected exact nonempty AVD name"))
            if device.get("serial") == "emulator-5574" or device.get("expected_avd_name") == "rime":
                errors.append(issue(
                    "non_disposable_local_avd",
                    env_path + ".device",
                    "P0 evidence must come from a disposable CI emulator, not the long-lived local rime/emulator-5574 AVD",
                ))
            if "properties" in device and not isinstance(device["properties"], dict):
                errors.append(issue("invalid_type", env_path + ".device.properties", "Device properties must be an object when present"))


def _validate_coverage(coverage: Any, path: str, errors: list[dict[str, str]]) -> None:
    if not _require_object(coverage, path, errors):
        return
    expected = coverage.get("expected")
    completed = coverage.get("completed")
    if not isinstance(expected, dict) or not expected:
        errors.append(issue("coverage_missing", path + ".expected", "Expected coverage must be a nonempty object"))
        return
    if not isinstance(completed, dict) or not completed:
        errors.append(issue("coverage_missing", path + ".completed", "Completed coverage is missing; it is invalid rather than zero"))
        return

    def check(expected_node: Any, completed_node: Any, node_path: str) -> None:
        if isinstance(expected_node, dict):
            if not isinstance(completed_node, dict):
                errors.append(issue("coverage_missing", node_path, "Completed coverage branch is missing; it is invalid rather than zero"))
                return
            for key, child_expected in expected_node.items():
                child_path = f"{node_path}.{key}"
                if key not in completed_node:
                    errors.append(issue("coverage_missing", child_path, "Completed coverage entry is missing; it is invalid rather than zero"))
                else:
                    check(child_expected, completed_node[key], child_path)
            return
        if not isinstance(expected_node, int) or isinstance(expected_node, bool) or expected_node < 0:
            errors.append(issue("invalid_coverage", node_path, "Expected coverage must use nonnegative integer counts"))
            return
        if not isinstance(completed_node, int) or isinstance(completed_node, bool) or completed_node < 0:
            errors.append(issue("coverage_missing", node_path, "Completed coverage count is missing or invalid; it is invalid rather than zero"))
            return
        if completed_node != expected_node:
            errors.append(issue(
                "coverage_incomplete",
                node_path,
                f"Completed coverage {completed_node} does not reach expected coverage {expected_node}",
            ))

    for key, expected_value in expected.items():
        if key not in completed:
            errors.append(issue("coverage_missing", f"{path}.completed.{key}", "Completed coverage entry is missing; it is invalid rather than zero"))
        else:
            check(expected_value, completed[key], f"{path}.completed.{key}")


def _validate_metric(metric: Any, path: str, metric_name: str, errors: list[dict[str, str]], warnings: list[dict[str, str]]) -> None:
    if not _require_object(metric, path, errors):
        return
    _unknown_fields(metric, METRIC_FIELDS, path, warnings)
    kind = metric.get("kind")
    if kind not in ("samples", "aggregate"):
        errors.append(issue("invalid_metric_kind", path + ".kind", "Metric kind must be samples or aggregate"))
    unit = metric.get("unit")
    semantics = metric.get("semantics")
    if not isinstance(unit, str) or not unit:
        errors.append(issue("invalid_metric_unit", path + ".unit", "Metric unit is missing"))
    if not isinstance(semantics, str) or not semantics:
        errors.append(issue("invalid_metric_semantics", path + ".semantics", "Metric semantics are missing"))
    catalog = METRIC_CATALOG.get(metric_name)
    # Offsets from a planned timestamp can be early. Elapsed durations and counts start at zero.
    nonnegative = catalog is not None and metric_name not in ("i_planned_up_to_dispatch", "i_up_submission_lateness")
    if catalog is None:
        warnings.append(warning_issue(
            "unknown_extension_metric",
            path,
            "Metric is not in the versioned P0 catalog; its declared unit and semantics were not rejected",
        ))
    else:
        if kind != catalog["kind"]:
            errors.append(issue("invalid_metric_kind", path + ".kind", f"Metric must be kind {catalog['kind']}"))
        if unit != catalog["unit"]:
            errors.append(issue("invalid_metric_unit", path + ".unit", f"Metric unit must be {catalog['unit']}"))
        if semantics != catalog["semantics"]:
            errors.append(issue("invalid_metric_semantics", path + ".semantics", "Metric semantics do not match the versioned P0 contract"))
    if kind == "samples":
        nullable = metric.get("nullable")
        if not isinstance(nullable, bool):
            errors.append(issue("invalid_type", path + ".nullable", "Sample metrics must declare nullable as a boolean"))
            nullable = False
        if catalog is not None and nullable != bool(catalog.get("nullable", False)):
            errors.append(issue(
                "invalid_metric_nullable",
                path + ".nullable",
                "Metric nullability does not match the versioned P0 contract",
            ))
        samples = metric.get("samples")
        if not isinstance(samples, list):
            errors.append(issue("samples_missing", path + ".samples", "Samples are missing; they are invalid rather than zero"))
            return
        if not samples:
            errors.append(issue("samples_missing", path + ".samples", "Sample list is empty; it is invalid rather than zero"))
        actual_count = 0
        missing_count = 0
        for index, sample in enumerate(samples):
            if sample is None:
                missing_count += 1
                if not nullable:
                    errors.append(issue("invalid_sample", f"{path}.samples[{index}]", "Null sample is not allowed for this metric"))
            elif _is_number(sample):
                actual_count += 1
                if nonnegative and sample < 0:
                    errors.append(issue("invalid_sample", f"{path}.samples[{index}]", "Expected a nonnegative measurement"))
            else:
                errors.append(issue("invalid_sample", f"{path}.samples[{index}]", "Samples must be numbers, or null only when explicitly nullable"))
        declared_count = metric.get("sample_count")
        declared_missing = metric.get("missing_sample_count")
        if not isinstance(declared_count, int) or isinstance(declared_count, bool):
            errors.append(issue("samples_missing", path + ".sample_count", "sample_count is missing or invalid"))
        elif declared_count != actual_count:
            errors.append(issue("sample_count_mismatch", path + ".sample_count", "sample_count does not match the non-null samples"))
        if not isinstance(declared_missing, int) or isinstance(declared_missing, bool):
            errors.append(issue("samples_missing", path + ".missing_sample_count", "missing_sample_count is missing or invalid"))
        elif declared_missing != missing_count:
            errors.append(issue("sample_count_mismatch", path + ".missing_sample_count", "missing_sample_count does not match null samples"))
        if actual_count == 0:
            errors.append(issue("samples_missing", path + ".samples", "No non-null samples are present; missing evidence is invalid rather than zero"))
        if "value" in metric:
            errors.append(issue("invalid_metric_shape", path + ".value", "Sample metrics must not also carry an aggregate value"))
    elif kind == "aggregate":
        if not _is_number(metric.get("value")):
            errors.append(issue("metric_value_missing", path + ".value", "Aggregate metric value is missing; it is invalid rather than zero"))
        elif nonnegative and metric["value"] < 0:
            errors.append(issue("invalid_metric_value", path + ".value", "Expected a nonnegative measurement"))
        if "samples" in metric or "sample_count" in metric or "missing_sample_count" in metric:
            errors.append(issue("invalid_metric_shape", path, "Aggregate metrics must not carry sample arrays or sample counts"))


def _validate_scenario(key: str, scenario: Any, errors: list[dict[str, str]], warnings: list[dict[str, str]]) -> None:
    path = f"$.scenarios.{key}"
    if not _require_object(scenario, path, errors):
        return
    _unknown_fields(scenario, SCENARIO_FIELDS, path, warnings)
    namespace = scenario.get("namespace")
    if namespace != key:
        errors.append(issue("namespace_mismatch", path + ".namespace", "Scenario namespace must equal its object key"))
    match = NAMESPACE.fullmatch(namespace) if isinstance(namespace, str) else None
    if match is None:
        errors.append(issue("invalid_namespace", path + ".namespace", "Namespace must be <family>.<no_trace|trace>"))
        family, suffix_trace = None, None
    else:
        family, suffix_trace = match.group(1), match.group(2)
    if scenario.get("family") != family:
        errors.append(issue("namespace_mismatch", path + ".family", "Scenario family must match its namespace"))
    trace_mode = scenario.get("trace_mode")
    if trace_mode not in TRACE_MODES:
        errors.append(issue("invalid_trace_mode", path + ".trace_mode", "trace_mode must be no_trace or trace"))
    elif suffix_trace is not None and trace_mode != suffix_trace:
        errors.append(issue("trace_mode_mixed", path + ".trace_mode", "Scenario trace mode must match its namespace suffix"))
    if "trace_modes" in scenario:
        modes = scenario.get("trace_modes")
        if not isinstance(modes, list) or len(modes) != 1 or modes[0] != trace_mode:
            errors.append(issue("trace_mode_mixed", path + ".trace_modes", "Trace and no-trace measurements must remain in separate scenario namespaces"))
    if not isinstance(scenario.get("measurement_semantics"), str) or not scenario.get("measurement_semantics"):
        errors.append(issue("invalid_metric_semantics", path + ".measurement_semantics", "Scenario measurement semantics are missing"))
    family_info = SCENARIO_FAMILIES.get(family or "")
    if family_info is None:
        warnings.append(warning_issue("unknown_scenario_family", path, "Unknown extension scenario family; core metric requirements do not apply"))
    elif scenario.get("measurement_semantics") != family_info["semantics"]:
        errors.append(issue("invalid_metric_semantics", path + ".measurement_semantics", "Scenario semantics do not match the versioned P0 contract"))
    if "coverage" not in scenario:
        errors.append(issue("coverage_missing", path + ".coverage", "Coverage is missing; it is invalid rather than zero"))
    else:
        _validate_coverage(scenario.get("coverage"), path + ".coverage", errors)
    checks = scenario.get("evidence_checks")
    if not isinstance(checks, dict) or not checks:
        errors.append(issue("evidence_check_missing", path + ".evidence_checks", "Evidence checks are missing"))
    else:
        for check_name, value in checks.items():
            if not isinstance(value, bool):
                errors.append(issue("invalid_evidence_check", f"{path}.evidence_checks.{check_name}", "Evidence checks must be boolean"))
            elif value is not True:
                errors.append(issue("evidence_check_failed", f"{path}.evidence_checks.{check_name}", "Required evidence check is false"))
    collection_errors = scenario.get("collection_errors", [])
    if collection_errors is None:
        collection_errors = []
    if not isinstance(collection_errors, list):
        errors.append(issue("invalid_type", path + ".collection_errors", "collection_errors must be a list"))
    else:
        for index, item in enumerate(collection_errors):
            if not isinstance(item, dict) or not isinstance(item.get("code"), str) or not isinstance(item.get("message"), str):
                errors.append(issue("invalid_type", f"{path}.collection_errors[{index}]", "Collection errors must contain code and message strings"))
            else:
                errors.append(issue(
                    item["code"],
                    item.get("path") if isinstance(item.get("path"), str) else f"{path}.collection_errors[{index}]",
                    item["message"],
                ))
    metrics = scenario.get("metrics")
    if not isinstance(metrics, dict) or not metrics:
        errors.append(issue("metrics_missing", path + ".metrics", "Scenario metrics are missing"))
        return
    for label in LABELS:
        label_metrics = metrics.get(label)
        label_path = f"{path}.metrics.{label}"
        if not isinstance(label_metrics, dict) or not label_metrics:
            errors.append(issue("metrics_missing", label_path, "Metrics for required label are missing"))
            continue
        required_metrics = family_info["metrics"] if family_info else ()
        for metric_name in required_metrics:
            if metric_name not in label_metrics:
                errors.append(issue("metric_missing", f"{label_path}.{metric_name}", "Required P0 metric is missing"))
        for metric_name, metric in label_metrics.items():
            _validate_metric(metric, f"{label_path}.{metric_name}", metric_name, errors, warnings)
    for label in sorted(set(metrics) - set(LABELS)):
        warnings.append(warning_issue(
            "unknown_extension_field",
            f"{path}.metrics.{label}",
            "Additional metric label; ignored for core validity",
        ))


def _validate_issue_list(value: Any, path: str, errors: list[dict[str, str]], field_name: str) -> None:
    if not isinstance(value, list):
        errors.append(issue("invalid_type", path, f"{field_name} must be a list"))
        return
    for index, item in enumerate(value):
        if not isinstance(item, dict):
            errors.append(issue("invalid_type", f"{path}[{index}]", f"{field_name} entries must be objects"))
            continue
        for key in ("code", "path", "message"):
            if not isinstance(item.get(key), str) or not item.get(key):
                errors.append(issue("invalid_type", f"{path}[{index}].{key}", f"{field_name} entries require nonempty {key}"))


def assess_summary_document(document: Any) -> dict[str, Any]:
    """Return machine-readable validation independent of the document's declared valid flag."""
    errors: list[dict[str, str]] = []
    warnings: list[dict[str, str]] = []
    if not isinstance(document, dict):
        return {
            "valid": False,
            "errors": [issue("invalid_type", "$", "Summary document must be a JSON object")],
            "warnings": [],
        }
    _unknown_fields(document, TOP_FIELDS, "$", warnings)
    extensions = document.get("extensions")
    sampling = extensions.get("sampling_order") if isinstance(extensions, dict) else None
    if isinstance(sampling, dict) and sampling.get("order_confounded") is True:
        warnings.append(warning_issue("product_order_confounded", "$.extensions.sampling_order",
                                      "Products ran in fixed order. Changes in temperature or load can contribute to their differences."))
    schema = document.get("schema")
    if not isinstance(schema, dict):
        errors.append(issue("missing_required_field", "$.schema", "Versioned schema object is missing"))
    else:
        if schema.get("id") != SCHEMA_ID:
            errors.append(issue("schema_mismatch", "$.schema.id", f"Schema id must be {SCHEMA_ID}"))
        if schema.get("version") != SCHEMA_VERSION:
            errors.append(issue("schema_mismatch", "$.schema.version", f"Schema version must be {SCHEMA_VERSION}"))
    if "identity" not in document:
        errors.append(issue("missing_required_field", "$.identity", "Identity is missing"))
    else:
        _validate_identity(document.get("identity"), errors, warnings)
    if "provenance" not in document:
        errors.append(issue("missing_required_field", "$.provenance", "Provenance is missing"))
    else:
        _validate_provenance(document.get("provenance"), errors, warnings)
    scenarios = document.get("scenarios")
    if not isinstance(scenarios, dict):
        errors.append(issue("missing_required_field", "$.scenarios", "Scenarios object is missing"))
    else:
        for namespace in REQUIRED_SCENARIO_NAMESPACES:
            if namespace not in scenarios:
                errors.append(issue("scenario_missing", f"$.scenarios.{namespace}", "Required no-trace P0 scenario is missing"))
        for key, scenario in scenarios.items():
            _validate_scenario(key, scenario, errors, warnings)
    collection_errors = document.get("collection_errors", [])
    if collection_errors is None:
        collection_errors = []
    if not isinstance(collection_errors, list):
        errors.append(issue("invalid_type", "$.collection_errors", "collection_errors must be a list"))
    else:
        for index, item in enumerate(collection_errors):
            if not isinstance(item, dict) or not isinstance(item.get("code"), str) or not isinstance(item.get("message"), str):
                errors.append(issue("invalid_type", f"$.collection_errors[{index}]", "Collection errors must contain code and message strings"))
            else:
                errors.append(issue(
                    item["code"],
                    item.get("path") if isinstance(item.get("path"), str) else f"$.collection_errors[{index}]",
                    item["message"],
                ))
    if "valid" not in document or not isinstance(document.get("valid"), bool):
        errors.append(issue("missing_required_field", "$.valid", "Declared valid boolean is missing"))
    if "errors" not in document:
        errors.append(issue("missing_required_field", "$.errors", "Machine-readable errors list is missing"))
    else:
        _validate_issue_list(document.get("errors"), "$.errors", errors, "errors")
    if "warnings" not in document:
        errors.append(issue("missing_required_field", "$.warnings", "Machine-readable warnings list is missing"))
    else:
        _validate_issue_list(document.get("warnings"), "$.warnings", errors, "warnings")
    if isinstance(document.get("valid"), bool) and isinstance(document.get("errors"), list):
        declared_has_errors = bool(document.get("errors"))
        if document["valid"] and declared_has_errors:
            errors.append(issue("declared_valid_inconsistent", "$.valid", "valid=true cannot coexist with nonempty errors"))
        if not document["valid"] and not declared_has_errors:
            errors.append(issue("declared_valid_inconsistent", "$.valid", "valid=false must carry machine-readable error reasons"))
    return {"valid": not errors, "errors": errors, "warnings": warnings}


def validate_summary_document(document: Any) -> dict[str, Any]:
    """Validate a p0-summary JSON document and return machine-readable reasons."""
    return assess_summary_document(document)


def finalize_summary_document(document: dict[str, Any]) -> dict[str, Any]:
    """Return a copy whose valid/errors/warnings fields are the actual assessment.

    The probe is internally consistent so that assess_summary_document can also
    enforce declared valid/errors consistency for externally supplied documents
    without making every finalized document invalid by construction.
    """
    result = copy.deepcopy(document)
    probe = copy.deepcopy(result)
    probe["valid"] = True
    probe["errors"] = []
    probe["warnings"] = []
    assessment = assess_summary_document(probe)
    result["valid"] = assessment["valid"]
    result["errors"] = assessment["errors"]
    result["warnings"] = assessment["warnings"]
    return result


def metric_from_samples(metric_name: str, samples: list[Any]) -> dict[str, Any]:
    catalog = METRIC_CATALOG[metric_name]
    return {
        "kind": "samples",
        "unit": catalog["unit"],
        "semantics": catalog["semantics"],
        "nullable": catalog.get("nullable", False),
        "samples": list(samples),
        "sample_count": sum(1 for sample in samples if sample is not None),
        "missing_sample_count": sum(1 for sample in samples if sample is None),
    }


def metric_from_aggregate(metric_name: str, value: Any) -> dict[str, Any]:
    catalog = METRIC_CATALOG[metric_name]
    return {
        "kind": "aggregate",
        "unit": catalog["unit"],
        "semantics": catalog["semantics"],
        "value": value,
    }


def _load_json_file(path: Path) -> tuple[Any | None, dict[str, str] | None]:
    try:
        return json.loads(path.read_text(encoding="utf-8")), None
    except FileNotFoundError:
        return None, issue("artifact_missing", str(path), "Required measurement artifact is missing")
    except (OSError, json.JSONDecodeError) as error:
        return None, issue("artifact_invalid", str(path), f"Measurement artifact cannot be read as JSON: {error}")


def _artifact_display(prefix: str | None, name: str, fallback: Path) -> str:
    if prefix is None:
        return str(fallback)
    return prefix.rstrip("/") + "/" + name


def _cadence_metrics(rows: list[dict[str, Any]]) -> dict[str, Any]:
    metrics = {}
    for metric_name in CADENCE_METRICS:
        samples = [row[metric_name] for row in rows if metric_name in row]
        if samples:
            metrics[metric_name] = metric_from_samples(metric_name, samples)
    return metrics


def build_cadence_scenario(
    artifact_dir: Path,
    *,
    expected_trials: int,
    expected_rounds_per_trial: int = 6,
    expected_sources: dict[str, str] | None = None,
    child_passed: bool = False,
    artifact_prefix: str | None = None,
) -> dict[str, Any]:
    """Extract fixed-cadence evidence without filling missing rounds or samples."""
    artifact_dir = Path(artifact_dir)
    comparison_path = artifact_dir / "comparison.json"
    manifest_path = artifact_dir / "run-manifest.json"
    collection_errors: list[dict[str, str]] = []
    comparison, error = _load_json_file(comparison_path)
    if error:
        collection_errors.append(error)
    manifest, manifest_error = _load_json_file(manifest_path)
    if manifest_error:
        collection_errors.append(manifest_error)
    profile = isinstance(manifest, dict) and manifest.get("profile") is True
    trace_mode = "trace" if profile else "no_trace"
    namespace = "cadence_fresh_process." + trace_mode
    expected: dict[str, int] = {}
    completed: dict[str, int] = {}
    metrics: dict[str, dict[str, Any]] = {}
    trial_lists: dict[str, list[Any]] = {}
    expected_round_ids = list(range(1, expected_rounds_per_trial + 1))
    group_round_ids = {
        "cold_first_round": [1],
        "warm_subsequent_rounds": expected_round_ids[1:],
    }
    groups = {
        name: {
            "measurement_semantics": semantics,
            "coverage": {"expected": {}, "completed": {}},
            "metrics": {label: {} for label in LABELS},
        }
        for name, semantics in (
            ("cold_first_round", "round == 1 in each fresh-process trial; process cold, not OS page-cache cold"),
            ("warm_subsequent_rounds", "round >= 2 in the same process; subsequent input rounds, not additional fresh processes"),
        )
    }
    trial_records: dict[str, list[dict[str, Any]]] = {label: [] for label in LABELS}
    for label in LABELS:
        expected[f"{label}_trials"] = expected_trials
        expected[f"{label}_rounds"] = expected_trials * expected_rounds_per_trial
        for name, round_ids in group_round_ids.items():
            count = expected_trials * len(round_ids)
            expected[f"{label}_{name}_rounds"] = count
            groups[name]["coverage"]["expected"][f"{label}_rounds"] = count
        trial_lists[label] = []
    if isinstance(comparison, dict):
        for label in LABELS:
            trials = comparison.get(label)
            if isinstance(trials, list):
                trial_lists[label] = trials
                completed[f"{label}_trials"] = len(trials)
                completed[f"{label}_rounds"] = sum(
                    len(trial.get("timings_ms", []))
                    for trial in trials
                    if isinstance(trial, dict) and isinstance(trial.get("timings_ms"), list)
                )
            else:
                collection_errors.append(issue(
                    "artifact_incomplete",
                    str(comparison_path),
                    f"Cadence comparison is missing a trial list for {label}",
                ))
    for label in LABELS:
        rows: list[dict[str, Any]] = []
        grouped_rows: dict[str, list[dict[str, Any]]] = {name: [] for name in groups}
        observed_timings = False
        for trial_index, trial in enumerate(trial_lists[label], start=1):
            trial_path = f"{comparison_path}:{label}[{trial_index - 1}].timings_ms"
            timings = trial.get("timings_ms") if isinstance(trial, dict) else None
            record: dict[str, Any] = {
                "trial": trial_index,
                "expected_round_ids": expected_round_ids,
                "observed_round_ids": None,
                "round_coverage_complete": False,
                "groups": {},
            }
            trial_records[label].append(record)
            if not isinstance(timings, list):
                collection_errors.append(issue(
                    "artifact_incomplete", trial_path, "Cadence trial timing rows are missing",
                ))
                continue
            observed_timings = True
            rows.extend(row for row in timings if isinstance(row, dict))
            round_ids = [row.get("round") if isinstance(row, dict) else None for row in timings]
            record["observed_round_ids"] = round_ids
            valid_ids = [value for value in round_ids if type(value) is int and value in expected_round_ids]
            exact = len(valid_ids) == len(timings) and sorted(valid_ids) == expected_round_ids
            record["round_coverage_complete"] = exact
            if not exact:
                collection_errors.append(issue(
                    "cadence_round_coverage_incomplete",
                    trial_path,
                    f"Expected exactly one of each round {expected_round_ids}; observed {round_ids}. "
                    "Missing, duplicate, or invalid round identities cannot be inferred from row order or pooled counts",
                ))
            # Keep all observed rows in pooled evidence. Ambiguous duplicate IDs are
            # excluded from groups rather than selecting a favorable sample.
            unique_rows = [
                row for row in timings
                if isinstance(row, dict) and type(row.get("round")) is int
                and valid_ids.count(row["round"]) == 1
            ]
            for name, wanted_ids in group_round_ids.items():
                selected = [row for row in unique_rows if row["round"] in wanted_ids]
                grouped_rows[name].extend(selected)
                record["groups"][name] = {
                    "round_ids": [row["round"] for row in selected],
                    "coverage": {
                        "expected": {"rounds": len(wanted_ids)},
                        "completed": {"rounds": len(selected)},
                    },
                    "metrics": _cadence_metrics(selected),
                }
        for metric_name in CADENCE_METRICS:
            present = sum(metric_name in row for row in rows)
            if present != len(rows):
                collection_errors.append(issue(
                    "artifact_incomplete",
                    str(comparison_path),
                    f"Cadence metric {metric_name} is absent from {len(rows) - present} rounds for {label}",
                ))
        metrics[label] = _cadence_metrics(rows)
        for name, selected in grouped_rows.items():
            groups[name]["metrics"][label] = _cadence_metrics(selected)
            if observed_timings:
                count = len(selected)
                completed[f"{label}_{name}_rounds"] = count
                groups[name]["coverage"]["completed"][f"{label}_rounds"] = count
    def all_trials(predicate) -> bool:
        if not all(trial_lists[label] for label in LABELS):
            return False
        for label in LABELS:
            for trial in trial_lists[label]:
                if not isinstance(trial, dict) or not predicate(trial, label):
                    return False
        return True
    sources = expected_sources or {}
    geometry_valid = bool(any(trial_lists.values()))
    for trials in trial_lists.values():
        for trial in trials:
            ime = trial.get("ime") if isinstance(trial, dict) else None
            rounds = ime.get("rounds") if isinstance(ime, dict) else None
            if not isinstance(rounds, list):
                geometry_valid = False
                continue
            for row in rounds:
                if not isinstance(row, dict):
                    geometry_valid = False
                    continue
                for touch_name in ("n", "i", "select"):
                    touch = row.get(touch_name)
                    if not isinstance(touch, dict) or touch.get("geometry_valid") is not True:
                        geometry_valid = False
    scenario = {
        "namespace": namespace,
        "family": "cadence_fresh_process",
        "trace_mode": trace_mode,
        "measurement_semantics": CADENCE_SCENARIO_SEMANTIC,
        "coverage": {"expected": expected, "completed": completed},
        "metrics": metrics,
        "extensions": {
            "pooled_metrics_semantics": "scenario.metrics pools all rounds as auxiliary evidence; use cadence_groups for cold/warm comparisons, and cadence_trials for process-trial boundaries",
            "cadence_groups": groups,
            "cadence_trials": trial_records,
        },
        "evidence_checks": {
            "child_passed": child_passed is True,
            "round_ids_exact_per_trial": all(
                bool(trial_records[label])
                and all(record["round_coverage_complete"] for record in trial_records[label])
                for label in LABELS
            ),
            "model_mapped": all_trials(lambda trial, label: isinstance(trial.get("ime"), dict) and trial["ime"].get("model_mapped") is True),
            "protocol_exact": all_trials(lambda trial, label: isinstance(trial.get("ime"), dict) and trial["ime"].get("injection_protocol") == CADENCE_PROTOCOL),
            "direct_engine": all_trials(lambda trial, label: isinstance(trial.get("ime"), dict) and trial["ime"].get("fcitx_core_mapped") is False),
            "geometry_valid": geometry_valid,
            "commits_match_sources": all_trials(
                lambda trial, label: isinstance(trial.get("ime"), dict)
                and bool(sources)
                and trial["ime"].get("commit") == sources.get(label)
            ),
        },
        "collection_errors": collection_errors,
        "artifacts": {
            "comparison": _artifact_display(artifact_prefix, "comparison.json", comparison_path),
            "run_manifest": _artifact_display(artifact_prefix, "run-manifest.json", manifest_path),
        },
    }
    return scenario


def build_rebind_scenario(
    artifact_dir: Path,
    *,
    expected_rounds_per_label: int = 6,
    expected_sources: dict[str, str] | None = None,
    child_passed: bool = False,
    artifact_prefix: str | None = None,
) -> dict[str, Any]:
    """Extract restartInput/rebind evidence without merging it with other latency semantics."""
    artifact_dir = Path(artifact_dir)
    comparison_path = artifact_dir / "comparison.json"
    collection_errors: list[dict[str, str]] = []
    comparison, error = _load_json_file(comparison_path)
    if error:
        collection_errors.append(error)
    expected = {f"{label}_rounds": expected_rounds_per_label for label in LABELS}
    completed: dict[str, int] = {}
    metrics: dict[str, dict[str, Any]] = {}
    results: dict[str, dict[str, Any]] = {}
    if isinstance(comparison, dict):
        for label in LABELS:
            result = comparison.get(label)
            if isinstance(result, dict):
                results[label] = result
                rounds = result.get("rounds")
                if isinstance(rounds, list):
                    completed[f"{label}_rounds"] = sum(1 for row in rounds if isinstance(row, dict))
                else:
                    collection_errors.append(issue(
                        "artifact_incomplete",
                        str(comparison_path),
                        f"Rebind result for {label} has no rounds list",
                    ))
            else:
                collection_errors.append(issue(
                    "artifact_incomplete",
                    str(comparison_path),
                    f"Rebind comparison is missing result object for {label}",
                ))
    for label in LABELS:
        rows = [row for row in results.get(label, {}).get("rounds", []) if isinstance(row, dict)] if isinstance(results.get(label), dict) else []
        label_metrics: dict[str, Any] = {}
        for metric_name in REBIND_METRICS:
            samples = [row[metric_name] for row in rows if metric_name in row]
            if rows and len(samples) != len(rows):
                collection_errors.append(issue(
                    "artifact_incomplete",
                    str(comparison_path),
                    f"Rebind metric {metric_name} is absent from {len(rows) - len(samples)} rounds for {label}",
                ))
            if samples:
                label_metrics[metric_name] = metric_from_samples(metric_name, samples)
        metrics[label] = label_metrics
    def results_check(predicate) -> bool:
        return len(results) == len(LABELS) and all(
            predicate(result, label)
            for label, result in results.items()
        )
    evidence_checks = {
        "child_passed": child_passed is True,
        "instrumentation_passed": results_check(lambda result, label: result.get("passed") is True),
        "model_mapped": results_check(lambda result, label: result.get("model_mapped") is True),
        "harness_commit_matches": results_check(lambda result, label: result.get("harness_commit") == result.get("commit")),
    }
    sources = expected_sources or {}
    if sources:
        evidence_checks["source_revision_matches"] = results_check(
            lambda result, label: result.get("commit") == sources.get(label)
            and result.get("harness_commit") == sources.get(label)
        )
    scenario = {
        "namespace": "rebind_immediate_input.no_trace",
        "family": "rebind_immediate_input",
        "trace_mode": "no_trace",
        "measurement_semantics": REBIND_SCENARIO_SEMANTIC,
        "coverage": {"expected": expected, "completed": completed},
        "metrics": metrics,
        "evidence_checks": evidence_checks,
        "collection_errors": collection_errors,
        "artifacts": {
            "comparison": _artifact_display(artifact_prefix, "comparison.json", comparison_path),
        },
    }
    return scenario


def build_backend_scenario(
    artifact_dir: Path,
    *,
    expected_sources: dict[str, str] | None = None,
    child_passed: bool = False,
    artifact_prefix: str | None = None,
) -> dict[str, Any]:
    """Extract warm backend replay aggregate metrics and allocation diagnostics."""
    artifact_dir = Path(artifact_dir)
    collection_errors: list[dict[str, str]] = []
    results: dict[str, dict[str, Any]] = {}
    artifact_names: dict[str, str] = {}
    for label in LABELS:
        name = f"direct-stable-{label}-wanxiang.json"
        artifact_names[label] = name
        result, error = _load_json_file(artifact_dir / name)
        if error:
            collection_errors.append(error)
        elif isinstance(result, dict):
            results[label] = result
        else:
            collection_errors.append(issue("artifact_invalid", str(artifact_dir / name), "Backend replay artifact must be a JSON object"))
    expected = {
        "before_words": 100,
        "after_words": 100,
        "before_commit_events": 100,
        "after_commit_events": 100,
    }
    completed: dict[str, int] = {}
    for label in LABELS:
        result = results.get(label)
        if result is None:
            continue
        if isinstance(result.get("words"), int):
            completed[f"{label}_words"] = result["words"]
        events = result.get("events")
        if isinstance(events, dict) and isinstance(events.get("CommitStringEvent"), int):
            completed[f"{label}_commit_events"] = events["CommitStringEvent"]
    metrics: dict[str, dict[str, Any]] = {}
    for label in LABELS:
        result = results.get(label, {})
        label_metrics: dict[str, Any] = {}
        for metric_name in BACKEND_METRICS:
            value = result.get(metric_name)
            if value is not None:
                label_metrics[metric_name] = metric_from_aggregate(metric_name, value)
            elif label in results:
                collection_errors.append(issue(
                    "artifact_incomplete",
                    str(artifact_dir / artifact_names[label]),
                    f"Backend metric {metric_name} is missing or null for {label}; it is invalid rather than zero",
                ))
        metrics[label] = label_metrics
    sources = expected_sources or {}
    commits_equal = (
        len(results) == len(LABELS)
        and isinstance(results.get("before", {}).get("commits"), list)
        and results["before"].get("commits") == results["after"].get("commits")
    )
    keys_equal = (
        len(results) == len(LABELS)
        and results.get("before", {}).get("keys") is not None
        and results.get("before", {}).get("keys") == results.get("after", {}).get("keys")
    )
    scenario = {
        "namespace": "backend_completion_replay.no_trace",
        "family": "backend_completion_replay",
        "trace_mode": "no_trace",
        "measurement_semantics": BACKEND_SCENARIO_SEMANTIC,
        "coverage": {"expected": expected, "completed": completed},
        "metrics": metrics,
        "evidence_checks": {
            "child_passed": child_passed is True,
            "model_mapped": len(results) == len(LABELS) and all(result.get("model_mapped") is True for result in results.values()),
            "output_commits_match": commits_equal,
            "key_counts_match": keys_equal,
            "commit_event_count_exact": len(results) == len(LABELS) and all(
                isinstance(result.get("events"), dict) and result["events"].get("CommitStringEvent") == 100
                for result in results.values()
            ),
            "harness_commit_matches": bool(sources) and len(results) == len(LABELS) and all(
                result.get("harness_commit") == sources.get(label)
                for label, result in results.items()
            ),
        },
        "collection_errors": collection_errors,
        "artifacts": {
            label: _artifact_display(artifact_prefix, artifact_names[label], artifact_dir / artifact_names[label])
            for label in LABELS
        },
    }
    return scenario


def load_summary(path: Path) -> Any:
    return json.loads(Path(path).read_text(encoding="utf-8"))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="action", required=True)
    validate_parser = subparsers.add_parser("validate", help="Validate a p0-summary.json file")
    validate_parser.add_argument("summary", type=Path)
    validate_parser.add_argument("--output", type=Path, help="Optional machine-readable validation result JSON")
    args = parser.parse_args(argv)
    if args.action == "validate":
        try:
            document = load_summary(args.summary)
        except (OSError, json.JSONDecodeError) as error:
            result = {
                "valid": False,
                "errors": [issue("artifact_invalid", str(args.summary), f"Cannot read summary JSON: {error}")],
                "warnings": [],
            }
        else:
            result = validate_summary_document(document)
        rendered = json.dumps(result, ensure_ascii=False, indent=2) + "\n"
        if args.output:
            args.output.write_text(rendered, encoding="utf-8")
        sys.stdout.write(rendered)
        return 0 if result["valid"] else 2
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
