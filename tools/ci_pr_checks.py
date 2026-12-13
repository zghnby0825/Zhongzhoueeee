"""Select checks for the changes actually entering a PR's target branch."""

import os
from pathlib import Path
import subprocess


APP = {"jvm", "debug", "frontend_device"}
ENGINE = {"prototype", "engine_device"}
ALL = APP | ENGINE | {"tools"}


def android_checks(path):
    if path.startswith(("app/src/test/", "build-logic/convention/src/test/")):
        return {"jvm"}
    if path.startswith("app/src/androidTest/"):
        return {"debug", "frontend_device"}
    if path.startswith(("app/src/", "lib/common/", "codegen/")):
        return APP
    if path.startswith("direct-rime/src/test/"):
        return {"prototype"}
    if path.startswith("direct-rime/src/androidTest/") or path == "tools/test-rime-sdk-smoke.sh":
        return {"engine_device"}
    if path.startswith(("direct-rime/src/main/java/", "direct-rime/src/main/res/")):
        return ENGINE
    if path == "tools/test-direct-rime-frontend.sh":
        return {"frontend_device"}
    if path in {"tools/verify-direct-rime-apk.py", "tools/audit-direct-rime-link.py"}:
        return {"debug", "frontend_device"}
    if path in {"tools/input-perf/test-leveldb-open.py", "tools/input-perf/LevelDbOpenProbe.cpp"}:
        return {"prototype"}
    if path.startswith("tools/input-perf/"):
        if path.endswith(".kt"):
            return {"debug"}
        if path.endswith((".py", ".sh", ".lua", ".json", ".gradle")):
            return set()
    # JNI, shared assets, SDK locks/builders, Gradle, CI and new paths get every check.
    return ALL


def select_checks(paths):
    checks = set()
    for path in paths:
        if path.startswith("docs/") or path == ".gitignore" or ("/" not in path and path.endswith(".md")):
            continue
        checks.add("tools")
        checks.update(android_checks(path))
    return checks


def pull_request_checks(base, repo="."):
    # actions/checkout checks out GitHub's test merge commit. Its first parent is
    # the base tested by this run, including for fork and stacked PRs.
    try:
        parent = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD^1"], cwd=repo).decode().strip()
        if parent == base:
            names = subprocess.check_output(
                ["git", "diff", "--no-renames", "--name-only", "-z", base, "HEAD", "--"], cwd=repo
            )
            return select_checks(os.fsdecode(name) for name in names.split(b"\0") if name)
    except subprocess.CalledProcessError:
        pass
    print("Could not verify the PR base and merge diff. Running all checks.")
    return ALL


def main():
    if os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch":
        checks = {"tools", "jvm", "debug"}  # Direct Rime CI has its own manual scope.
    else:
        checks = pull_request_checks(os.environ["PR_BASE_SHA"])
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        for name in sorted(ALL):
            print(f"{name}={'true' if name in checks else 'false'}", file=output)
    print("Selected checks:", ", ".join(sorted(checks)) or "documentation only")


if __name__ == "__main__":
    main()
