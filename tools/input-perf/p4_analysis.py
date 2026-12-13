"""Portable, standard-library-only P4 analysis of already captured JSON evidence.

No device, build, network, runner, or trace-processor invocation. See P4_PROTOCOL.md.
"""
from __future__ import annotations
import argparse
import hashlib
import json
import math
from pathlib import Path, PurePosixPath, PureWindowsPath
import re
from collections import defaultdict

METHODS = ("firstAppearance", "hideShowAndHostReturn", "continuousInput")
PROTOCOL = "p4_host_v1"
TRACE_MODES = ("no-trace", "trace")
ROUND_CLASSES = ("first_input", "repeat_input", "after_hide_show",
                 "second_application_first_input", "returned_first_input")
ROUND_SEQUENCE = {
    "firstAppearance": ("first_input",) + ("repeat_input",) * 5,
    "continuousInput": ("first_input",) + ("repeat_input",) * 5,
    "hideShowAndHostReturn": ("first_input", "after_hide_show", "repeat_input",
                              "second_application_first_input", "returned_first_input", "repeat_input"),
}
TOUCH_KEYS = ("n", "i", "你")
MIN_TOUCH_HOLD_NS = 20_000_000

def source_commit(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value) is not None

def process_id(value):
    return isinstance(value, int) and not isinstance(value, bool) and value > 0

def positive(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and value > 0

def nonnegative(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and value >= 0

def stats(values):
    xs = sorted(v for v in values if nonnegative(v))
    if not xs:
        return {"count": 0, "min": None, "median": None, "max": None, "p95": None, "p99": None}
    quantile = lambda p: xs[max(0, math.ceil(len(xs) * p) - 1)]
    return {"count": len(xs), "min": xs[0], "median": quantile(.5), "max": xs[-1],
            "p95": quantile(.95) if len(xs) >= 20 else None,
            "p99": quantile(.99) if len(xs) >= 100 else None,
            "quantilePolicy": "nearest-rank observed values; p95 requires 20, p99 100; never population tail inference"}

def valid_interval(row):
    return positive(row.get("startNs")) and positive(row.get("endNs")) and row["endNs"] > row["startNs"]

def join_interval(start, end, phases):
    """Unique containing interval only. Overlap and boundary ambiguity stay explicit."""
    overlaps = [p["name"] for p in phases if start < p["endNs"] and end > p["startNs"]]
    contained = [p["name"] for p in phases if p["startNs"] <= start and end <= p["endNs"]]
    return {"phase": contained[0] if len(contained) == 1 and len(overlaps) == 1 else None,
            "overlaps": overlaps, "crossBoundary": bool(overlaps) and (len(contained) != 1 or len(overlaps) != 1)}

def clock_offset(envelopes):
    ranges = [(x["elapsedBeforeNs"] - x["nanoTimeNs"], x["elapsedAfterNs"] - x["nanoTimeNs"])
              for x in envelopes if all(positive(x.get(k)) for k in ("elapsedBeforeNs", "elapsedAfterNs", "nanoTimeNs"))
              and x["elapsedAfterNs"] >= x["elapsedBeforeNs"]]
    if len(ranges) < 2:
        return None
    # Never choose an intersection which hides observed calibration uncertainty.
    intersection = (max(x[0] for x in ranges), min(x[1] for x in ranges))
    if intersection[0] > intersection[1]:
        return None
    return min(x[0] for x in ranges), max(x[1] for x in ranges)

def input_evidence(raw):
    """Preserve first-use/reentry classifications and actual touch observations."""
    issues, rounds, touches = [], [], []
    expected = ROUND_SEQUENCE.get(raw.get("method"), ())
    phase_by_round, touch_keys = {}, defaultdict(list)
    for row in raw.get("rounds", []):
        number, classification, name = row.get("round"), row.get("classification"), row.get("phaseName")
        if classification not in ROUND_CLASSES or not name:
            issues.append("round_classification_missing_or_invalid")
        valid_number = process_id(number) and number <= len(expected)
        if not valid_number or classification != expected[number - 1]:
            issues.append("round_sequence_mismatch")
        matches = [p for p in raw.get("phases", []) if p.get("name") == name]
        aligned = (valid_number and name == "round_" + str(number) and len(matches) == 1
                   and valid_interval(matches[0]) and matches[0].get("status") == "complete")
        if not aligned:
            issues.append("round_phase_missing_ambiguous_or_invalid")
        else:
            phase_by_round[number] = matches[0]
        rounds.append({"round": number, "phaseName": name, "classification": classification,
                       "phaseAligned": aligned})
    if not expected or [r["round"] for r in rounds] != list(range(1, len(expected) + 1)):
        issues.append("round_sequence_mismatch")
    for touch in raw.get("touches", []):
        row = {key: touch.get(key) for key in (
            "round", "key", "planned_down_ns", "planned_up_ns", "inject_down_ns",
            "inject_up_ns", "dispatch_down_ns", "dispatch_up_ns",
            "receiver_down_to_up_ns", "missing_coverage")}
        for prefix in ("planned", "inject", "dispatch"):
            start, end = row[prefix + "_down_ns"], row[prefix + "_up_ns"]
            row[prefix + "HoldNs"] = end - start if positive(start) and positive(end) and end >= start else None
        row["minimumActualHoldMet"] = (row["injectHoldNs"] is not None and
                                        row["injectHoldNs"] >= MIN_TOUCH_HOLD_NS)
        if not row["minimumActualHoldMet"]:
            issues.append("actual_touch_hold_below_20ms_or_missing")
        if row["plannedHoldNs"] is None or row["dispatchHoldNs"] is None or touch.get("missing_coverage") != []:
            issues.append("touch_observation_incomplete")
        number = row["round"]
        phase = phase_by_round.get(number) if process_id(number) else None
        if phase is None:
            issues.append("touch_round_missing_or_invalid")
        else:
            touch_keys[number].append(row["key"])
            for prefix in ("planned", "inject", "dispatch"):
                start, end = row[prefix + "_down_ns"], row[prefix + "_up_ns"]
                if not (positive(start) and positive(end) and phase["startNs"] <= start <= end <= phase["endNs"]):
                    issues.append("touch_outside_round_phase")
        touches.append(row)
    for number in range(1, len(expected) + 1):
        keys = touch_keys[number]
        if len(keys) != len(TOUCH_KEYS) or any(keys.count(key) != 1 for key in TOUCH_KEYS):
            issues.append("round_touch_keys_missing_or_duplicate")
    if not touches:
        issues.append("touch_observation_incomplete")
    return {"coverage": "recorded" if not issues else "incomplete",
            "issues": sorted(set(issues)), "rounds": rounds, "touches": touches,
            "semantics": "Hold minimum uses actual injection DOWN/UP. Window and receiver times remain separate; timing alone does not prove target correctness."}

def analyze_sample(raw):
    issues = []
    if not source_commit(raw.get("sourceCommit")): issues.append("source_commit_missing_or_invalid")
    if not process_id(raw.get("pid")): issues.append("pid_missing_or_invalid")
    if not isinstance(raw.get("runId"), str) or not raw["runId"]: issues.append("run_id_missing_or_invalid")
    if raw.get("method") not in METHODS: issues.append("unknown_method")
    if raw.get("traceMode") not in TRACE_MODES: issues.append("unknown_trace_mode")
    inputs = input_evidence(raw)
    issues.extend(inputs["issues"])
    classifications = {row["phaseName"]: row["classification"] for row in inputs["rounds"]}
    if raw.get("schemaVersion") != 1: issues.append("unsupported_schema")
    if raw.get("status") != "complete" or raw.get("restored") is not True or raw.get("errors") != []:
        issues.append("scenario_failed_or_not_restored")
    phases = []
    phase_metrics = []
    for p in raw.get("phases", []):
        if not valid_interval(p) or not p.get("name"):
            issues.append("invalid_phase_interval")
            continue
        phases.append(p)
        if p.get("status") != "complete": issues.append("phase_not_complete")
        cpu = p.get("processCpuMs")
        start_cpu, end_cpu = p.get("processCpuStartMs"), p.get("processCpuEndMs")
        if not (nonnegative(cpu) and nonnegative(start_cpu) and nonnegative(end_cpu)
                and end_cpu >= start_cpu and abs(cpu - (end_cpu - start_cpu)) < .001):
            cpu = None
            issues.append("missing_or_inconsistent_process_cpu")
        phase_metrics.append({"name": p["name"], "wallNs": p["endNs"]-p["startNs"],
                              "processCpuMs": cpu, "status": p.get("status"),
                              "classification": classifications.get(p["name"])})
    if not phases: issues.append("missing_phase_intervals")
    ledger = raw.get("viewTiming") or {}
    if ledger.get("protocol") != "p4_view_timing_v1": issues.append("view_protocol_missing")
    if ledger.get("coverage") not in ("recorded", "complete"): issues.append("view_coverage_incomplete")
    if ledger.get("pid") != raw.get("pid") or ledger.get("runId") != raw.get("runId"):
        issues.append("view_identity_mismatch")
    if ledger.get("traceSections") is not (raw.get("traceMode") == "trace"):
        issues.append("view_trace_mode_mismatch")
    if any(ledger.get(k) != 0 for k in ("lostRecords", "lostPhases", "unfinishedRecords")):
        issues.append("view_loss_or_unfinished")
    views, view_groups = [], defaultdict(list)
    for v in ledger.get("records", []):
        if not valid_interval(v):
            issues.append("invalid_view_interval")
            continue
        cpu = v.get("cpuNs")
        wall = v["endNs"] - v["startNs"]
        if (v.get("wallNs") != wall or not nonnegative(cpu) or not positive(v.get("startTid"))
                or v.get("startTid") != v.get("endTid") or v.get("status") != "returned"):
            cpu = None
            issues.append("view_cpu_or_status_invalid")
        join = join_interval(v["startNs"], v["endNs"], phases)
        row = {"id": v.get("id"), "name": v.get("name"), "viewId": v.get("viewId"),
               "parentId": v.get("parentId"), "wallNs": wall, "threadCpuNs": cpu, **join,
               "unattributedWallMinusThreadCpuNs": wall-cpu if cpu is not None and cpu <= wall else None}
        views.append(row)
        view_groups[(join["phase"], v.get("name"))].append(row)
    if not views: issues.append("view_records_missing")
    view_summary = [{"phase": phase, "name": name, "inclusiveWallNs": stats(r["wallNs"] for r in rows),
                     "threadCpuNs": stats(r["threadCpuNs"] for r in rows), "sum": None}
                    for (phase, name), rows in view_groups.items()]
    frames = raw.get("frames") or {}
    frame_issues = list(frames.get("coverageErrors", []))
    windows = frames.get("windows", [])
    clocks = list(raw.get("clockEnvelopes", []))
    all_frames = []
    if frames.get("runId") != raw.get("runId") or frames.get("pid") != raw.get("pid"):
        frame_issues.append("frame_identity_mismatch")
    for index, window in enumerate(windows):
        for key in ("dropped_reports", "omitted_records", "callback_failures"):
            if window.get(key) != 0: frame_issues.append("window_"+str(index)+":"+key+"_nonzero_or_missing")
        for key in ("listener_removed", "handler_drained", "thread_stopped"):
            if window.get(key) is not True: frame_issues.append("window_"+str(index)+":"+key+"_not_proven")
        if not positive(window.get("registered_ns")) or not positive(window.get("removed_ns")) or window["removed_ns"] < window["registered_ns"]:
            frame_issues.append("window_lifecycle_invalid")
        pairs=[window.get("registration_clock",{})]+[f.get("clock_pair",{}) for f in window.get("frames",[])]
        clocks.extend({"elapsedBeforeNs":c.get("elapsed_before_ns"),"elapsedAfterNs":c.get("elapsed_after_ns"),"nanoTimeNs":c.get("nano_ns")} for c in pairs)
        all_frames.extend({**f,"observedWindowIndex":index} for f in window.get("frames",[]))
    offset = clock_offset(clocks)
    if offset is None: frame_issues.append("clock_mapping_unavailable_or_inconsistent")
    if not windows: frame_issues.append("no_windows")
    gap_start,gap_end=frames.get("unobservedStartNs"),frames.get("unobservedEndNs")
    registrations = [w["registered_ns"] for w in windows if positive(w.get("registered_ns"))]
    if not (nonnegative(gap_start) and positive(gap_end) and gap_end > gap_start
            and frames.get("firstAppearanceCoverage") == "partial_until_listener_registration"
            and frames.get("discoveryStartedNs") == gap_start
            and frames.get("firstRegisteredNs") == gap_end
            and registrations and min(registrations) == gap_end):
        frame_issues.append("registration_gap_missing_or_invalid")
    else:
        frame_issues.append("first_appearance_before_listener_unobserved")
    buckets, mapped = defaultdict(list), []
    for f in all_frames:
        vsync, duration, budget = (f.get(k) for k in ("intended_vsync_ns", "total_duration_ns", "deadline_ns"))
        if not all(positive(v) for v in (vsync, duration, budget)) or offset is None:
            mapped.append({"coverage": "unknown", "reason": "missing_timing_or_clock", "raw": f})
            continue
        if f.get("same_window") is not True:
            mapped.append({"coverage":"unknown","reason":"window_identity_mismatch","raw":f})
            continue
        first_draw = f.get("first_draw_frame")
        if type(first_draw) not in (int, bool) or first_draw not in (0, 1):
            mapped.append({"coverage": "unknown", "reason": "first_draw_flag_unknown", "raw": f})
            continue
        if first_draw:
            mapped.append({"coverage": "excluded", "reason": "first_draw", "raw": f})
            continue
        earliest, latest = vsync+offset[0], vsync+offset[1]
        # Assign by intended VSYNC; preserve whole frame even if end crosses phase.
        candidates = [p for p in phases if p["startNs"] <= earliest and latest < p["endNs"]]
        overlaps = [p for p in phases if earliest < p["endNs"] and latest >= p["startNs"]]
        phase = candidates[0]["name"] if len(candidates) == len(overlaps) == 1 else None
        row = {"phase": phase, "deadlineNs": budget, "durationNs": duration, "windowIndex":f["observedWindowIndex"],
               "missedAppDeadline": duration > budget, "mappedStartEnvelopeNs": [earliest, latest],
               "crossesPhaseEnd": phase is not None and latest+duration > candidates[0]["endNs"]}
        mapped.append(row)
        buckets[(phase, budget)].append(row)
    if not mapped: frame_issues.append("no_frame_records")
    if not buckets: frame_issues.append("no_comparable_frame_records")
    if any(r.get("phase") is None and r.get("coverage") != "excluded" for r in mapped):
        frame_issues.append("unassigned_or_ambiguous_frames")
    frame_buckets = [{"phase": p, "deadlineNs": b, "durationNs": stats(r["durationNs"] for r in rows),
                      "observedMisses": sum(r["missedAppDeadline"] for r in rows)} for (p,b),rows in buckets.items()]
    frame_coverage = ("recorded" if not frame_issues else "partial"
                      if set(frame_issues) == {"first_appearance_before_listener_unobserved"} else "incomplete")
    return {"protocol": PROTOCOL, "runId": raw.get("runId"), "pid": raw.get("pid"), "method": raw.get("method"),
            "traceMode": raw.get("traceMode"), "coverage": "recorded" if not issues else "incomplete", "issues": sorted(set(issues)),
            "sourceCommit": raw.get("sourceCommit"), "inputs": inputs,
            "phases": phase_metrics, "viewRecords": views, "viewSummary": view_summary,
            "frames": {"coverage": frame_coverage, "issues": sorted(set(frame_issues)),
                       "clockOffsetEnvelopeNs": offset, "buckets": frame_buckets, "records": mapped,
                       "firstAppearanceCoverage":frames.get("firstAppearanceCoverage"),
                       "unobservedStartNs":gap_start,"unobservedEndNs":gap_end},
            "semantics": "Process CPU and per-thread CPU are independent. Inclusive nested view durations are not additive. Wall minus CPU is unattributed, not waiting causality. Frames are app windows, not compositor presentation."}

def combined_frame_coverage(samples):
    coverages = [s.get("frames", {}).get("coverage", "incomplete") for s in samples]
    if not coverages or "incomplete" in coverages:
        return "incomplete"
    return "partial" if "partial" in coverages else "recorded"

def analyze_run(receipt, base):
    if not isinstance(receipt, dict) or not isinstance(receipt.get("samples"), list):
        raise ValueError("receipt_requires_samples_array")
    results, issues, pids, run_ids = [], [], set(), set()
    groups = defaultdict(list)
    expected_source = receipt.get("sourceCommit")
    if not source_commit(expected_source): issues.append("source_commit_missing_or_invalid")
    if receipt.get("protocol") != PROTOCOL: issues.append("unsupported_run_protocol")
    base = Path(base).resolve()
    for sample in receipt["samples"]:
        if not isinstance(sample, dict):
            issues.append("sample_not_object")
            results.append({"coverage": "incomplete", "issues": ["sample_not_object"], "receipt": sample,
                            "eligibleRepeat": False, "frameEligible": False})
            continue
        sample_issues = []
        if sample.get("status") != "complete": sample_issues.append("failed_sample")
        result = {"coverage": "incomplete"}
        try:
            relative = sample["raw"]
            if (not isinstance(relative, str) or not relative or
                    PureWindowsPath(relative).drive or "\\" in relative or
                    PurePosixPath(relative).is_absolute() or ".." in PurePosixPath(relative).parts):
                raise ValueError("raw_path_outside_run")
            path = (base / relative).resolve()
            if not path.is_relative_to(base): raise ValueError("raw_path_outside_run")
            blob = path.read_bytes()
            if hashlib.sha256(blob).hexdigest() != sample.get("rawSha256"): raise ValueError("raw_digest_mismatch")
            raw = json.loads(blob)
            if not isinstance(raw, dict): raise ValueError("raw_not_object")
            for key in ("runId", "method", "traceMode", "pid"):
                if raw.get(key) != sample.get(key): raise ValueError("sample_identity_mismatch:" + key)
            if not source_commit(expected_source) or raw.get("sourceCommit") != expected_source:
                raise ValueError("sample_identity_mismatch:sourceCommit")
            if not process_id(raw.get("pid")) or raw["pid"] in pids: raise ValueError("pid_not_independent")
            if not isinstance(raw.get("runId"), str) or not raw["runId"] or raw["runId"] in run_ids:
                raise ValueError("run_id_not_unique")
            pids.add(raw["pid"])
            run_ids.add(raw["runId"])
            result = analyze_sample(raw)
            if result["coverage"] != "recorded": sample_issues.append("incomplete_sample")
            if raw["traceMode"] == "trace" and sample.get("trace", {}).get("processorCoverage") != "recorded":
                sample_issues.append("trace_sched_atrace_coverage_unverified")
            # Timing/input repeats and frame coverage are independent evidence dimensions.
            if not sample_issues:
                groups[(raw["method"], raw["traceMode"])].append(result)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
            sample_issues.append(str(error))
        result["receipt"] = sample
        result["receiptIssues"] = sample_issues
        result["eligibleRepeat"] = not sample_issues
        result["frameEligible"] = not sample_issues and result.get("frames", {}).get("coverage") == "recorded"
        if sample_issues: result["coverage"] = "incomplete"
        results.append(result)
        issues.extend(sample_issues)
    summary = []
    for method in METHODS:
        for mode, minimum in (("no-trace", 3), ("trace", 1)):
            rows = groups[(method, mode)]
            if len(rows) < minimum: issues.append("insufficient_independent_samples:"+method+":"+mode)
            attempts = [r for r in results if isinstance(r["receipt"], dict)
                        and r["receipt"].get("method") == method and r["receipt"].get("traceMode") == mode]
            summary.append({"method": method, "traceMode": mode, "independentPids": [r["pid"] for r in rows],
                            "count": len(rows), "required": minimum,
                            "frameEligibleCount": sum(r["frameEligible"] for r in attempts),
                            "frameCoverage": combined_frame_coverage(attempts),
                            "frameCoveragePerProcess": [{"pid": r["receipt"].get("pid"),
                                "coverage": r.get("frames", {}).get("coverage", "incomplete"),
                                "frameEligible": r["frameEligible"]} for r in attempts],
                            "phasePerProcess": [{"pid":r["pid"],"phases":r["phases"]} for r in rows]})
    if receipt.get("restoration", {}).get("status") != "complete": issues.append("ordinary_restoration_unproven")
    return {"protocol": PROTOCOL, "coverage": "recorded" if not issues else "incomplete", "issues": sorted(set(issues)),
            "frameCoverage": combined_frame_coverage(results),
            "sourceCommit": expected_source, "identity": receipt.get("identity"), "groups": summary, "samples": results,
            "traceCoverage": [{"runId":s.get("runId"),"trace":s.get("trace")} for s in receipt.get("samples",[]) if isinstance(s, dict) and s.get("traceMode")=="trace"],
            "claims": {"singleBaseline":True,"beforeAfter":False,"cacheCold":False,"populationP99":False,"waitCauseFromResidual":False}}

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("receipt", type=Path, help="run receipt JSON; raw paths are relative to its directory")
    parser.add_argument("--out", required=True, type=Path, help="new analysis JSON path (never overwritten)")
    args = parser.parse_args(argv)
    if args.out.exists(): parser.exit(2, "Refuse to overwrite analysis\n")
    try:
        receipt = json.loads(args.receipt.read_text(encoding="utf-8"))
        result = analyze_run(receipt, args.receipt.parent)
        with args.out.open("x", encoding="utf-8") as output:
            output.write(json.dumps(result, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    except (OSError, ValueError) as error:
        parser.exit(2, str(error) + "\n")
    print(json.dumps({"coverage": result["coverage"], "frameCoverage": result["frameCoverage"], "issues": result["issues"]}))
    return 0 if result["coverage"] == "recorded" else 1

if __name__=="__main__": raise SystemExit(main())
