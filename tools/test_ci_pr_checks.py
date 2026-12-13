from pathlib import Path
import subprocess
import tempfile
import unittest

from ci_pr_checks import ALL, APP, ENGINE, pull_request_checks, select_checks


class PrChecksTest(unittest.TestCase):
    def test_documentation_paths(self):
        self.assertEqual(select_checks(["README.md", "DESIGN.md", ".gitignore", "docs/manual.md"]), set())

    def test_job_selection_matches_the_consumers(self):
        cases = [
            ("app/src/test/resources/wanxiang/catalog.txt", {"jvm"}),
            ("app/src/androidTest/java/FrontendTest.kt", {"debug", "frontend_device"}),
            ("app/src/main/assets/assistants/rime/SKILL.md", APP),
            ("codegen/src/main/kotlin/Processor.kt", APP),
            ("direct-rime/src/main/java/Runtime.kt", ENGINE),
            ("direct-rime/src/test/java/SnapshotTest.kt", {"prototype"}),
            ("direct-rime/src/androidTest/java/SmokeTest.kt", {"engine_device"}),
            ("tools/test-rime-sdk-smoke.sh", {"engine_device"}),
            ("tools/test-direct-rime-frontend.sh", {"frontend_device"}),
            ("tools/input-perf/LevelDbOpenProbe.cpp", {"prototype"}),
            ("tools/input-perf/test-leveldb-open.py", {"prototype"}),
            ("tools/input-perf/CadenceCandidateTapTest.kt", {"debug"}),
            ("tools/input-perf/test_run_cadence.py", set()),
            ("tools/verify-direct-rime-apk.py", {"debug", "frontend_device"}),
        ]
        for path, android in cases:
            with self.subTest(path=path):
                self.assertEqual(select_checks([path]), android | {"tools"})

    def test_shared_and_unknown_inputs_require_all_checks(self):
        for path in ("direct-rime/src/main/cpp/engine.cpp", "direct-rime/src/engine/java/Snapshot.kt",
                     "direct-rime/src/main/assets/smoke/default.yaml", "native/rime-prelude",
                     "native/evo-release.lock.json", "tools/prepare-evo-sdk.py", "gradlew.bat",
                     "build-logic/convention/src/main/kotlin/Versions.kt", "tools/ci_pr_checks.py",
                     ".github/actions/jvm-checks/action.yml", "a-new-module/file.kt"):
            with self.subTest(path=path):
                self.assertEqual(select_checks([path]), ALL)

    def test_mixed_paths_take_the_union(self):
        self.assertEqual(select_checks(["README.md", "app/src/test/Foo.kt", "tools/input-perf/Probe.kt"]),
                         {"tools", "jvm", "debug"})

    def test_merge_diff_uses_both_sides_of_renames_and_ignores_base_only_changes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def git(*args):
                return subprocess.check_output(["git", "-c", "user.name=CI", "-c", "user.email=ci@example.invalid",
                                                "-c", "commit.gpgSign=false", *args], cwd=root).decode().strip()

            git("init", "-q", "-b", "base")
            old = root / "app/src/test/有 空格.kt"
            old.parent.mkdir(parents=True)
            old.write_text("fixture\n", encoding="utf-8")
            git("add", "--", "app/src/test/有 空格.kt")
            git("commit", "-qm", "initial")
            git("switch", "-qc", "topic")
            new = root / "tools/input-perf/fixture.py"
            new.parent.mkdir(parents=True)
            git("mv", "--", old.relative_to(root).as_posix(), new.relative_to(root).as_posix())
            git("commit", "-qm", "rename")
            git("switch", "-q", "base")
            (root / "base-only-input").write_text("shared build input", encoding="utf-8")
            git("add", "--", "base-only-input")
            git("commit", "-qm", "base advances")
            base = git("rev-parse", "HEAD")
            git("merge", "-q", "--no-ff", "-m", "test merge", "topic")
            self.assertEqual(pull_request_checks(base, root), {"tools", "jvm"})
            self.assertEqual(pull_request_checks(git("rev-parse", "topic"), root), ALL)
