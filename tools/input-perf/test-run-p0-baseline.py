#!/usr/bin/env python3
"""Offline orchestration tests for run-p0-baseline.py; every subprocess is mocked."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("run-p0-baseline.py")
SPEC = importlib.util.spec_from_file_location("run_p0_baseline_under_test", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)

SERIAL = "emulator-5556"
AVD = "ci-p0-disposable"
PROTOCOL = "fixed_cadence_100ms_input_manager_async_cached_targets_v2"


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def adb_response(command, serial=SERIAL, avd=AVD, state="device", avd_output=None):
    parts = command[3:]
    stdout = ""
    if parts == ["get-serialno"]:
        stdout = serial + "\n"
    elif parts == ["get-state"]:
        stdout = state + "\n"
    elif parts == ["emu", "avd", "name"]:
        stdout = avd_output if avd_output is not None else avd + "\nOK\n"
    elif parts[:2] == ["shell", "getprop"]:
        stdout = "test-property\n"
    return subprocess.CompletedProcess(command, 0, stdout, "")


def cadence_payload(sources):
    timing_row = {
        "injection_up_to_ime_dispatch": 1.0,
        "ime_dispatch_up_to_commit_collector": 2.0,
        "ime_dispatch_up_to_editor_input_connection": 3.0,
        "ime_dispatch_up_to_editor_change": 4.0,
        "ime_dispatch_up_to_editor_draw": 5.0,
        "ime_touch_up_handler": 1.5,
        "n_dispatch_up_to_preedit_collector": 0.5,
        "i_planned_up_to_dispatch": 0.25,
        "i_actual_inject_up_to_dispatch": 0.25,
        "i_up_submission_lateness": 0.0,
    }
    touch = {"geometry_valid": True}
    payload = {}
    for label in ("before", "after"):
        payload[label] = [{
            "timings_ms": [{"round": round_id, **timing_row} for round_id in range(1, 7)],
            "ime": {
                "rounds": [{"round": round_id, "n": dict(touch), "i": dict(touch), "select": dict(touch)} for round_id in range(1, 7)],
                "commit": sources[label],
                "model_mapped": True,
                "fcitx_core_mapped": False,
                "injection_protocol": PROTOCOL,
            },
        }]
    return payload


def write_cadence_artifacts(output, sources):
    write_json(output / "comparison.json", cadence_payload(sources))
    write_json(output / "run-manifest.json", {"profile": False})


def write_rebind_artifacts(output, sources):
    row = {
        "first_touch_to_preedit_observed_ms": 1.0,
        "first_touch_to_candidate_view_bound_ms": 2.0,
        "candidate_touch_to_editor_observed_ms": 3.0,
    }
    comparison = {
        label: {
            "passed": True,
            "commit": sources[label],
            "harness_commit": sources[label],
            "model_mapped": True,
            "rounds": [dict(row) for _ in range(6)],
        }
        for label in ("before", "after")
    }
    write_json(output / "comparison.json", comparison)


def write_backend_artifacts(output, sources):
    commits = ["same output"]
    for label in ("before", "after"):
        write_json(output / ("direct-stable-" + label + "-wanxiang.json"), {
            "harness_commit": sources[label],
            "model_mapped": True,
            "commits": commits,
            "words": 100,
            "keys": 100,
            "p50_ms": 1.0,
            "p95_ms": 2.0,
            "p99_ms": 3.0,
            "entry_identity_changes": 0,
            "art_objects_allocated": 10,
            "art_bytes_allocated": 128,
            "events": {"CommitStringEvent": 100},
        })


class RunP0BaselineTest(unittest.TestCase):
    def setUp(self):
        # platform.platform() can invoke uname on Linux. Host discovery must not
        # enter the mocked device/benchmark subprocess protocol.
        host_platform = patch.object(MODULE.platform, "platform", return_value="test-platform")
        host_platform.start()
        self.addCleanup(host_platform.stop)
        temporary = tempfile.TemporaryDirectory(prefix="run-p0-baseline-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.apks = self.root / "apks"
        self.apks.mkdir()
        self.fixture = self.root / "fixture.zip"
        self.fixture.write_bytes(b"frozen fixture bytes")
        self.host = self.root / "host.apk"
        self.host.write_bytes(b"neutral host bytes")
        self.manifest = self.root / "fixture-manifest.json"
        self.manifest.write_text(json.dumps({
            "fixture_sha256": hashlib.sha256(self.fixture.read_bytes()).hexdigest(),
        }), encoding="utf-8")
        self.output = self.root / "output"
        self.sources = {"before": "a" * 40, "after": "b" * 40}
        apk_hashes = {}
        for label, source in self.sources.items():
            (self.apks / (label + "-commit.txt")).write_text(source, encoding="utf-8")
            for suffix in (".apk", "-tests.apk"):
                name = label + suffix
                data = (name + " mock bytes").encode("utf-8")
                (self.apks / name).write_bytes(data)
                apk_hashes[name] = hashlib.sha256(data).hexdigest()
        harness = SCRIPT.with_name("CadenceCandidateTapTest.kt")
        self.products = {
            "sources": dict(self.sources),
            "apks": apk_hashes,
            "harness_sha256": hashlib.sha256(harness.read_bytes()).hexdigest(),
            "protocol": PROTOCOL,
        }
        self.write_products()
        self.argv = [
            "--serial", SERIAL,
            "--expected-avd-name", AVD,
            "--apks", str(self.apks),
            "--fixture", str(self.fixture),
            "--fixture-manifest", str(self.manifest),
            "--host", str(self.host),
            "--output", str(self.output),
            "--trials", "1",
        ]

    def write_products(self):
        (self.apks / "products.json").write_text(json.dumps(self.products), encoding="utf-8")

    def namespace(self, extra=()):
        return MODULE.build_parser().parse_args([*self.argv, *extra])

    def run_main(self, extra=(), argv=None):
        stdout = io.StringIO()
        stderr = io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = MODULE.main([*(argv or self.argv), *extra])
        return code, stdout.getvalue(), stderr.getvalue()

    def summary(self):
        return json.loads((self.output / "p0-summary.json").read_text(encoding="utf-8"))

    def plan(self):
        return json.loads((self.output / "plan.json").read_text(encoding="utf-8"))

    def error_codes(self, document):
        return {item["code"] for item in document["errors"]}

    def replace_argv(self, output=None, serial=None, avd=None):
        argv = list(self.argv)
        for flag, value in (("--output", output), ("--serial", serial), ("--expected-avd-name", avd)):
            if value is not None:
                argv[argv.index(flag) + 1] = str(value)
        return argv

    def test_import_does_not_parse_arguments_or_touch_device(self):
        spec = importlib.util.spec_from_file_location("run_p0_baseline_import_probe", SCRIPT)
        probe = importlib.util.module_from_spec(spec)
        assert spec.loader is not None
        with patch.object(MODULE.argparse.ArgumentParser, "parse_args") as parse, patch.object(MODULE.subprocess, "run") as run:
            spec.loader.exec_module(probe)
        parse.assert_not_called()
        run.assert_not_called()
        self.assertFalse(self.output.exists())

    def test_default_is_dry_run_plan_and_never_queries_device(self):
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main()
        self.assertEqual(0, code, stderr)
        run.assert_not_called()
        plan = self.plan()
        self.assertEqual("dry_run", plan["mode"])
        self.assertEqual("execution_not_authorized", plan["refusal"]["code"])
        self.assertTrue(plan["disposable_emulator_required"])
        summary = self.summary()
        self.assertEqual(plan["sampling_order"], summary["extensions"]["sampling_order"])
        self.assertEqual(["before", "after"], plan["sampling_order"]["labels"])
        self.assertIn("product_order_confounded", {issue["code"] for issue in summary["warnings"]})
        self.assertFalse(summary["valid"])
        self.assertIn("execution_not_authorized", self.error_codes(summary))
        self.assertIn("coverage_missing", self.error_codes(summary))
        self.assertFalse((self.output / "child-status.json").exists())
        self.assertEqual({
            "cadence_fresh_process.no_trace",
            "rebind_immediate_input.no_trace",
            "backend_completion_replay.no_trace",
        }, set(summary["scenarios"]))
        self.assertNotIn("total_latency", json.dumps(summary["scenarios"]).lower())

    def test_cli_validation_rejects_bad_identity_and_long_lived_local_avd(self):
        args = self.namespace()
        args.serial = "physical-serial"
        self.assertIn("invalid_serial", {item["code"] for item in MODULE.cli_validation_errors(args)})
        args = self.namespace()
        args.expected_avd_name = "bad avd name"
        self.assertIn("invalid_avd_name", {item["code"] for item in MODULE.cli_validation_errors(args)})
        args = self.namespace()
        args.trials = 0
        self.assertIn("invalid_trials", {item["code"] for item in MODULE.cli_validation_errors(args)})
        for serial, avd in ((MODULE.LOCAL_LONG_LIVED_SERIAL, AVD), (SERIAL, MODULE.LOCAL_LONG_LIVED_AVD)):
            with self.subTest(serial=serial, avd=avd):
                args = self.namespace()
                args.serial = serial
                args.expected_avd_name = avd
                self.assertIn("non_disposable_local_avd", {item["code"] for item in MODULE.cli_validation_errors(args)})

        argv = self.replace_argv(serial=MODULE.LOCAL_LONG_LIVED_SERIAL)
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main(argv=argv)
        self.assertEqual(2, code)
        run.assert_not_called()
        self.assertIn("non_disposable_local_avd", self.error_codes(self.summary()))

    def test_steps_are_ordered_and_forward_explicit_serial_avd_reset_and_inputs(self):
        args = self.namespace(["--execute-destructive-device-run"])
        steps = MODULE.build_steps(args)
        self.assertEqual(
            ["cadence_fresh_process", "rebind_immediate_input", "backend_completion_replay"],
            [step["scenario"] for step in steps],
        )
        self.assertEqual([1, 2, 3], [step["order"] for step in steps])
        for step in steps:
            argv = step["argv"]
            self.assertEqual(SERIAL, argv[argv.index("--serial") + 1])
            self.assertEqual(AVD, argv[argv.index("--expected-avd-name") + 1])
            self.assertIn("--allow-destructive-reset", argv)
            self.assertIn(str(self.output), step["output_dir"])
        cadence = steps[0]["argv"]
        self.assertEqual(str(self.fixture_manifest if hasattr(self, "fixture_manifest") else self.manifest), cadence[cadence.index("--fixture-manifest") + 1])
        backend = steps[2]["argv"]
        self.assertEqual(str(self.apks / "before.apk"), backend[2])
        self.assertEqual(str(self.apks / "after.apk"), backend[3])
        self.assertEqual(str(self.apks / "before-tests.apk"), backend[4])
        self.assertEqual(str(self.apks / "after-tests.apk"), backend[backend.index("--after-tests") + 1])

    def test_static_apk_hash_mismatch_refuses_execute_before_adb_or_children(self):
        (self.apks / "after.apk").write_bytes(b"corrupted after product")
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        run.assert_not_called()
        summary = self.summary()
        self.assertFalse(summary["valid"])
        self.assertIn("artifact_hash_mismatch", self.error_codes(summary))
        self.assertIn("artifact_hash_mismatch", {item["code"] for item in self.plan()["preflight_errors"]})
        self.assertFalse((self.output / "child-status.json").exists())

    def test_fixture_hash_mismatch_refuses_execute_before_adb_or_children(self):
        self.manifest.write_text(json.dumps({"fixture_sha256": "0" * 64}), encoding="utf-8")
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        run.assert_not_called()
        self.assertIn("artifact_hash_mismatch", self.error_codes(self.summary()))

    def test_execute_verifies_serial_state_and_avd_before_children(self):
        events = []

        def fake_run(command, **kwargs):
            if command[0] == "adb":
                events.append(("adb", list(command[3:])))
                return adb_response(command)
            events.append(("child", Path(command[1]).name))
            return subprocess.CompletedProcess(command, 0, "OK\n", "")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        child_names = [value for kind, value in events if kind == "child"]
        self.assertEqual(["run-cadence.py", "compare-rebind.py", "compare-apks.py"], child_names)
        emu_index = events.index(("adb", ["emu", "avd", "name"]))
        first_child_index = next(index for index, event in enumerate(events) if event[0] == "child")
        self.assertLess(emu_index, first_child_index)
        self.assertEqual(["get-serialno"], events[0][1])
        self.assertEqual(["get-state"], events[1][1])
        summary = self.summary()
        self.assertFalse(summary["valid"])
        self.assertIn("artifact_missing", self.error_codes(summary))
        statuses = json.loads((self.output / "child-status.json").read_text(encoding="utf-8"))
        self.assertEqual(["cadence_fresh_process", "rebind_immediate_input", "backend_completion_replay"], list(statuses))
        self.assertTrue(all(status["passed"] for status in statuses.values()))

    def test_avd_console_blank_lines_are_ignored_during_identity_verification(self):
        def fake_run(command, **kwargs):
            return adb_response(command, avd_output=AVD + "\n\nOK\n\n")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            identity = MODULE.verify_device_identity(self.namespace())
        self.assertEqual(AVD, identity["observed_avd_name"])

    def test_wrong_avd_stops_before_children_and_marks_summary_invalid(self):
        events = []

        def fake_run(command, **kwargs):
            if command[0] == "adb":
                events.append(("adb", list(command[3:])))
                return adb_response(command, avd="other-avd")
            events.append(("child", Path(command[1]).name))
            return subprocess.CompletedProcess(command, 0, "", "")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        self.assertFalse(any(kind == "child" for kind, value in events))
        summary = self.summary()
        self.assertFalse(summary["valid"])
        self.assertIn("device_preflight_failed", self.error_codes(summary))

    def test_wrong_serial_stops_before_children_and_marks_summary_invalid(self):
        events = []

        def fake_run(command, **kwargs):
            if command[0] == "adb":
                events.append(("adb", list(command[3:])))
                return adb_response(command, serial="emulator-5999")
            events.append(("child", Path(command[1]).name))
            return subprocess.CompletedProcess(command, 0, "", "")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        self.assertEqual([("adb", ["get-serialno"])], events)
        summary = self.summary()
        self.assertFalse(summary["valid"])
        self.assertIn("device_preflight_failed", self.error_codes(summary))

    def test_child_failure_preserves_partial_evidence_and_skips_later_scenarios(self):
        def fake_run(command, **kwargs):
            if command[0] == "adb":
                return adb_response(command)
            script = Path(command[1]).name
            output = Path(command[command.index("--output") + 1])
            output.mkdir(parents=True, exist_ok=True)
            if script == "run-cadence.py":
                write_json(output / "comparison.json", {"before": [], "after": []})
                return subprocess.CompletedProcess(command, 0, "cadence partial\n", "")
            if script == "compare-rebind.py":
                return subprocess.CompletedProcess(command, 7, "", "rebind failed\n")
            raise AssertionError("backend child must not start after rebind failure")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        statuses = json.loads((self.output / "child-status.json").read_text(encoding="utf-8"))
        self.assertEqual(["cadence_fresh_process", "rebind_immediate_input"], list(statuses))
        self.assertTrue(statuses["cadence_fresh_process"]["passed"])
        self.assertFalse(statuses["rebind_immediate_input"]["passed"])
        self.assertTrue((self.output / "cadence" / "comparison.json").is_file())
        self.assertTrue((self.output / "child-logs" / "cadence_fresh_process.log").is_file())
        self.assertTrue((self.output / "child-logs" / "rebind_immediate_input.log").is_file())
        summary = self.summary()
        self.assertFalse(summary["valid"])
        codes = self.error_codes(summary)
        self.assertIn("child_failed", codes)
        self.assertIn("scenario_not_executed", codes)
        self.assertIn("coverage_incomplete", codes)

    def test_successful_mocked_children_produce_valid_namespaced_summary(self):
        def fake_run(command, **kwargs):
            if command[0] == "adb":
                return adb_response(command)
            script = Path(command[1]).name
            output = Path(command[command.index("--output") + 1])
            output.mkdir(parents=True, exist_ok=True)
            if script == "run-cadence.py":
                write_cadence_artifacts(output, self.sources)
            elif script == "compare-rebind.py":
                write_rebind_artifacts(output, self.sources)
            elif script == "compare-apks.py":
                write_backend_artifacts(output, self.sources)
            else:
                raise AssertionError("unexpected child script " + script)
            return subprocess.CompletedProcess(command, 0, "OK\n", "")

        with patch.object(MODULE.subprocess, "run", side_effect=fake_run):
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(0, code, stderr + stdout)
        summary = self.summary()
        self.assertTrue(summary["valid"], summary["errors"])
        self.assertEqual([], summary["errors"])
        self.assertEqual({
            "cadence_fresh_process.no_trace",
            "rebind_immediate_input.no_trace",
            "backend_completion_replay.no_trace",
        }, set(summary["scenarios"]))
        for scenario in summary["scenarios"].values():
            self.assertTrue(all(scenario["evidence_checks"].values()), scenario["evidence_checks"])
            self.assertEqual("no_trace", scenario["trace_mode"])
            self.assertNotIn("total_latency", json.dumps(scenario).lower())
        backend = summary["scenarios"]["backend_completion_replay.no_trace"]
        self.assertIn("not input-to-display latency", backend["metrics"]["before"]["p50_ms"]["semantics"])
        rebind = summary["scenarios"]["rebind_immediate_input.no_trace"]
        self.assertIn("not frame presentation latency", rebind["metrics"]["before"]["first_touch_to_preedit_observed_ms"]["semantics"])

    def test_dry_run_provenance_records_script_apk_fixture_and_harness_hashes(self):
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main()
        self.assertEqual(0, code)
        run.assert_not_called()
        summary = self.summary()
        provenance = summary["provenance"]
        self.assertEqual(hashlib.sha256(self.fixture.read_bytes()).hexdigest(), provenance["fixture"]["sha256"])
        self.assertEqual(hashlib.sha256((SCRIPT.with_name("CadenceCandidateTapTest.kt")).read_bytes()).hexdigest(), provenance["harness"]["sha256"])
        self.assertEqual(hashlib.sha256((self.apks / "before.apk").read_bytes()).hexdigest(), provenance["apks"]["before"]["product_apk"]["sha256"])
        self.assertEqual(hashlib.sha256(SCRIPT.read_bytes()).hexdigest(), summary["identity"]["orchestrator"]["sha256"])
        self.assertEqual({"run-cadence.py", "compare-rebind.py", "compare-apks.py"}, set(summary["identity"]["tools"]))
        self.assertEqual(self.sources, provenance["sources"])

    def test_nonempty_output_is_refused_before_any_write_or_device_query(self):
        self.output.mkdir()
        (self.output / "keep-me.txt").write_text("prior evidence", encoding="utf-8")
        with patch.object(MODULE.subprocess, "run") as run:
            code, stdout, stderr = self.run_main(["--execute-destructive-device-run"])
        self.assertEqual(2, code)
        run.assert_not_called()
        self.assertIn("orchestrator_error", stderr)
        self.assertEqual("prior evidence", (self.output / "keep-me.txt").read_text(encoding="utf-8"))
        self.assertFalse((self.output / "p0-summary.json").exists())


if __name__ == "__main__":
    unittest.main()
