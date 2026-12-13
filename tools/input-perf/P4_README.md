# P4 InputView hotspot analysis

P4 measures InputView construction, attach, event, layout and draw hotspots on one frozen diagnostic baseline. It introduces no performance optimization and makes no before/after improvement claim. The offline analyzer uses only the Python standard library; it does not build, install, collect, restore, connect to a device, or invoke a trace processor.

- [p4_analysis.py](p4_analysis.py): receipt validation and offline analysis.
- [test_p4_analysis.py](test_p4_analysis.py): synthetic regression fixtures; no real device data or local runner dependency.
- [P4_PROTOCOL.md](P4_PROTOCOL.md): collection, identity, timing and coverage contract.
- [P4InputViewScenarioTest.kt](P4InputViewScenarioTest.kt): optional measurement-only AndroidTest source, staged by the caller into a separately frozen diagnostic build. It is not part of ordinary frontend regression.

## Run offline

Use Python 3.9 or newer. From the repository root, with an already collected evidence directory:

~~~sh
python3 -B tools/input-perf/p4_analysis.py evidence/p4/run.json --out evidence/p4/analysis-review.json
python3 -B -W error -m unittest discover -s tools/input-perf -p 'test_p4_analysis.py' -v
python3 -B -m unittest discover -s tools/input-perf -p 'test_*.py' -v
~~~

On Windows, use the same relative paths with your configured Python executable (commonly `python`). No private host script or fixed drive, device serial, profile name, repository path, source SHA or fixture is required by the analyzer.

The positional argument is a UTF-8 run receipt. `--out` is required and must name a new file in an existing directory. An existing file is never overwritten. Exit 0 writes `coverage=recorded`: identity, successful timing/input repeats, separate trace declarations and restoration checks passed. Frame coverage is an independent result, so exit 0 can coexist with `frameCoverage=partial` or `incomplete`; it does not assert complete frame observation. Exit 1 writes `coverage=incomplete` with retained failure reasons. Exit 2 denotes input/output or command-line failure, including refusal to overwrite. None of these proves device correctness, complete source provenance, or a performance improvement.

## Evidence input

Use one receipt per frozen source/build/configuration identity. The following is a shape example; placeholders must be replaced with identities obtained from the actual collection. An empty sample array intentionally cannot pass coverage:

~~~json
{
  "protocol": "p4_host_v1",
  "sourceCommit": "<full 40-character lowercase source SHA>",
  "identity": {
    "sourceManifest": {"path": "identity/source.json", "sha256": "<SHA-256>"},
    "apkManifest": {"path": "identity/apks.json", "sha256": "<SHA-256>"},
    "sdkManifest": {"path": "identity/sdk.json", "sha256": "<SHA-256>"},
    "configurationManifest": {"path": "identity/configuration.json", "sha256": "<SHA-256>"},
    "toolManifest": {"path": "identity/tools.json", "sha256": "<SHA-256>"}
  },
  "samples": [],
  "restoration": {"status": "complete", "evidence": "restoration.json"}
}
~~~

Each `samples` entry carries `status`, `runId`, positive integer `pid`, `method`, `traceMode`, `raw`, and `rawSha256`. `raw` is a relative forward-slash path beneath the receipt directory; absolute paths, parent traversal and escaping links are rejected. SHA-256 binds the exact raw file bytes, including failed samples. The raw report must match the sample's run ID/PID/method/trace mode and the receipt's full `sourceCommit`. It must contain the scenario's phase, round, touch, view-timing and frame records described in [the protocol](P4_PROTOCOL.md#raw-report-contract).

A trace entry also carries `trace.processorCoverage` and retained trace artifacts, queries, results and errors. Only the value `recorded` qualifies, after external verification of matching-process scheduler and app-slice coverage and zero queried data-loss/error counters. Merely capturing a trace is insufficient. The analyzer preserves this declaration; it does not run SQL or independently authenticate its evidence.

`identity` is preserved verbatim for the reviewer. The analyzer checks the raw hashes and source-commit equality, not the contents of the referenced source/APK/SDK/configuration/tool manifests or restoration evidence. The collector must verify those separately. In particular, the same Git HEAD with different uncommitted diagnostic files is a different measured build: freeze the entire overlay and APK digests, and never combine such samples in one receipt.

## Portable collection handoff

1. Freeze the actual full source commit, source tree and complete diagnostic overlay, app/test/host APK digests and signer identities, SDK/prelude, model/preset/fixture/configuration, device and tool identities. Record which instrumentation is enabled, including any structural observer.
2. Using separately authorized collection tooling, choose a new profile ID matching `p4-[A-Za-z0-9][A-Za-z0-9-]{0,95}` and pass the required instrumentation argument `-e profileId <new-unique-profile-id>` to `prepare` and every sample, with exactly the same value throughout that run. Preparation uses a discarded process, refuses an existing profile directory or registered ID, and samples verify the current profile. Raw reports retain the value as `profile`. Never recreate or select a historical diagnostic profile to reuse old evidence. Protect ordinary APK/data/settings/clipboard and record verified restoration. Device selection, signing and backup policies belong to that collection environment; this analyzer provides no reset or recovery implementation.
3. Collect `firstAppearance`, `hideShowAndHostReturn` and `continuousInput`: at least three independent PIDs without trace and one additional independent PID with trace for each scenario (at least 12 measurement processes). Keep first input, same-process repeats, hide/show, second-application first input and returned first input distinct. Keep the original failed/unfavorable attempts and their artifacts.
4. Transfer the evidence tree without changing raw bytes, prepare the receipt using paths relative to its directory, then run offline analysis into a new output file. Keep the input evidence and analysis together.

## Interpret the result

`groups` keeps the three methods and two trace modes separate, with eligible independent PIDs and phase metrics per process. `samples` retains every receipt entry; failed, unreadable, tampered or timing/input-incomplete entries have `receiptIssues` and do not qualify as `eligibleRepeat`. Frame issues stay in `frames.issues` and do not erase a successful timing/input repeat. Each sample has an independent `frameEligible` flag; each group reports `frameEligibleCount`, `frameCoverage` and `frameCoveragePerProcess`, while the run reports `frameCoverage` across every attempt. A positive listener-registration gap remains `partial`, keeps its bounds and observed buckets, and makes `frameEligible=false`. Missing or invalid frame evidence remains `incomplete`, never zero. No metric averages all first/warm rounds or trace modes together.

`inputs` retains the scenario's six numbered rounds and planned/injected/window-dispatched touch times. Each method must supply the exact classification sequence in [the protocol](P4_PROTOCOL.md#raw-report-contract), one unique complete `round_N` phase per round, and the three distinct `n`, `i`, `你` touches inside that phase. Missing/relabelled reentry rounds or invented phase names cannot qualify a repeat. The 20 ms minimum uses actual injection DOWN/UP, not the planned schedule. Receiver observations remain separate, and the scenario must validate the actual target, window, token and receiver. The analyzer does not replace those Android assertions.

Process CPU, per-thread view CPU and wall time remain separate. Missing/inconsistent CPU is `null`, never zero; nested inclusive durations are not additive. Wall minus thread CPU is an unattributed residual. Frame deadline buckets describe delivered application FrameMetrics, not compositor presentation. Registration gaps, dropped/omitted records, uncertain clocks, unavailable scheduler data and first-draw exclusions remain visible. See [P4_PROTOCOL.md](P4_PROTOCOL.md) for the exact limits.

This P4 layer follows [PR #92](https://github.com/SandyYuR/Zhongzhou-Goose/pull/92) in [stack #96](https://github.com/SandyYuR/Zhongzhou-Goose/stack/96). Historical P3 `1c842c41fd6b18fcc2cb47f4805503547346e40b` and the historical combined baseline `4cae0c084b5a128de856cb71a9e3eabd9ad48dfc` had the same tree. Earlier measurements used additional diagnostic overlays. Keep those source, overlay and APK identities with their results. Freeze new identities before measuring a rebuilt stack.
