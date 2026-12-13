#!/usr/bin/env python3
"""Offline p0-summary schema tests; no device, ADB, Gradle, or network access."""
import copy
import contextlib
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("p0_report.py")
SPEC = importlib.util.spec_from_file_location("p0_report_under_test", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


def artifact(name):
    return {
        "path": "artifact-inputs/" + name,
        "sha256": hashlib.sha256(name.encode("utf-8")).hexdigest(),
    }


def host_identity():
    return {"os": "Linux", "python_version": "3.11.0", "machine": "x86_64"}


def device_identity():
    return {"serial": "emulator-5556", "expected_avd_name": "ci-p0-disposable"}


def sample_metric(metric_name, samples=None):
    catalog = MODULE.METRIC_CATALOG[metric_name]
    values = [1.0, 2.0, 3.0, 4.0, 5.0, 6.0] if samples is None else list(samples)
    return {
        "kind": "samples",
        "unit": catalog["unit"],
        "semantics": catalog["semantics"],
        "nullable": catalog.get("nullable", False),
        "samples": values,
        "sample_count": sum(1 for value in values if value is not None),
        "missing_sample_count": sum(1 for value in values if value is None),
    }


def aggregate_metric(metric_name, value=1.0):
    catalog = MODULE.METRIC_CATALOG[metric_name]
    return {
        "kind": "aggregate",
        "unit": catalog["unit"],
        "semantics": catalog["semantics"],
        "value": value,
    }


def metrics_for(family):
    result = {}
    for label in MODULE.LABELS:
        label_metrics = {}
        for metric_name in MODULE.SCENARIO_FAMILIES[family]["metrics"]:
            catalog = MODULE.METRIC_CATALOG[metric_name]
            if catalog["kind"] == "samples":
                label_metrics[metric_name] = sample_metric(metric_name)
            else:
                label_metrics[metric_name] = aggregate_metric(metric_name, 128 if catalog["unit"] == "bytes" else 1.0)
        result[label] = label_metrics
    return result


def coverage_for(family):
    if family == "cadence_fresh_process":
        values = {"before_trials": 1, "after_trials": 1, "before_rounds": 6, "after_rounds": 6}
    elif family == "rebind_immediate_input":
        values = {"before_rounds": 6, "after_rounds": 6}
    else:
        values = {"before_words": 100, "after_words": 100, "before_commit_events": 100, "after_commit_events": 100}
    return {"expected": dict(values), "completed": dict(values)}


def make_scenario(family, trace_mode="no_trace"):
    namespace = family + "." + trace_mode
    return {
        "namespace": namespace,
        "family": family,
        "trace_mode": trace_mode,
        "measurement_semantics": MODULE.SCENARIO_FAMILIES[family]["semantics"],
        "coverage": coverage_for(family),
        "metrics": metrics_for(family),
        "evidence_checks": {"child_passed": True},
        "collection_errors": [],
        "artifacts": {"test_fixture": family},
    }


def valid_summary():
    host = host_identity()
    device = device_identity()
    scenarios = {}
    for family in MODULE.SCENARIO_FAMILIES:
        scenario = make_scenario(family)
        scenarios[scenario["namespace"]] = scenario
    return {
        "schema": {"id": MODULE.SCHEMA_ID, "version": MODULE.SCHEMA_VERSION},
        "valid": True,
        "errors": [],
        "warnings": [],
        "identity": {
            "run_id": "p0-schema-test",
            "created_utc": "2026-01-02T03:04:05Z",
            "mode": "execute",
            "host": dict(host),
            "device": dict(device),
            "orchestrator": artifact("run-p0-baseline.py"),
            "tools": {
                "run-cadence.py": artifact("run-cadence.py"),
                "compare-rebind.py": artifact("compare-rebind.py"),
                "compare-apks.py": artifact("compare-apks.py"),
            },
        },
        "provenance": {
            "products_manifest": artifact("products.json"),
            "harness": artifact("CadenceCandidateTapTest.kt"),
            "fixture": artifact("fixture.zip"),
            "fixture_manifest": artifact("fixture-manifest.json"),
            "neutral_host_apk": artifact("host.apk"),
            "apks": {
                label: {
                    "product_apk": artifact(label + ".apk"),
                    "test_apk": artifact(label + "-tests.apk"),
                }
                for label in MODULE.LABELS
            },
            "sources": {"before": "a" * 40, "after": "b" * 40},
            "environment": {"host": dict(host), "device": dict(device)},
        },
        "scenarios": scenarios,
        "collection_errors": [],
    }


def error_codes(result):
    return {item["code"] for item in result["errors"]}


class P0ReportSchemaTest(unittest.TestCase):
    def validate(self, document):
        return MODULE.validate_summary_document(document)

    def test_valid_summary_is_machine_valid_and_finalize_preserves_validity(self):
        document = valid_summary()
        result = self.validate(document)
        self.assertTrue(result["valid"], result["errors"])
        self.assertEqual([], result["errors"])
        final = MODULE.finalize_summary_document(document)
        self.assertTrue(final["valid"], final["errors"])
        self.assertEqual([], final["errors"])

    def test_trace_namespace_can_coexist_without_merging_no_trace_namespace(self):
        document = valid_summary()
        trace = copy.deepcopy(document["scenarios"]["cadence_fresh_process.no_trace"])
        trace["namespace"] = "cadence_fresh_process.trace"
        trace["trace_mode"] = "trace"
        document["scenarios"]["cadence_fresh_process.trace"] = trace
        result = self.validate(document)
        self.assertTrue(result["valid"], result["errors"])
        self.assertIn("cadence_fresh_process.no_trace", document["scenarios"])
        self.assertIn("cadence_fresh_process.trace", document["scenarios"])

    def test_missing_provenance_is_machine_readable_invalid(self):
        document = valid_summary()
        del document["provenance"]
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("missing_required_field", error_codes(result))
        self.assertTrue(any(item["path"] == "$.provenance" for item in result["errors"]))

    def test_missing_coverage_is_invalid_not_zero(self):
        for mutate in (
            lambda scenario: scenario.pop("coverage"),
            lambda scenario: scenario["coverage"].pop("completed"),
            lambda scenario: scenario["coverage"].update({"completed": {}}),
        ):
            with self.subTest(mutate=mutate):
                document = valid_summary()
                mutate(document["scenarios"]["cadence_fresh_process.no_trace"])
                result = self.validate(document)
                self.assertFalse(result["valid"])
                self.assertIn("coverage_missing", error_codes(result))

    def test_empty_and_null_samples_are_invalid_not_zero(self):
        document = valid_summary()
        metric = document["scenarios"]["cadence_fresh_process.no_trace"]["metrics"]["before"]["ime_touch_up_handler"]
        metric.update({"samples": [], "sample_count": 0, "missing_sample_count": 0})
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("samples_missing", error_codes(result))

        document = valid_summary()
        metric = document["scenarios"]["cadence_fresh_process.no_trace"]["metrics"]["before"]["ime_touch_up_handler"]
        metric.update({"samples": [None], "sample_count": 0, "missing_sample_count": 1})
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("invalid_sample", error_codes(result))

    def test_elapsed_durations_and_aggregates_are_nonnegative_but_offsets_can_be_early(self):
        document = valid_summary()
        cadence = document["scenarios"]["cadence_fresh_process.no_trace"]["metrics"]["before"]
        for name in ("i_up_submission_lateness", "i_planned_up_to_dispatch"):
            cadence[name]["samples"][0] = -0.25
        self.assertTrue(MODULE.finalize_summary_document(document)["valid"])
        for bad in (-0.25, float("inf"), float("nan")):
            with self.subTest(value=bad):
                cadence["ime_touch_up_handler"]["samples"][0] = bad
                self.assertIn("invalid_sample", error_codes(MODULE.finalize_summary_document(document)))
        cadence["ime_touch_up_handler"]["samples"][0] = 0
        document["scenarios"]["backend_completion_replay.no_trace"]["metrics"]["after"]["p95_ms"]["value"] = -1
        self.assertIn("invalid_metric_value", error_codes(self.validate(document)))

    def test_nullable_preedit_sample_must_count_nulls_explicitly(self):
        document = valid_summary()
        metric = document["scenarios"]["cadence_fresh_process.no_trace"]["metrics"]["before"]["n_dispatch_up_to_preedit_collector"]
        metric.update({"samples": [None, 2.5], "sample_count": 1, "missing_sample_count": 1})
        result = self.validate(document)
        self.assertTrue(result["valid"], result["errors"])

        metric["missing_sample_count"] = 0
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("sample_count_mismatch", error_codes(result))

    def test_nonnullable_catalog_metric_cannot_opt_into_null_samples(self):
        document = valid_summary()
        metric = document["scenarios"]["cadence_fresh_process.no_trace"]["metrics"]["before"]["ime_touch_up_handler"]
        metric.update({"nullable": True, "samples": [None, 1.0], "sample_count": 1, "missing_sample_count": 1})
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("invalid_metric_nullable", error_codes(result))

    def test_trace_mixing_is_machine_readable_invalid(self):
        document = valid_summary()
        scenario = document["scenarios"]["cadence_fresh_process.no_trace"]
        scenario["trace_modes"] = ["no_trace", "trace"]
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("trace_mode_mixed", error_codes(result))

        document = valid_summary()
        scenario = document["scenarios"]["cadence_fresh_process.no_trace"]
        scenario["trace_mode"] = "trace"
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("trace_mode_mixed", error_codes(result))

    def test_wrong_metric_unit_or_semantics_is_invalid(self):
        document = valid_summary()
        metric = document["scenarios"]["backend_completion_replay.no_trace"]["metrics"]["after"]["p50_ms"]
        metric["unit"] = "frames"
        metric["semantics"] = "end-to-end input-to-display latency"
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("invalid_metric_unit", error_codes(result))
        self.assertIn("invalid_metric_semantics", error_codes(result))

    def test_unknown_extension_fields_and_metrics_warn_without_failing(self):
        document = valid_summary()
        document["future_top_level"] = {"version": 99}
        scenario = document["scenarios"]["cadence_fresh_process.no_trace"]
        scenario["future_scenario_field"] = True
        metric = scenario["metrics"]["before"]["ime_touch_up_handler"]
        metric["future_metric_field"] = "kept as extension data"
        metric = sample_metric("ime_touch_up_handler")
        metric.pop("nullable", None)
        scenario["metrics"]["before"]["experimental_extension_metric"] = {
            "kind": "samples",
            "unit": "ms",
            "semantics": "experimental extension samples; not a P0 latency aggregate",
            "nullable": False,
            "samples": [1.0],
            "sample_count": 1,
            "missing_sample_count": 0,
        }
        result = self.validate(document)
        self.assertTrue(result["valid"], result["errors"])
        warning_codes = {item["code"] for item in result["warnings"]}
        self.assertIn("unknown_extension_field", warning_codes)
        self.assertIn("unknown_extension_metric", warning_codes)

    def test_long_lived_local_avd_identity_is_invalid(self):
        for serial, avd in (("emulator-5574", "ci-p0-disposable"), ("emulator-5556", "rime")):
            with self.subTest(serial=serial, avd=avd):
                document = valid_summary()
                document["identity"]["device"].update({"serial": serial, "expected_avd_name": avd})
                document["provenance"]["environment"]["device"].update({"serial": serial, "expected_avd_name": avd})
                result = self.validate(document)
                self.assertFalse(result["valid"])
                self.assertIn("non_disposable_local_avd", error_codes(result))

    def test_declared_validity_must_be_consistent_with_machine_reasons(self):
        document = valid_summary()
        document["valid"] = False
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("declared_valid_inconsistent", error_codes(result))

        document = valid_summary()
        document["errors"] = [MODULE.issue("artifact_invalid", "$.x", "declared reason")]
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("declared_valid_inconsistent", error_codes(result))

    def test_collection_errors_are_machine_readable_invalid_evidence(self):
        document = valid_summary()
        document["collection_errors"] = [MODULE.issue("artifact_missing", "cadence/comparison.json", "missing measurement artifact")]
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("artifact_missing", error_codes(result))

    def test_false_evidence_check_is_invalid(self):
        document = valid_summary()
        document["scenarios"]["rebind_immediate_input.no_trace"]["evidence_checks"]["model_mapped"] = False
        result = self.validate(document)
        self.assertFalse(result["valid"])
        self.assertIn("evidence_check_failed", error_codes(result))

    def test_metric_semantics_keep_forbidden_interpretations_explicit(self):
        catalog = MODULE.METRIC_CATALOG
        self.assertIn("not input-to-photon latency", catalog["ime_dispatch_up_to_editor_draw"]["semantics"])
        self.assertIn("not input-to-display latency", catalog["p50_ms"]["semantics"])
        self.assertIn("not frame presentation latency", catalog["first_touch_to_preedit_observed_ms"]["semantics"])
        self.assertIn("never zero-filled", catalog["n_dispatch_up_to_preedit_collector"]["semantics"])

    def test_cli_validate_writes_machine_readable_result(self):
        with tempfile.TemporaryDirectory(prefix="p0-report-cli-test-") as temporary:
            root = Path(temporary)
            summary = root / "p0-summary.json"
            validation = root / "validation.json"
            summary.write_text(json.dumps(valid_summary()), encoding="utf-8")
            stdout = io.StringIO()
            with contextlib.redirect_stdout(stdout):
                code = MODULE.main(["validate", str(summary), "--output", str(validation)])
            self.assertEqual(0, code)
            self.assertTrue(json.loads(stdout.getvalue())["valid"])
            self.assertTrue(json.loads(validation.read_text(encoding="utf-8"))["valid"])

            broken = valid_summary()
            del broken["provenance"]
            summary.write_text(json.dumps(broken), encoding="utf-8")
            stdout = io.StringIO()
            with contextlib.redirect_stdout(stdout):
                code = MODULE.main(["validate", str(summary)])
            self.assertEqual(2, code)
            result = json.loads(stdout.getvalue())
            self.assertFalse(result["valid"])
            self.assertIn("missing_required_field", error_codes(result))


class P0ArtifactExtractionTest(unittest.TestCase):
    def cadence_comparison(self):
        comparison = {}
        for label, source in (("before", "a" * 40), ("after", "b" * 40)):
            trials = []
            for values in ([80.0, 2.0, 3.0, 4.0, 5.0, 60.0], [90.0, 7.0, 8.0, 9.0, 10.0, 11.0]):
                trials.append({
                    "timings_ms": [
                        {"round": round_id, **{name: value for name in MODULE.CADENCE_METRICS}}
                        for round_id, value in enumerate(values, start=1)
                    ],
                    "ime": {
                        "rounds": [
                            {"round": round_id, **{name: {"geometry_valid": True} for name in ("n", "i", "select")}}
                            for round_id in range(1, 7)
                        ],
                        "commit": source,
                        "model_mapped": True,
                        "fcitx_core_mapped": False,
                        "injection_protocol": MODULE.CADENCE_PROTOCOL,
                    },
                })
            comparison[label] = trials
        return comparison

    def extract_cadence(self, comparison, *, profile=False):
        with tempfile.TemporaryDirectory(prefix="p0-cadence-groups-test-") as temporary:
            root = Path(temporary)
            (root / "comparison.json").write_text(json.dumps(comparison), encoding="utf-8")
            (root / "run-manifest.json").write_text(json.dumps({"profile": profile}), encoding="utf-8")
            return MODULE.build_cadence_scenario(
                root,
                expected_trials=2,
                expected_sources={"before": "a" * 40, "after": "b" * 40},
                child_passed=True,
            )

    def finalize_cadence(self, scenario):
        document = valid_summary()
        document["scenarios"][scenario["namespace"]] = scenario
        return MODULE.finalize_summary_document(document)

    def test_cadence_separates_first_and_subsequent_rounds_per_process(self):
        scenario = self.extract_cadence(self.cadence_comparison())
        final = self.finalize_cadence(scenario)
        self.assertTrue(final["valid"], final["errors"])
        groups = scenario["extensions"]["cadence_groups"]
        cold = groups["cold_first_round"]
        warm = groups["warm_subsequent_rounds"]
        metric = "ime_dispatch_up_to_editor_draw"
        self.assertEqual([80.0, 90.0], cold["metrics"]["before"][metric]["samples"])
        self.assertEqual([2.0, 3.0, 4.0, 5.0, 60.0, 7.0, 8.0, 9.0, 10.0, 11.0], warm["metrics"]["before"][metric]["samples"])
        for label in MODULE.LABELS:
            self.assertEqual(2, cold["metrics"][label][metric]["sample_count"])
            self.assertEqual(10, warm["metrics"][label][metric]["sample_count"])
            self.assertEqual(2, cold["coverage"]["completed"][label + "_rounds"])
            self.assertEqual(10, warm["coverage"]["completed"][label + "_rounds"])
            self.assertEqual(12, scenario["metrics"][label][metric]["sample_count"])
            self.assertEqual(2, scenario["coverage"]["completed"][label + "_trials"])
        trials = scenario["extensions"]["cadence_trials"]["before"]
        self.assertEqual([1, 2], [trial["trial"] for trial in trials])
        self.assertTrue(all(trial["round_coverage_complete"] for trial in trials))
        self.assertEqual([1, 2, 3, 4, 5, 6], trials[0]["observed_round_ids"])
        self.assertEqual([90.0], trials[1]["groups"]["cold_first_round"]["metrics"][metric]["samples"])
        self.assertIn("auxiliary", scenario["extensions"]["pooled_metrics_semantics"])
        self.assertIn("not OS page-cache cold", cold["measurement_semantics"])

    def test_cadence_grouping_uses_round_identity_even_if_rows_are_reordered(self):
        comparison = self.cadence_comparison()
        comparison["before"][0]["timings_ms"].reverse()
        scenario = self.extract_cadence(comparison, profile=True)
        self.assertEqual("cadence_fresh_process.trace", scenario["namespace"])
        self.assertEqual([], scenario["collection_errors"])
        cold = scenario["extensions"]["cadence_groups"]["cold_first_round"]
        self.assertEqual([80.0, 90.0], cold["metrics"]["before"]["ime_touch_up_handler"]["samples"])

    def test_cadence_missing_first_round_never_relabels_first_remaining_row(self):
        comparison = self.cadence_comparison()
        for trial in comparison["before"]:
            del trial["timings_ms"][0]
        scenario = self.extract_cadence(comparison)
        final = self.finalize_cadence(scenario)
        self.assertFalse(final["valid"])
        self.assertIn("cadence_round_coverage_incomplete", error_codes(final))
        self.assertIn("coverage_incomplete", error_codes(final))
        groups = scenario["extensions"]["cadence_groups"]
        self.assertEqual({}, groups["cold_first_round"]["metrics"]["before"])
        self.assertEqual(0, groups["cold_first_round"]["coverage"]["completed"]["before_rounds"])
        self.assertEqual(10, groups["warm_subsequent_rounds"]["metrics"]["before"]["ime_touch_up_handler"]["sample_count"])
        trials = scenario["extensions"]["cadence_trials"]["before"]
        self.assertEqual([2, 3, 4, 5, 6], trials[0]["observed_round_ids"])
        self.assertEqual([], trials[0]["groups"]["cold_first_round"]["round_ids"])

    def test_cadence_total_round_count_cannot_hide_incomplete_individual_trial(self):
        comparison = self.cadence_comparison()
        moved = comparison["before"][0]["timings_ms"].pop()
        comparison["before"][1]["timings_ms"].append(moved)
        scenario = self.extract_cadence(comparison)
        self.assertEqual(12, scenario["coverage"]["completed"]["before_rounds"])
        final = self.finalize_cadence(scenario)
        self.assertFalse(final["valid"])
        self.assertIn("cadence_round_coverage_incomplete", error_codes(final))
        records = scenario["extensions"]["cadence_trials"]["before"]
        self.assertEqual([False, False], [record["round_coverage_complete"] for record in records])
        self.assertEqual(12, scenario["metrics"]["before"]["ime_touch_up_handler"]["sample_count"])

    def test_cadence_duplicate_or_invalid_identity_never_becomes_a_cold_sample(self):
        for identity in (2, 0, 7, None, True, "1", 1.0):
            with self.subTest(identity=identity):
                comparison = self.cadence_comparison()
                comparison["before"][0]["timings_ms"][0]["round"] = identity
                scenario = self.extract_cadence(comparison)
                final = self.finalize_cadence(scenario)
                self.assertFalse(final["valid"])
                self.assertIn("cadence_round_coverage_incomplete", error_codes(final))
                cold = scenario["extensions"]["cadence_groups"]["cold_first_round"]
                self.assertEqual([90.0], cold["metrics"]["before"]["ime_touch_up_handler"]["samples"])
                self.assertEqual(12, scenario["metrics"]["before"]["ime_touch_up_handler"]["sample_count"])

    def test_cadence_nullable_preedit_missing_samples_remain_explicit_per_group(self):
        comparison = self.cadence_comparison()
        metric = "n_dispatch_up_to_preedit_collector"
        for trial in comparison["before"]:
            trial["timings_ms"][0][metric] = None
        comparison["before"][1]["timings_ms"][1][metric] = None
        scenario = self.extract_cadence(comparison)
        final = self.finalize_cadence(scenario)
        self.assertTrue(final["valid"], final["errors"])
        groups = scenario["extensions"]["cadence_groups"]
        cold = groups["cold_first_round"]["metrics"]["before"][metric]
        warm = groups["warm_subsequent_rounds"]["metrics"]["before"][metric]
        self.assertEqual([None, None], cold["samples"])
        self.assertEqual((0, 2), (cold["sample_count"], cold["missing_sample_count"]))
        self.assertEqual((9, 1), (warm["sample_count"], warm["missing_sample_count"]))

    def test_cadence_missing_metric_is_not_filled_in_groups(self):
        comparison = self.cadence_comparison()
        metric = "ime_touch_up_handler"
        for trial in comparison["before"]:
            del trial["timings_ms"][0][metric]
        scenario = self.extract_cadence(comparison)
        final = self.finalize_cadence(scenario)
        self.assertFalse(final["valid"])
        self.assertIn("artifact_incomplete", error_codes(final))
        cold = scenario["extensions"]["cadence_groups"]["cold_first_round"]
        self.assertNotIn(metric, cold["metrics"]["before"])

    def test_cadence_missing_trial_timings_preserves_only_observed_group_coverage(self):
        comparison = self.cadence_comparison()
        del comparison["before"][0]["timings_ms"]
        scenario = self.extract_cadence(comparison)
        final = self.finalize_cadence(scenario)
        self.assertFalse(final["valid"])
        self.assertIn("artifact_incomplete", error_codes(final))
        record = scenario["extensions"]["cadence_trials"]["before"][0]
        self.assertIsNone(record["observed_round_ids"])
        self.assertEqual({}, record["groups"])
        cold = scenario["extensions"]["cadence_groups"]["cold_first_round"]
        self.assertEqual(1, cold["coverage"]["completed"]["before_rounds"])
        self.assertEqual([90.0], cold["metrics"]["before"]["ime_touch_up_handler"]["samples"])

    def test_missing_cadence_artifacts_remain_missing_not_zero(self):
        with tempfile.TemporaryDirectory(prefix="p0-cadence-missing-test-") as temporary:
            scenario = MODULE.build_cadence_scenario(
                Path(temporary),
                expected_trials=1,
                expected_sources={"before": "a" * 40, "after": "b" * 40},
                child_passed=False,
            )
        self.assertEqual({}, scenario["coverage"]["completed"])
        self.assertEqual({"before": {}, "after": {}}, scenario["metrics"])
        for group in scenario["extensions"]["cadence_groups"].values():
            self.assertEqual({}, group["coverage"]["completed"])
            self.assertEqual({"before": {}, "after": {}}, group["metrics"])
        self.assertFalse(any(value == 0 for value in scenario["coverage"]["completed"].values()))
        self.assertIn("artifact_missing", {item["code"] for item in scenario["collection_errors"]})

    def test_rebind_source_revision_mismatch_is_an_evidence_failure(self):
        with tempfile.TemporaryDirectory(prefix="p0-rebind-source-test-") as temporary:
            root = Path(temporary)
            rounds = [
                {
                    "first_touch_to_preedit_observed_ms": 1.0,
                    "first_touch_to_candidate_view_bound_ms": 2.0,
                    "candidate_touch_to_editor_observed_ms": 3.0,
                }
                for _ in range(6)
            ]
            comparison = {
                label: {
                    "passed": True,
                    "model_mapped": True,
                    "commit": "c" * 40,
                    "harness_commit": "c" * 40,
                    "rounds": rounds,
                }
                for label in MODULE.LABELS
            }
            (root / "comparison.json").write_text(json.dumps(comparison), encoding="utf-8")
            scenario = MODULE.build_rebind_scenario(
                root,
                expected_sources={"before": "a" * 40, "after": "b" * 40},
                child_passed=True,
            )
        self.assertFalse(scenario["evidence_checks"]["source_revision_matches"])

    def test_backend_missing_metric_is_absent_not_zero(self):
        with tempfile.TemporaryDirectory(prefix="p0-backend-missing-test-") as temporary:
            root = Path(temporary)
            result = {
                "harness_commit": "a" * 40,
                "model_mapped": True,
                "commits": ["same"],
                "words": 100,
                "keys": 100,
                "p95_ms": 2.0,
                "p99_ms": 3.0,
                "entry_identity_changes": 0,
                "art_objects_allocated": 10,
                "art_bytes_allocated": 128,
                "events": {"CommitStringEvent": 100},
            }
            for label in MODULE.LABELS:
                (root / ("direct-stable-" + label + "-wanxiang.json")).write_text(json.dumps(result), encoding="utf-8")
            scenario = MODULE.build_backend_scenario(
                root,
                expected_sources={"before": "a" * 40, "after": "a" * 40},
                child_passed=True,
            )
        self.assertNotIn("p50_ms", scenario["metrics"]["before"])
        self.assertIn("artifact_incomplete", {item["code"] for item in scenario["collection_errors"]})


if __name__ == "__main__":
    unittest.main()
