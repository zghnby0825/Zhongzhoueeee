"""Synthetic P4 analysis regressions; no runner, device, build or real data."""
import copy
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import p4_analysis as analysis

SYNTHETIC_SOURCE = "a" * 40

def fixture(pid=101, method="firstAppearance", mode="no-trace"):
    # Match production: six rounds, three touches each, and a positive listener gap.
    phases, rounds, touches = [], [], []
    for number in range(1, 7):
        start = 1000 + (number - 1) * 400_000_000
        name = "round_" + str(number)
        phases.append({"name":name,"startNs":start,"endNs":start + 300_000_000,
                       "processCpuStartMs":10,"processCpuEndMs":12,"processCpuMs":2,"status":"complete"})
        classification = "first_input" if number == 1 else "repeat_input"
        if method == "hideShowAndHostReturn":
            classification = {2:"after_hide_show",4:"second_application_first_input",
                              5:"returned_first_input"}.get(number, classification)
        rounds.append({"round":number,"phaseName":name,"classification":classification})
        for index, key in enumerate(("n", "i", "你")):
            down = start + 1000 + index * 100_000_000
            touches.append({"round":number,"key":key,"planned_down_ns":down,"planned_up_ns":down + 20_000_000,
                            "inject_down_ns":down + 100,"inject_up_ns":down + 20_000_100,
                            "dispatch_down_ns":down + 200,"dispatch_up_ns":down + 20_000_200,
                            "receiver_down_to_up_ns":20_000_000,"missing_coverage":[]})
    view={"id":1,"name":"onDraw","viewId":42,"parentId":None,"startNs":2000,"endNs":4000,"wallNs":2000,"cpuNs":800,"startTid":pid,"endTid":pid,"status":"returned","phase":"wrong-label"}
    clock={"elapsedBeforeNs":100,"nanoTimeNs":100,"elapsedAfterNs":102}
    frame={"intended_vsync_ns":2000,"vsync_ns":2000,"total_duration_ns":17,"deadline_ns":16,"first_draw_frame":0,"same_window":True,
           "window_identity":42,"clock_pair":{"elapsed_before_ns":100,"nano_ns":100,"elapsed_after_ns":102}}
    window={"registered_ns":1000,"removed_ns":phases[-1]["endNs"] + 1000,"listener_removed":True,"handler_drained":True,"thread_stopped":True,
            "dropped_reports":0,"omitted_records":0,"callback_failures":0,"frames":[frame],"registration_clock":frame["clock_pair"]}
    return {"schemaVersion":1,"runId":"run-"+str(pid),"pid":pid,"method":method,"traceMode":mode,"sourceCommit":SYNTHETIC_SOURCE,
            "status":"complete","restored":True,"errors":[],"phases":phases,"clockEnvelopes":[clock,clock.copy()],
            "rounds":rounds,"touches":touches,
            "viewTiming":{"protocol":"p4_view_timing_v1","coverage":"recorded","pid":pid,"runId":"run-"+str(pid),"lostRecords":0,
                          "lostPhases":0,"unfinishedRecords":0,"traceSections":mode == "trace","records":[view]},
            "frames":{"schemaVersion":1,"pid":pid,"runId":"run-"+str(pid),"windows":[window],"coverageErrors":[],
                      "discoveryStartedNs":100,"firstRegisteredNs":1000,
                      "unobservedStartNs":100,"unobservedEndNs":1000,
                      "firstAppearanceCoverage":"partial_until_listener_registration"}}

class AnalysisTests(unittest.TestCase):
    def test_good_sample_records_process_and_thread_cpu_separately(self):
        r=analysis.analyze_sample(fixture())
        self.assertEqual(r["coverage"],"recorded")
        self.assertEqual(r["phases"][0]["processCpuMs"],2)
        self.assertEqual(r["viewRecords"][0]["threadCpuNs"],800)
        self.assertEqual(r["viewRecords"][0]["unattributedWallMinusThreadCpuNs"],1200)

    def test_timestamp_join_ignores_phase_label(self):
        r=analysis.analyze_sample(fixture())
        self.assertEqual(r["viewRecords"][0]["phase"],"round_1")

    def test_cross_boundary_is_not_split_or_duplicated(self):
        raw=fixture(); end=raw["phases"][0]["endNs"]
        raw["phases"].append({**raw["phases"][0],"name":"return","startNs":end,"endNs":end+5000})
        view=raw["viewTiming"]["records"][0]; view.update(startNs=end-1000,endNs=end+1000)
        r=analysis.analyze_sample(raw)["viewRecords"][0]
        self.assertIsNone(r["phase"]); self.assertEqual(r["overlaps"],["round_1","return"])
        self.assertEqual(r["threadCpuNs"],800)

    def test_nested_inclusive_durations_are_not_summed(self):
        raw=fixture(); parent=raw["viewTiming"]["records"][0]
        raw["viewTiming"]["records"].append({**parent,"id":2,"name":"measure","parentId":1,"startNs":2500,"endNs":3500,"wallNs":1000})
        r=analysis.analyze_sample(raw)
        self.assertEqual(len(r["viewSummary"]),2)
        self.assertTrue(all(v["sum"] is None for v in r["viewSummary"]))

    def test_thread_switch_is_missing_cpu_not_zero(self):
        raw=fixture(); raw["viewTiming"]["records"][0]["endTid"]=102
        r=analysis.analyze_sample(raw)
        self.assertIsNone(r["viewRecords"][0]["threadCpuNs"])
        self.assertEqual(r["coverage"],"incomplete")

    def test_thrown_view_is_not_reported_as_success(self):
        raw=fixture(); raw["viewTiming"]["records"][0]["status"]="threw"
        self.assertIn("view_cpu_or_status_invalid",analysis.analyze_sample(raw)["issues"])

    def test_view_ledger_must_match_declared_trace_mode(self):
        for mode, sections in (("trace", False), ("no-trace", True), ("no-trace", None)):
            with self.subTest(mode=mode, sections=sections):
                raw = fixture(mode=mode)
                raw["viewTiming"]["traceSections"] = sections
                self.assertIn("view_trace_mode_mismatch", analysis.analyze_sample(raw)["issues"])

    def test_missing_first_draw_flag_is_excluded_from_steady_frame_buckets(self):
        for flag in (None, -1):
            raw = fixture()
            raw["frames"]["windows"][0]["frames"][0]["first_draw_frame"] = flag
            frames = analysis.analyze_sample(raw)["frames"]
            self.assertEqual("first_draw_flag_unknown", frames["records"][0]["reason"])
            self.assertEqual([], frames["buckets"])
            self.assertEqual("incomplete", frames["coverage"])

    def test_missing_process_cpu_is_null(self):
        raw=fixture(); del raw["phases"][0]["processCpuMs"]
        self.assertIsNone(analysis.analyze_sample(raw)["phases"][0]["processCpuMs"])

    def test_budget_buckets_are_separate(self):
        raw=fixture(); frames=raw["frames"]["windows"][0]["frames"]
        frames.append({**frames[0],"deadline_ns":33,"total_duration_ns":20})
        r=analysis.analyze_sample(raw)["frames"]["buckets"]
        self.assertEqual({r["deadlineNs"] for r in r},{16,33})
        self.assertEqual(sorted(r["observedMisses"] for r in r),[0,1])

    def test_uncertain_vsync_boundary_is_unassigned(self):
        raw=fixture(); raw["frames"]["windows"][0]["frames"][0]["intended_vsync_ns"]=999
        r=analysis.analyze_sample(raw)["frames"]
        self.assertIsNone(r["records"][0]["phase"])
        self.assertEqual(r["coverage"],"incomplete")

    def test_first_draw_excluded_and_registration_gap_preserved(self):
        raw=fixture(); raw["frames"]["windows"][0]["frames"][0]["first_draw_frame"]=1
        raw["frames"].update(unobservedStartNs=100,unobservedEndNs=1000,firstAppearanceCoverage="partial_until_listener_registration")
        r=analysis.analyze_sample(raw)["frames"]
        self.assertEqual(r["records"][0]["reason"],"first_draw")
        self.assertIn("first_appearance_before_listener_unobserved",r["issues"])

    def test_registration_gap_must_match_the_observed_first_window(self):
        for update in ({"unobservedEndNs": 100}, {"unobservedEndNs": 999},
                       {"unobservedEndNs": 999, "firstRegisteredNs": 999},
                       {"discoveryStartedNs": 200}, {"firstAppearanceCoverage": "complete"}):
            with self.subTest(update=update):
                raw = fixture()
                raw["frames"].update(update)
                report = analysis.analyze_sample(raw)
                self.assertEqual(report["coverage"], "recorded")
                self.assertEqual(report["frames"]["coverage"], "incomplete")
                self.assertIn("registration_gap_missing_or_invalid", report["frames"]["issues"])

    def test_loss_and_listener_shutdown_are_required(self):
        raw=fixture(); window=raw["frames"]["windows"][0]
        window["dropped_reports"]=2; window["handler_drained"]=False
        issues=analysis.analyze_sample(raw)["frames"]["issues"]
        self.assertTrue(any("dropped_reports" in x for x in issues)); self.assertTrue(any("handler_drained" in x for x in issues))

    def test_clock_drift_is_not_concealed_by_midpoint(self):
        self.assertIsNone(analysis.clock_offset([{"elapsedBeforeNs":100,"elapsedAfterNs":102,"nanoTimeNs":100},{"elapsedBeforeNs":110,"elapsedAfterNs":112,"nanoTimeNs":100}]))

    def test_small_sample_has_no_tail_percentile(self):
        self.assertIsNone(analysis.stats([9])["p99"])
        self.assertIsNone(analysis.stats(range(99))["p99"])
        self.assertEqual(analysis.stats(range(100))["p99"],98)

    def receipt(self,path):
        samples=[]; pid=100
        for method in analysis.METHODS:
            for mode,count in (("no-trace",3),("trace",1)):
                for _ in range(count):
                    pid+=1; raw=fixture(pid,method,mode); name=str(pid)+".json"
                    blob=json.dumps(raw).encode(); (path/name).write_bytes(blob)
                    samples.append({"status":"complete","raw":name,"rawSha256":hashlib.sha256(blob).hexdigest(),
                                    **{k:raw[k] for k in ("runId","pid","method","traceMode")},"trace":{"processorCoverage":"recorded"}})
        return {"protocol":analysis.PROTOCOL,"sourceCommit":SYNTHETIC_SOURCE,
                "identity":{"description":"synthetic-only"},"samples":samples,"restoration":{"status":"complete"}}

    def test_repeats_and_trace_stay_separate(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp); receipt=self.receipt(path); r=analysis.analyze_run(receipt,path)
            self.assertEqual(r["coverage"],"recorded")
            self.assertEqual([g["count"] for g in r["groups"]],[3,1,3,1,3,1])
            self.assertEqual(r["frameCoverage"], "partial")
            for sample in r["samples"]:
                self.assertTrue(sample["eligibleRepeat"])
                self.assertFalse(sample["frameEligible"])
                self.assertEqual(sample["frames"]["coverage"], "partial")
                self.assertEqual(sample["frames"]["unobservedStartNs"], 100)
                self.assertEqual(sample["frames"]["unobservedEndNs"], 1000)
                self.assertEqual(sample["frames"]["firstAppearanceCoverage"], "partial_until_listener_registration")
                self.assertEqual(sample["frames"]["buckets"][0]["observedMisses"], 1)
            for group in r["groups"]:
                self.assertEqual(group["frameCoverage"], "partial")
                self.assertEqual(group["frameEligibleCount"], 0)
                self.assertEqual(len(group["frameCoveragePerProcess"]), group["required"])

    def test_tampered_raw_cannot_count_as_repeat(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp); receipt=self.receipt(path); (path/receipt["samples"][0]["raw"]).write_text("{}")
            r=analysis.analyze_run(receipt,path)
            self.assertIn("raw_digest_mismatch",r["issues"])
            self.assertTrue(any("insufficient_independent_samples" in x for x in r["issues"]))

    def test_trace_capture_alone_is_not_sched_coverage(self):
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp); receipt=self.receipt(path)
            for row in receipt["samples"]: row["trace"]={"coverage":"captured"}
            self.assertIn("trace_sched_atrace_coverage_unverified",analysis.analyze_run(receipt,path)["issues"])

class PortableContractTests(unittest.TestCase):
    def receipt(self, path):
        return AnalysisTests().receipt(path)

    def rewrite(self, path, receipt, index, change):
        sample = receipt["samples"][index]
        raw_path = path / sample["raw"]
        raw = json.loads(raw_path.read_text(encoding="utf-8"))
        change(raw)
        blob = json.dumps(raw).encode("utf-8")
        raw_path.write_bytes(blob)
        sample["rawSha256"] = hashlib.sha256(blob).hexdigest()
        return raw

    def test_first_and_warm_phase_classifications_remain_separate(self):
        raw = fixture()
        result = analysis.analyze_sample(raw)
        self.assertEqual([row["classification"] for row in result["phases"]],
                         ["first_input", "repeat_input", "repeat_input", "repeat_input", "repeat_input", "repeat_input"])
        self.assertEqual(len(result["inputs"]["rounds"]), 6)
        self.assertTrue(all(row["phaseAligned"] for row in result["inputs"]["rounds"]))

    def test_actual_touch_hold_not_planned_hold_controls_coverage(self):
        raw = fixture()
        raw["touches"][0]["inject_up_ns"] = raw["touches"][0]["inject_down_ns"] + 19_000_000
        result = analysis.analyze_sample(raw)
        touch = result["inputs"]["touches"][0]
        self.assertEqual(touch["plannedHoldNs"], 20_000_000)
        self.assertEqual(touch["injectHoldNs"], 19_000_000)
        self.assertFalse(touch["minimumActualHoldMet"])
        self.assertIn("actual_touch_hold_below_20ms_or_missing", result["issues"])

    def test_missing_touch_or_round_coverage_does_not_become_zero(self):
        raw = fixture()
        raw["rounds"] = []
        raw["touches"][0]["inject_down_ns"] = None
        result = analysis.analyze_sample(raw)
        self.assertIsNone(result["inputs"]["touches"][0]["injectHoldNs"])
        self.assertEqual(result["coverage"], "incomplete")

    def test_boolean_and_nonfinite_cpu_are_unknown(self):
        for value in (None, True, -1, float("nan"), float("inf")):
            with self.subTest(value=value):
                raw = fixture()
                raw["viewTiming"]["records"][0]["cpuNs"] = value
                result = analysis.analyze_sample(raw)
                self.assertIsNone(result["viewRecords"][0]["threadCpuNs"])
                self.assertEqual(result["viewSummary"][0]["threadCpuNs"]["count"], 0)

    def test_missing_frames_preserves_valid_view_evidence(self):
        raw = fixture()
        raw["frames"]["windows"] = []
        result = analysis.analyze_sample(raw)
        self.assertEqual(result["viewRecords"][0]["threadCpuNs"], 800)
        self.assertEqual(result["frames"]["coverage"], "incomplete")
        self.assertEqual(result["frames"]["buckets"], [])

    def test_only_first_draw_is_not_comparable_frame_coverage(self):
        raw = fixture()
        raw["frames"]["windows"][0]["frames"][0]["first_draw_frame"] = 1
        frames = analysis.analyze_sample(raw)["frames"]
        self.assertIn("no_comparable_frame_records", frames["issues"])
        self.assertEqual(frames["records"][0]["coverage"], "excluded")

    def test_entire_frame_is_kept_when_end_crosses_phase_boundary(self):
        raw = fixture()
        raw["frames"]["windows"][0]["frames"][0].update(intended_vsync_ns=raw["phases"][0]["endNs"] - 10,total_duration_ns=30)
        frame = analysis.analyze_sample(raw)["frames"]["records"][0]
        self.assertEqual(frame["phase"], "round_1")
        self.assertEqual(frame["durationNs"], 30)
        self.assertTrue(frame["crossesPhaseEnd"])

    def test_failed_sample_is_retained_and_not_counted(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            receipt["samples"][0].update(status="failed", error="synthetic failure")
            result = analysis.analyze_run(receipt, path)
            self.assertEqual(len(result["samples"]), 12)
            self.assertEqual(result["samples"][0]["receipt"]["error"], "synthetic failure")
            self.assertFalse(result["samples"][0]["eligibleRepeat"])
            self.assertEqual(result["groups"][0]["count"], 2)
            self.assertEqual(result["samples"][0]["viewRecords"][0]["threadCpuNs"], 800)

    def test_missing_cpu_rejects_repeat_while_missing_frames_remains_independent(self):
        for component in ("cpu", "frames"):
            with self.subTest(component=component), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                def change(raw):
                    if component == "cpu": raw["phases"][0]["processCpuMs"] = None
                    else: raw["frames"]["windows"] = []
                self.rewrite(path, receipt, 0, change)
                result = analysis.analyze_run(receipt, path)
                self.assertEqual(result["samples"][0]["eligibleRepeat"], component == "frames")
                self.assertFalse(result["samples"][0]["frameEligible"])
                self.assertEqual(result["groups"][0]["count"], 3 if component == "frames" else 2)
                self.assertEqual(result["coverage"], "recorded" if component == "frames" else "incomplete")
                if component == "frames":
                    self.assertEqual(result["frameCoverage"], "incomplete")
                    self.assertEqual(result["samples"][0]["frames"]["buckets"], [])

    def test_missing_required_rounds_are_retained_but_cannot_qualify(self):
        for number in (2, 4, 5, 6):
            with self.subTest(number=number), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                def change(raw):
                    raw["rounds"] = [r for r in raw["rounds"] if r["round"] != number]
                    raw["phases"] = [p for p in raw["phases"] if p["name"] != "round_" + str(number)]
                    raw["touches"] = [t for t in raw["touches"] if t["round"] != number]
                self.rewrite(path, receipt, 4, change)
                result = analysis.analyze_run(receipt, path)
                self.assertIn("round_sequence_mismatch", result["samples"][4]["issues"])
                self.assertFalse(result["samples"][4]["eligibleRepeat"])
                self.assertEqual(result["groups"][2]["count"], 2)
                self.assertEqual(len(result["samples"]), 12)
                self.assertEqual(result["samples"][4]["viewRecords"][0]["threadCpuNs"], 800)

    def test_one_first_input_cannot_impersonate_host_return_method(self):
        raw = fixture()
        raw.update(method="hideShowAndHostReturn", rounds=raw["rounds"][:1],
                   phases=raw["phases"][:1], touches=raw["touches"][:3])
        result = analysis.analyze_sample(raw)
        self.assertEqual(result["coverage"], "incomplete")
        self.assertIn("round_sequence_mismatch", result["issues"])

    def test_reentry_classification_cannot_be_replaced_by_warm_round(self):
        for number in (2, 4, 5):
            with self.subTest(number=number), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                self.rewrite(path, receipt, 4, lambda raw: raw["rounds"][number - 1].update(classification="repeat_input"))
                result = analysis.analyze_run(receipt, path)
                self.assertIn("round_sequence_mismatch", result["samples"][4]["issues"])
                self.assertFalse(result["samples"][4]["eligibleRepeat"])

    def test_fake_duplicate_or_incomplete_round_phase_is_rejected(self):
        changes = (
            lambda raw: raw["rounds"][1].update(phaseName="invented"),
            lambda raw: raw["rounds"][1].update(phaseName="round_1"),
            lambda raw: raw["phases"].append(copy.deepcopy(raw["phases"][1])),
            lambda raw: raw["phases"][1].update(status="failed"),
        )
        for index, change in enumerate(changes):
            with self.subTest(index=index), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                self.rewrite(path, receipt, 4, change)
                result = analysis.analyze_run(receipt, path)
                self.assertIn("round_phase_missing_ambiguous_or_invalid", result["samples"][4]["issues"])
                self.assertFalse(result["samples"][4]["eligibleRepeat"])

    def test_touches_must_belong_to_the_real_round_phase(self):
        raw = fixture()
        raw["touches"][3].update(round=1)
        result = analysis.analyze_sample(raw)
        self.assertIn("touch_outside_round_phase", result["issues"])
        self.assertIn("round_touch_keys_missing_or_duplicate", result["issues"])
        self.assertEqual(result["coverage"], "incomplete")

    def test_each_round_requires_all_three_distinct_touch_keys(self):
        for change in (lambda raw: raw["touches"].pop(3),
                       lambda raw: raw["touches"][3].update(key="i")):
            raw = fixture(); change(raw)
            result = analysis.analyze_sample(raw)
            self.assertIn("round_touch_keys_missing_or_duplicate", result["issues"])
            self.assertEqual(result["coverage"], "incomplete")

    def test_extra_trace_repeat_cannot_fill_no_trace_quota(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            receipt["samples"][0]["traceMode"] = "trace"
            def enable_trace(raw):
                raw["traceMode"] = "trace"
                raw["viewTiming"]["traceSections"] = True
            self.rewrite(path, receipt, 0, enable_trace)
            result = analysis.analyze_run(receipt, path)
            self.assertEqual([group["count"] for group in result["groups"][:2]], [2, 2])
            self.assertIn("insufficient_independent_samples:firstAppearance:no-trace", result["issues"])
            self.assertEqual([group["frameCoverage"] for group in result["groups"][:2]], ["partial", "partial"])

    def test_source_identity_cannot_mix_baselines(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            self.rewrite(path, receipt, 0, lambda raw: raw.update(sourceCommit="b" * 40))
            result = analysis.analyze_run(receipt, path)
            self.assertIn("sample_identity_mismatch:sourceCommit", result["issues"])
            self.assertEqual(result["groups"][0]["count"], 2)

    def test_source_identity_is_required_not_inferred_from_first_sample(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            del receipt["sourceCommit"]
            result = analysis.analyze_run(receipt, path)
            self.assertIn("source_commit_missing_or_invalid", result["issues"])
            self.assertTrue(all(group["count"] == 0 for group in result["groups"]))

    def test_duplicate_pid_or_run_id_cannot_count_twice(self):
        for key, issue in (("pid","pid_not_independent"),("runId","run_id_not_unique")):
            with self.subTest(key=key), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                value = receipt["samples"][0][key]
                receipt["samples"][1][key] = value
                self.rewrite(path, receipt, 1, lambda raw: raw.update({key:value}))
                result = analysis.analyze_run(receipt, path)
                self.assertIn(issue, result["issues"])
                self.assertEqual(result["groups"][0]["count"], 2)

    def test_absolute_or_escaping_raw_path_is_refused_before_read(self):
        for name in ("../outside.json", "/absolute.json", "Z:/absolute.json", "raw\\outside.json"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp); receipt = self.receipt(path)
                receipt["samples"] = [{**receipt["samples"][0],"raw":name}]
                with patch.object(Path, "read_bytes", side_effect=AssertionError("must not read")):
                    result = analysis.analyze_run(receipt, path)
                self.assertIn("raw_path_outside_run", result["issues"])

    def test_bad_raw_shape_retains_receipt_and_other_samples(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            sample = receipt["samples"][0]
            blob = b"[]"; (path / sample["raw"]).write_bytes(blob)
            sample["rawSha256"] = hashlib.sha256(blob).hexdigest()
            result = analysis.analyze_run(receipt, path)
            self.assertIn("raw_not_object", result["issues"])
            self.assertEqual(len(result["samples"]), 12)
            self.assertTrue(result["samples"][1]["eligibleRepeat"])

    def test_unknown_method_or_trace_mode_is_incomplete(self):
        for key in ("method", "traceMode"):
            with self.subTest(key=key):
                raw = fixture(); raw[key] = "unknown"
                self.assertEqual(analysis.analyze_sample(raw)["coverage"], "incomplete")

    def test_cli_writes_new_output_and_refuses_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            receipt_path = path / "run.json"; output = path / "analysis.json"
            receipt_path.write_text(json.dumps(receipt), encoding="utf-8")
            with patch("builtins.print"):
                self.assertEqual(analysis.main([str(receipt_path), "--out", str(output)]), 0)
            original = output.read_bytes()
            report = json.loads(original)
            self.assertEqual(report["coverage"], "recorded")
            self.assertEqual(report["frameCoverage"], "partial")
            with patch("sys.stderr"), self.assertRaises(SystemExit) as refused:
                analysis.main([str(receipt_path), "--out", str(output)])
            self.assertEqual(refused.exception.code, 2)
            self.assertEqual(original, output.read_bytes())

    def test_incomplete_cli_keeps_report_and_returns_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp); receipt = self.receipt(path)
            receipt["restoration"]["status"] = "failed"
            receipt_path = path / "run.json"; output = path / "analysis.json"
            receipt_path.write_text(json.dumps(receipt), encoding="utf-8")
            with patch("builtins.print"):
                self.assertEqual(analysis.main([str(receipt_path), "--out", str(output)]), 1)
            self.assertIn("ordinary_restoration_unproven", json.loads(output.read_text(encoding="utf-8"))["issues"])


if __name__ == "__main__":
    unittest.main()
