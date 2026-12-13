# P4 measurement and offline evidence contract

Protocol `p4_host_v1` describes a single-baseline hotspot measurement. The name identifies the report format, not a fixed machine, source revision or device. The analyzer is [p4_analysis.py](p4_analysis.py); usage and receipt shape are in [P4_README.md](P4_README.md).

P4 adds measurement hooks and a dedicated scenario, with no performance optimization. Results do not establish historical-product before/after improvement, storage-cache-cold behavior, formal P0 completion or CI/device eligibility. Existing functional and build gates remain separate.

## Frozen identity and provenance

Freeze the actual complete source SHA, tree and all changed/untracked diagnostic file hashes (including deletions); app/test/host APK digests, packages, build flags, ABI and certificates; SDK and prelude inventory; preset/schema/model/fixture/configuration identity; device/OS/display configuration; and scenario/analyzer/collector/trace-processor versions and hashes. Freeze before collecting, and preserve the manifest alongside the raw evidence. A Git SHA alone does not identify an uncommitted measurement overlay.

The run receipt supplies `sourceCommit`; each raw sample must match it. No old source SHA, APK digest, data path or profile identity is supplied by the tool. The scenario requires `-e profileId <new-unique-profile-id>`, matching `p4-[A-Za-z0-9][A-Za-z0-9-]{0,95}`: the `p4-` prefix followed by a 1–96 character alphanumeric/hyphen suffix whose first character is alphanumeric. Use exactly the same new ID for `prepare` and every sample. `prepare` refuses both an existing profile directory and an already registered ID; each sample verifies that the current profile matches. Reports preserve the value under `profile`. Do not reconstruct an old profile from historical credential-encrypted data or reuse a historical diagnostic ID. Record the actual fixture and model byte counts/hashes. Preparation happens in a discarded process and is not a repeat.

This P4 layer follows [PR #92](https://github.com/SandyYuR/Zhongzhou-Goose/pull/92) in [stack #96](https://github.com/SandyYuR/Zhongzhou-Goose/stack/96). Historical P3 `1c842c41fd6b18fcc2cb47f4805503547346e40b` and the historical combined baseline `4cae0c084b5a128de856cb71a9e3eabd9ad48dfc` had the same tree. Earlier measurements used additional diagnostic overlays. Keep those source, overlay and APK identities with their results. Freeze new identities before measuring a rebuilt stack.

The offline analyzer verifies raw SHA-256 and source/run/PID/method/trace-mode equality. The view recorder must also report `traceSections` matching the sample mode. A frame enters steady-frame timing only with an explicit zero `FIRST_DRAW_FRAME` flag. Missing or unavailable flags yield unknown frame coverage. It preserves `identity`, trace and restoration declarations for review; it does not read every referenced identity manifest, verify installed APKs, enforce backup safety, run a trace processor or prove physical process restart. Those facts need the collector's retained receipts. A `recorded` result is limited to these supplied-evidence checks.

## Scenarios, process repeats and state

| Scenario method | Observation |
| --- | --- |
| `firstAppearance` | Process-fresh first IME appearance and initial input. |
| `hideShowAndHostReturn` | First input, hide/show reentry, another host application's first input, return and same-process repeats. |
| `continuousInput` | First input followed by repeated input in the same editor/process. |

Collect at least three independent PIDs with `traceMode=no-trace` and one additional independent PID with `traceMode=trace` for each method: 9 no-trace plus 3 trace processes minimum. PID and run ID must be unique across the receipt; reusing a PID cannot increase repeat count. Keep collection restart evidence because numeric uniqueness alone cannot prove process freshness. A fresh PID is not proof of storage/page-cache cold state.

Keep first and warm observations separate within each process. The scenario emits phase names and round `classification`: `first_input`, `repeat_input`, `after_hide_show`, `second_application_first_input` or `returned_first_input`. Reentry is not automatically the same as continuous warm input. Report preparation, schema selection, synchronization, fixed settle intervals and cleanup separately. A fixed settle after binding is diagnostic preparation, with planned/actual times; it does not prove animation completion or transform readiness and is not pure product latency.

No pooling of trace and no-trace samples is permitted. No pooling of first input with repeat input is permitted. Per-process phase results and classifications remain available even when another dimension has incomplete coverage.

## Raw report contract

Each measurement JSON object has `schemaVersion=1`, full lowercase `sourceCommit`, nonempty unique `runId`, positive integer `pid`, one of the three `method` values, `traceMode`, `status`, `restored`, `errors`, `phases`, `rounds`, `touches`, `clockEnvelopes`, `viewTiming` and `frames`. Use finite numeric values in standard JSON; unavailable values are `null` or omitted with a retained coverage/error reason. A complete scenario requires `status=complete`, `restored=true` and `errors=[]`. Raw `restored` covers test-local resources; the receipt's `restoration.status=complete` concerns ordinary environment restoration and must have separate supporting evidence.

- `phases`: each object has `name`, absolute `startNs`/`endNs` from elapsedRealtimeNanos, `status`, independently sampled `processCpuStartMs`/`processCpuEndMs` and their `processCpuMs` difference. Names must identify distinct phase windows. Missing, reversed or inconsistent CPU samples produce `null`, not zero.
- `rounds`: retain the original round identity, `phaseName` and `classification`. Every method requires exactly six ordered rounds numbered 1–6. `firstAppearance` and `continuousInput` require `first_input`, followed by five `repeat_input` rounds. `hideShowAndHostReturn` requires, in order, `first_input`, `after_hide_show`, `repeat_input`, `second_application_first_input`, `returned_first_input`, `repeat_input`. Each `phaseName` must equal `round_N` for its round and refer to exactly one complete, valid phase interval. Missing/duplicate rounds, altered classifications and absent/ambiguous/incomplete phases reject repeat eligibility while preserving observations. This mapping never substitutes for timestamp attribution of a view record.
- `touches`: each object retains `round`/`key`, `planned_down_ns`/`planned_up_ns`, `inject_down_ns`/`inject_up_ns`, `dispatch_down_ns`/`dispatch_up_ns`, `receiver_down_to_up_ns` and `missing_coverage`, plus the original target/receiver/window evidence in the raw report. Each round requires exactly one `n`, one `i` and one `你` touch, and each planned/injected/dispatched DOWN–UP interval must lie within its corresponding `round_N` phase. Unknown round IDs, omitted/duplicate keys and timestamps outside that phase reject repeat eligibility. Planned and actual timestamps remain distinct measurements.
- `clockEnvelopes`: each calibration has `elapsedBeforeNs`, `nanoTimeNs`, `elapsedAfterNs`. Keep at least two consistent observations and the full observed uncertainty envelope; do not invent an exact offset.
- `viewTiming`: protocol `p4_view_timing_v1`, matching `pid`/`runId`, `coverage`, `lostRecords`, `lostPhases`, `unfinishedRecords` and `records`. Each view record has `id`, `name`, `viewId`, `parentId`, elapsed `startNs`/`endNs`, inclusive `wallNs`, `cpuNs`, `startTid`/`endTid` and `status`. Normal status is `returned`; a thrown call is not successful coverage.
- `frames`: matching `pid`/`runId`, `windows`, `coverageErrors`, `firstAppearanceCoverage`, `unobservedStartNs` and `unobservedEndNs`. Each window retains `registered_ns`/`removed_ns`, `listener_removed`/`handler_drained`/`thread_stopped`, `dropped_reports`/`omitted_records`/`callback_failures`, `registration_clock` and `frames`. Each FrameMetrics record includes `intended_vsync_ns`, `total_duration_ns`, `deadline_ns`, `same_window`, `first_draw_frame` and `clock_pair` with `elapsed_before_ns`/`nano_ns`/`elapsed_after_ns`.

The analyzer is deliberately an evidence consumer, not a general schema migration tool. Historical receipts without the required identity or round/touch observations stay incomplete. Do not synthesize missing fields to make them pass; any separately justified adapter must preserve originals and record its own identity.

## Touch timing and receiver coverage

Every injected tap must keep UP at least 20 ms after the actual injection DOWN timestamp. Waiting until planned DOWN + 20 ms is insufficient when injection was delayed. Keep actual injection, window dispatch and gesture-receiver times separately; an adequate injection hold does not prove an adequate receiver interval or correct routing.

The dedicated scenario validates the real active window, token, geometry, cached target and actual receiver, retains failed observations, and reports missing coverage. Planned coordinates, successful injection calls, fixed settle delays and a normal synchronization return do not prove delivery to the intended key. The offline hold check cannot replace those checks. No probe is inserted into normal product input or ordinary frontend regression.

## View and CPU attribution

Candidate delivery, binding, and view callbacks compute diagnostic labels and view identities only while a sampling run is active in a diagnostics build. The callback takes the recorder at entry. If that run ends during metadata collection, the work still executes once and a later run receives no span for it.

Join a view record only to a uniquely containing phase interval by timestamps. Ignore producer phase labels for attribution. An interval crossing boundaries retains its full inclusive wall/CPU values, lists overlaps and remains unassigned; never split or duplicate its CPU across phases. Parent and child inclusive durations are not additive.

Process CPU and per-thread view CPU are independent measurements. Thread CPU requires matching positive thread IDs, a valid returned record and consistent wall interval. Cross-thread, thrown, unfinished, lost or absent data remains an explicit issue; missing values are `null`. A zero is meaningful only when actually observed and validated. Wall minus thread CPU is an unattributed residual, not scheduler wait, lock contention, I/O time or any causal attribution.

View timing starts at ledger begin. Missing constructor/attach records mean unknown coverage, not zero cost or proof that construction did not occur. A visible-active check cannot rule out earlier construction. Startup before ledger begin remains outside observation. Retain observed records even when frame or trace coverage is incomplete.

## Frame coverage and clocks

Use observed clock envelopes to map intended VSYNC from System.nanoTime to elapsedRealtimeNanos. Offsets must be mutually consistent; preserve the outer observed uncertainty envelope. If the envelope straddles a phase boundary, the frame stays unassigned. Assign by intended VSYNC and retain the whole duration even if the frame ends in a later phase, with a boundary-crossing flag.

Only delivered application FrameMetrics are observed. Every current scenario method has a positive interval from requested observation to listener registration: retain `firstAppearanceCoverage=partial_until_listener_registration` and both `unobservedStartNs`/`unobservedEndNs`. If that gap is the only issue, `frames.coverage=partial`; complete timing/input repeats remain eligible and `frameEligible=false`. Do not remove the gap or substitute a gap-free synthetic sample to claim complete frame observation. Missing/invalid gap bounds, missing windows, unknown clocks, callback failures, dropped/omitted reports and unproved listener removal/handler drain/thread shutdown remain `incomplete` in the frame dimension. Exclude first-draw frames from comparable steady-frame buckets; first-draw-only observations cannot claim comparable frame coverage. Keep exact `DEADLINE` values in separate buckets. `TOTAL_DURATION > DEADLINE` is an observed app deadline miss, not a compositor dropped/presented-frame count. FrameMetrics has no public CPU-duration metric. Missing frame coverage is never zero CPU or zero jank.

## Trace evidence

Trace collection should retain scheduler switch/waking events, view/gfx atrace, app `p4.*` sections and process metadata. Preserve configuration, readiness acknowledgment, stop/exit evidence, binary digest, processor version, exact SQL/results and errors. Requested or captured does not imply processed coverage. `trace.processorCoverage=recorded` requires external verification of matching-process scheduler rows and app slices and zero relevant queried trace error/data-loss counters; otherwise retain a blocked/incomplete result.

Whole-trace scheduler or thread-state sums are not phase CPU and do not explain a view residual without matching timestamp/thread evidence and gap checks. Tracing itself adds overhead. Analyze the trace PID independently from no-trace repeats.

## Statistics, failures and retention

Report observed nearest-rank descriptive values: p95 only with at least 20 observations; p99 only with at least 100. Those counts do not establish population-tail guarantees. Three process repeats do not justify a population p99. Keep per-process results and first/warm/reentry phases separate; do not add stage quantiles into an end-to-end quantile.

Keep every attempt in the receipt, including failed, interrupted, partial and unfavorable runs, with its raw path/hash if available, original status, stdout/stderr, logcat and trace/restore errors. Invalid or absent artifacts stay listed with reasons. The analyzer emits one result per receipt entry. `eligibleRepeat` counts successful, identity-checked samples with complete view/input evidence and, for trace samples, the required external trace-coverage declaration. This timing/input qualification is independent of frame coverage; partial or missing frames never become zero measurements. `frameEligible` additionally requires `frames.coverage=recorded`. Per-group `frameEligibleCount`, `frameCoverage` and `frameCoveragePerProcess` retain the frame dimension for every attempt in that method and trace mode; run-level `frameCoverage` aggregates all attempts. Any incomplete frame attempt keeps that aggregate incomplete, otherwise any registration gap keeps it partial. Valid view metrics and observed frame buckets remain present even when full frame coverage is unavailable.

Run-level `coverage=recorded` and exit 0 mean all timing/input repeat quotas, identity/status checks, trace declarations and ordinary-restoration declaration pass. They do not promise complete frame coverage: a normal positive registration gap yields `frameCoverage=partial` alongside exit 0. `coverage=incomplete` and exit 1 retain the analysis and its reasons for failed or insufficient repeats, identity/input/timing problems, unverified trace coverage or unproven restoration. Exit 2 is a command-line or input/output failure, including an existing output path; it is not a successful evidence report.

Preserve ordinary APK/data/settings/profile/clipboard state under the collector's authorization and backup policy. Verify restoration separately; a local listener cleanup is not ordinary-device restoration. Do not infer file absence from a denied listing or use this analysis command to authorize reset/install/cleanup. The analyzer only reads evidence and creates a new report, refusing to overwrite an existing output.
