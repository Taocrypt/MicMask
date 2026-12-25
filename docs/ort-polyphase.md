# Experimental ORT synthesis algorithm

The AI advanced page offers **Original** (default) and **Optimized (experimental)**.
The saved request applies on the next explicit voice-changing start. It does not
change the current backend, tier, voice, loudness, buffering, or running candidate.
Reset writes Original. Missing, mistyped and unknown preference values are Original.
The requested value is not evidence that an alternative was selected: the live
status and `RVC_POLYPHASE` diagnostics report the actual result and fallback reason.
MeanVC2 does not expose this RVC control.

## Support boundary

The App policy requires manually selected full CPU ORT and the standard
phone100 / pitch100 / pitchf100 stream interface, with no phase-lock, compatibility,
or split decoder. Qualcomm and other non-MediaTek platforms are restricted to L55 / 500 ms. MediaTek platforms
may also try a matched L35 graph with a 250 or 300 ms commit; graph output remains
35 frames / 16800 samples in either case. This is eligibility to attempt local
qualification, not MTK hardware qualification. AUTO, NEON, QNN and split synthesis
remain excluded. The Algorithm core recognizes two precise structural
families: 40 kHz with the existing 6:5 FIR, and native 48 kHz. Both have to pass
the same local runtime and benefit checks. A model name, file size or past result
does not choose the rewrite. The diagnostic handle supplies frames/outputSamples; strict runtime shape is
[1,1,16800] for L35 or [1,1,26400] for L55, before any crop or flatten.
The diagnostic bridge additionally requires the supported three-producer random
structure (one default Uniform and two default NormalLike producers with matched
consumer slots). Unknown/seeded/non-default random contracts are refused even if
the convolution family otherwise matches; no tensor name is used as a voice recipe.

The shared `PolyphaseCommon` implementation is GPL-3.0-only, derived from MicMask
RvcPolyphase at e408f5f17d75bd4ce5413685c78936cb6fe19671 and Algorithm's normative
polyphase.py at 25c19f927feef560561f2be1b0cd59b8c7cab7d2. Existing LICENSE,
NOTICE.md and mobile-rvc/RVC notices remain applicable. No Python, Gson, checker
subprocess, model, audio, private port or research bundle is an App dependency.

## Qualification is separate from rewriting

The ordinary metadata route explicitly calls `prepareRandomDiagnosticLimitedV2`,
whose handle reports `limited_structure / ort-poly-limited-v2-unused-imports`.
Only its exact metadata-stage `MISSING_METADATA` result selects the separate
`prepare40kGeometryRandomDiagnosticLimitedV2` route, version
`ort-poly-limited-v2-40k-geometry-declarations-v1`. Existing malformed, incomplete
or conflicting micmask records do not fall through. Geometry uses the fixed IO,
unique crop, complete FIR/up/weight/Random guards and native declarations without
writing metadata. Its contract kind is `graph_geometry_declarations`; both routes
retain declared-shape assumptions pending actual runtime checks.

These are bounded protobuf/topology contracts, **not** the official ONNX checker
or complete schema/type/kernel proof. `activation_allowed=false` remains a
reference-stage field. The App has a separate session-local runtime verdict;
it never changes that field or supplies a no-op GraphValidator. Each diagnostic
helper internally performs its limited rewrite once. V1 remains strict. V2 permits
bounded, unique, unused extra opset declarations only after checking the complete
model/graph; original imports are retained. Actual custom nodes, functions,
training sections and nested graph attributes remain unsupported. Metadata, when
present, and all existing family/geometry/storage guards still apply. Consumer
correspondence compares complete nodes and input slots, not a sample-derived
consumer-count whitelist. Omitted or exact typed default Random attributes are
supported; seeds, unknown attributes and nondefaults are refused.

1. Read a bounded source snapshot, bind its canonical path, size, modification time
   and SHA-256. Match the structure before choosing ON options. Materialize the exact
   unmodified source and formal candidate as separate ONNX files in an engine-owned
   temporary directory, then load those files directly. These are not old .ort
   caches; source imports/Random/metadata remain unchanged. An unavailable snapshot,
   unsupported structure or failed experimental file load leaves the main original
   loader unchanged. Keep the actual source session intact.
2. On diagnostic copies only, capture **all three actual Random producer arrays**
   and their runtime FLOAT shapes. Replay source and candidate with the same arrays.
   Complete audio must match FLOAT `[1,1,frames*480]`, full length and finite **before**
   flattening. Source replay must match captured source audio, and candidate replay
   must match source replay, at every Float raw bit (including signed zero).
   Equal seeds are not a substitute. A mismatch rejects qualification with its first
   differing index; tolerances are not relaxed. Arrays are never cached or logged.
3. Load the formal unseeded candidate, whose original Random nodes and attributes
   remain intact. Check two formal outputs for complete shape/length/finiteness.
   Diagnostic equality does not prove every unseeded production call is identical.
4. Use the production input/output routine and the same ORT options, worker threads,
   affinities and format for both formal graphs. Run two warmup pairs, then nine
   measured pairs with alternating order. Preserve all measured timings. The frozen
   App rule requires median at least 3% lower and maximum no higher. This is a new
   conservative App gate, not a retrospective claim about historical benchmarks.
   No benefit means Original. Warmup and measurement add startup cost.

Formal production calls check the entire output tensor again before delivery. A
failed alternative is retired and the original is tried once for that undelivered
block. No extra push occurs here. Random-state continuity after exceptional
recomputation is **not** guaranteed seamless. Original exceptions propagate normally.

## Ownership, compatibility and cost

Cold preparation and native use run on the existing synthesis owner. A hot voice
uses an independent alternative owner on the existing hot-switch caller, with
its own immutable source/options and session directory. The old voice continues
while qualification runs; this competes for CPU and increases concurrent model
memory, which remains an unmeasured Android cost. No new preparation worker is
created. Feature admission waits for the existing synthesis queue boundary; the
new feature/source/alternative ownership transfers there, after old native runs
have drained. Old qualification is never inherited across voices.

A queued ON install has bounded waiting: timeout abandons only an install that
has not started, returns not-installed, and forbids a late installation. Once the
short installation boundary has started, it is drained naturally. Both queue
rejection and installation exceptions release the feature waiter. Ownership is
marked transferred before cleanup/notification callbacks, so a callback failure
cannot close the newly installed source. Failed native closes leave their own
directory permanently detached, never reused or deleted by a later null/new close.
Stop invalidates the epoch immediately; a stale hot preparation disposes only its
own alternative/source after native work returns. Every Options object outlives
its session and is closed after it. Pure OFF retains main's existing hot path.

There is **no persistent runtime-qualification or .ort candidate cache**. Engine-owned
source/candidate ONNX snapshots have exact content checks and unique session
directories. After native work drains and both source/candidate owners close
successfully, only that engine's snapshot files are removed. A failed close retains
them for diagnosis rather than unlinking a possibly active file. Original .ortcache
files are never reused, overwritten or cleaned by the experiment. This restores
file-based formal loading, not .ort reuse or a proven low-memory path.
Old official/converted/cache verdicts are not inherited. Source/runtime/options/
format/frame/family/validation identities are checked anew on each enabled start.
Source stats are checked at preparation/control boundaries. A live lease only
checks in-memory epoch, source session, thread/options context, backend, frame size
and phase-lock, before and after the native call; no per-block path/stat I/O is
introduced. Source and candidate use the same immutable options snapshot captured
with the exact original file session (threads, idle-spin setting and ORT worker affinity).

The wire appends a magic/version/request tail; existing transaction numbers and
native ABI are unchanged. The client requires the current Binder's matching build
and explicit `ort-poly-wire1` suffix before sending ON. Capability is cached from
that endpoint's connection handshake; START uses the same captured endpoint as
the actual transaction, without a second global-Binder lookup. Non-start tune,
benchmark and calibration transactions cannot enable it and add no capability
roundtrip. Missing/unknown tails and an entire missing START tune are OFF, even
after an earlier ON request. Live tune updates do not change the current session;
the explicit start snapshots its own request. Calibration remains an original-graph
measurement.
The optional-tail decoder delivers its result directly into that START invocation's
local callback; there is no shared pending Boolean between decoding and snapshot.
Interleaved TUNE/BENCH/CALIBRATE or another START cannot overwrite that Parcel's
decoded value. The existing reload return value is unchanged. A deterministic
interleaved-decode regression and the missing-tune/endpoint controls passed, followed
by an incremental App Kotlin compile (32 seconds); no model qualification was rerun.

Original plus candidate sessions and temporary diagnostic graphs/arrays can have
substantial memory and load-time costs. Diagnostic sessions are opened sequentially
and closed as soon as their arrays have been checked. Allocation/load/validation
failure keeps Original. No claim is made about long-session ARM benefit, battery,
thermal behavior, seamless random fallback, physical injection or all models.
Model-free control tests, desktop ORT qualification and Android compilation are
separate evidence levels; none is a phone or listening result.

## Bounded integration evidence and remaining limits

Baseline: official main `20f21685c2291a8a27e0b8cd098360c3b3694a9a`
(3.0.0 / code211). Historical `runtime-v2` two-arm host measurements used the
accepted **68,251-byte** shared source and desktop ORT **1.19.2**. Its static
receipt was `SUPPORTED-RESULTS.md` under Algorithm's
`docs/evidence/ort-random-diagnostic-20261225/`. The later **68,653-byte** source
added L35/header interfaces, with `PR38-L35-RESULTS.md`: native48 L35 static
controls passed, not new 40k35 runtime/device qualification. The current imported
source is Algorithm's accepted **71,701-byte** working file, with
`GEOMETRY-LIMITED-RESULTS.md`. It adds the separate metadata-absent geometry
contract and removes the research receipt callback. This current stage had
**zero ORT runs at its static handoff**; old host results do not qualify the new geometry, options,
loading or call-site paths. The old review ZIP and repository HEAD do not identify
these later uncommitted authority files. The source was imported unchanged,
not independently reimplemented. The later bounded Android execution of the frozen
phone source through this route is recorded separately below.

Two explicitly authorized existing L55 originals were tested once each using the
actual App policy/graph/source/owner/session classes, desktop ORT **1.19.2**, Java25,
ALL_OPT, intra2/inter1. Android uses ORT **1.29.0** and must qualify again on the
actual device/options: host acceptance is never persisted or transferred to it.
Each case captured three actual FLOAT Random arrays on two input sets, reproduced
source audio with those arrays, then matched candidate audio by every raw Float bit.
Both formal unseeded candidate calls also passed full FLOAT[1,1,26400]/length/finite
checks. These are numeric controls, not listening observations or all-input proofs.

| Anonymous family | Source median / max ms | Candidate median / max ms | Frozen local verdict |
| --- | --- | --- | --- |
| 40k + 6:5 FIR | 249.3576 / 311.5929 | 238.5495 / 282.8225 | qualified; one normal candidate call passed |
| Native48 | 310.0208 / 330.6031 | 279.5230 / 338.2264 | rejected: slowest candidate call regressed |

The fixed policy requires at least 3% median improvement **and** no worse maximum.
The rejected result was not retried or replaced. Every two-pair warmup and nine
alternating measured-pair duration remains in local evidence, including slow samples.
These small host timing observations have JIT/order/RNG/system-noise limitations;
they do not establish ARM benefit, long-run stability, energy or user experience.

Each model used one source session and four sequentially opened diagnostic/formal
sessions. All four alternative-session close attempts completed without a reported
close exception; source/options were scoped with `use`. Diagnostic sessions did not
coexist. Java heap pool peak-usage sums were 947,563,592 and 1,381,807,872 bytes;
these sums are **not** simultaneous process/native memory peaks or incremental cost.
No process/native peak measurement was collected. Startup is expensive and requires
temporary duplicate graphs/arrays plus original/candidate sessions; memory failure
keeps the source graph.

The native48 rejected qualification originally had **zero** post-qualification
calls; the source was still scoped until the qualification result was recorded,
then closed by `use`. The pre-qualification exception callback control did not
execute a native source call. A separately authorized follow-up opened one fresh
source session and performed exactly one actual original fallback call through
the production runtime adapter (strict shape/fullfinite passed), with no rewrite,
candidate, warmup, qualification or benchmark. This proves that fallback route on
a fresh source; it does not retroactively prove a call on the earlier closed one.

Following independent review, the App's on-device gate times its actual original
`runOrt` callback against the strict candidate callback. The host table above used
the earlier standalone runner's strict read/scan for both arms. It remains that
recorded host result, **not** evidence of the revised App callback's net benefit.
No qualification or benchmark was rerun to replace those numbers. On each device,
the revised gate must pass anew. The gate still does not measure full feature,
mixing, Binder, capture/playback or startup/memory cost as synthesis savings.

Known-ineligible backends/tiers retain the original file loader. If experimental
source preparation or loading fails (including external-data or allocation failure),
the original file loader is tried once. Only failure of that original loader can
reach the existing corruption/isolation handling. Cause-chain cancellation is
propagated instead, never retried as a source native run or classified as corruption.
Candidate errors retire only that candidate; an original fallback failure propagates
after one attempt. Late native returns are discarded after the epoch check, and
cancellation is not converted into an extra silence/normal-output delivery.

Directed model-free tests cover unknown preference/wire/output contracts, rejection
of a slower tail, exact source snapshot invalidation, stale publication, changed
source/context, cancellation during a borrowed native resource and close-once
ownership, wrapped/interrupted cancellation without recomputation, byte-load failure
returning to the original loader, and original-error propagation after one attempt.
The host additionally checked that an original-path exception propagates
after exactly one fallback invocation. Forced native faults, actual Android
Binder/UI service roundtrips and listening remain untested. The Android stages below
retain the observed fixture OOM and corrected-environment timing/memory separately.

Preserved first failures: the initial offline Gradle cache lacked AGP; the existing
project toolchain cache built successfully. The first host source was refused
before creating any ORT session because its Random contract exposed missing helper
coverage. Subsequent Algorithm static review also identified undeclared export
metadata on that original. That ordinary metadata-route `MISSING_METADATA` remains
a historical negative, not a corrupt model or failed numeric run. The later explicit
geometry route is a separate contract. No metadata was invented or gate relaxed;
the controller froze a separate already-registered, metadata-qualified positive
before any runtime execution. Earlier attrs/consumer/opset refusals and static
driver failures remain in the Algorithm evidence. No weights, captured random arrays,
model identifiers, audio or full machine logs are included in this change.

Final integration checks: App `compileDebugKotlin` passed after the review fixes.
Nine new/affected directed test methods passed (five failure-routing, one late
native-return ownership, two START/raw-bit policy, one source invalidation).
Earlier unchanged policy/ownership controls were retained rather than rerunning
the old math/model matrices. Translation validation reported zero missing keys
and zero placeholder mismatches; 138 unused entries predate this feature.
`git diff --check` passed. No APK installation, ADB, physical injection, device
resource measurement, release, upload or PR creation was performed by this writer.


## Author-review follow-up (implementation and local controls)

The local feature branch merged official main 19774ec3 at 9d484bc8. Main's #39
OrtLoad addSuppressed fix is already upstream and is not counted again here.

- Pure OFF preserves main's model loader and synthesis exception behavior; it does
  not schedule experiment-specific load/stop/backend barriers. An engine that has
  used ON drains and disposes that state on transition; OFF reloads main options
  rather than reusing an ON-policy resident source. Cancellation is specially
  propagated only in the requested experimental path.
- Matched Qualcomm L55 ON uses `loop2-noskip-1`: graph optimization loop level 2
  and SkipLayerNormFusion disabled, for source, formal candidate and diagnostics.
  Other supported paths keep `main-all-opt`. Immutable thread/affinity/idle-spin/
  policy context is retained. The change is intentional ON/OFF optimizer behavior,
  not a polyphase formula change. New contexts requalify; earlier host numbers do
  not prove this policy's performance or audible result.
- Every 16 actual successful candidate calls, an upper-median cost above 1.20x
  the initial source median retires the alternative for subsequent calls. The
  alarm-triggering valid block is returned once. This is the optimization edition's
  bounded watch, not a simultaneous sustained source baseline or thermal proof.
- Known wire-tail prefix at the current cursor accepts a bounded extension
  (12..256 bytes); unknown magic/version/value is OFF. It never scans arbitrary
  Parcel data for a magic value. START keeps its own decoded request.
- Direct formal ONNX file loading reduces dependence on Java model-array session
  loading, but rewriting/capture/replay still allocate substantial duplicate graphs
  and arrays. The 192 MiB source cap is only one input bound, not a process limit.
  Heap admission, native memory and shell OOM headroom are not proven by a compile.
  No old .ort qualification is inherited and no reduction percentage is claimed.
- The accepted Algorithm source is the 71701-byte `PolyphaseCommon.kt` from its
  uncommitted authoritative worktree, with `GEOMETRY-LIMITED-RESULTS.md` receipt.
  The App first calls the existing explicit V2 route. Only its exact
  `MISSING_METADATA` at the metadata stage selects
  `prepare40kGeometryRandomDiagnosticLimitedV2`; malformed/incomplete/conflicting
  existing records never fall through. The separate version is
  `ort-poly-limited-v2-40k-geometry-declarations-v1`. Fixed inputs, unique crop,
  complete 40k FIR/up/weight/Random guards and native declarations determine this
  narrow family. `source_contract_kind=graph_geometry_declarations` and
  `shape_evidence=declarations_pending_runtime` are limited assumptions, not a
  complete inferred-shape/schema theorem. No metadata is written; no source
  provenance callback/registry or filename/hash whitelist exists in the App.
  Normal V2 metadata behavior and all numeric, formal-output and benefit gates
  remain mandatory. Algorithm static success is not new runtime qualification.

### Call sites

| Path | Current behavior |
| --- | --- |
| Explicit live START/restart | Snapshots request; matching full ORT source qualifies anew |
| Live tuning | Saved/requested changes apply on next explicit start, not mid-block |
| Voice switch with ON | Independent background source/alternative qualification; drained owner-boundary installation or explicit not-installed fallback |
| Backend/tier/phase context change | Lease becomes invalid; original path until valid requalification |
| Live capture preview | Observes existing live chain, not a separate candidate |
| Pre-made voice preview | File playback, not model synthesis; control does not alter it |
| Computer-linked voice engine | Snapshots the same saved request before load; same full-ORT runtime gates |
| File/offline conversion | Snapshots request before load; request is in conversion cache signature; pacing does not invalidate graph qualification; original output/tail logic retained |
| MeanVC2 | Different engine; no candidate qualification inherited |
| Calibration/full tuner | Original graph; not used as the new finite measurement fixture |

### Internal measurement fixture

`app/src/debug/.../PolyphaseReviewMain.kt` is debug-only, has no manifest component
or added Binder opcode, and accepts only `01-off`, `02-on`, `03-on`, `04-off`.
It requires UID2000, uses the package classloader/native setup like ShellMain,
fixed `/data/local/tmp/micmask-polyphase-review/models/{source,hubert_dyn8,rmvpe_q8}.onnx`
and the complete existing CC0 `dim48.pcm` (1152000 bytes / 576000 samples).
One arm uses full production LiveRvc load/qualification and replaySpeech once,
ORT / L55 / 500 ms / feature3-synthesis4 / SYSTEM, no parameter scan or selection
cache write. Output-directory existence refuses a repeated arm. Model and input
bytes are provisioned only after a formal slot; none is added to the APK or PR.
Logs keep PID/UID/start stat, load/qualification/first-push/replay/release boundaries,
actual candidate/source call route/time, slow qualification values and output tail
accounting. This is digital engine under shell UID, not UI/Binder/physical injection.
Normal UI capability/START still needs a separate representative authorized check.

The device execution plan was one predetermined OFF/ON/ON/OFF sequence of fresh
processes, one full public stream per arm, no success-seeking retries. An ON refusal
is retained as a refusal, not an active candidate result. The separate Test operator
collected worker VmHWM and low-frequency meminfo samples as detailed below, with
interval and observer cost stated. Those samples are not instantaneous PSS peaks
or isolated DSP energy. Only SM8350 hardware was exercised; no MTK hardware was
scheduled or verified. This writer did not operate or book the device.

New local checks (in ignored build/ort-polyphase): review2-controls (tail + watch),
review2-l35 (frame/Qualcomm/output contract), review2-file-source (exact file content
and no overwrite), review2-off-lifecycle compile. All passed. The first debug-entry
compile failed on an unclosed map lambda and load callback syntax; that original
log is preserved, with correction checked separately. No old host/model timing,
Random qualification, math oracle or device matrix was rerun for these edits.

### Latest local incremental controls (no device claim)

`review3-calls-hot.log` compiled debug after adding link/clip requests and the first
independent hot owner. `review3-calls-controls.log` then failed on an incorrect
lambda label; it was corrected in the actual changed block, and
`review3-calls-controls-fixed.log` passed debug/release Kotlin compilation plus
the independent-owner/late-publish and offline-policy controls. Subsequent
handoff changes have their own final log; an unresolved local `oldEmb` reference
in `review3-handoff-controls.log` was an edit error and is retained. These are
compiler/control failures, not model numerical failures. Old host qualification
or math matrices were not rerun. Actual hot/clip/link Android execution is pending.

The controller froze the next single device source to the existing internal
40k/L55 `speech-55.onnx` object (historical 37114883 bytes), not a fallback model
chosen after a failed qualification. The Android stages below cover the new geometry
route and Qualcomm options with OFF/ON/ON/OFF under the same public dim48 input.
Earlier metadata rejection is retained as historical, not retroactively called a pass.
Final handoff controls: `review3-handoff-controls-fixed.log` passed debug/release
compilation and four queue/installation controls: both executors reject, proof or
pre-transfer install throws, post-transfer callback throws, and timeout before
feature or while synthesis is queued. `review3-interrupt-controls.log` then passed
the two additional actual-helper controls (queued interrupt abandons once and
cannot install late; started interrupt drains transfer, does not close running
resources, and restores the interrupt flag), with debug/release compilation.
The production caller directly uses this interrupt-aware helper, without restarting
the complete timeout through an outer retry wrapper. Enqueue takes cleanup
ownership before waiting; completed ownership is marked before callbacks. Earlier
first-failure logs remain unchanged. No model, phone or previous matrix was rerun.

Non-manual-ORT hot switching, even when ON is saved, stays on main's existing
backend owner. Only a requested manual-ORT hot job constructs the experimental
owner. Such a job never starts the split/NPU native-preparation future, including
when a backend request changes during its preparation; install rechecks manual
ORT. Leaving a previously used experimental source detaches its directory and
binds cleanup to that old source's actual close result, not a null/new-source
close. Main's OFF onConfig -> st -> done notification order is preserved; only
the experimental branch records resource transfer before callbacks. These
correctness controls do not establish device performance or NPU behavior.

## Bounded Android evidence: retained fixture failure and production-heap alignment

Two distinct debug-fixture stages were executed once each on the same SM8350
with Android ORT 1.29.0, shell UID2000, one frozen internal 40k/L55 original,
ORT500 / feature3-synthesis4 / SYSTEM and the complete public CC0 dim48 input.
Each used fresh processes in the predetermined OFF/ON/ON/OFF order. No model
replacement, parameter sweep, cache clearing or success-seeking retry was used.
Model identifiers, weights, audio, random arrays and full device logs remain local.

### First fixture: ea6ce429, default 256 MiB growth limit

Both ON arms encountered a Java allocation OOM while preparing the experiment,
opened zero alternative sessions, and completed using the original source. All
four arms delivered 24 blocks / 576000 samples and exited after release. Candidate
numeric, formal-output and benefit checks were not reached. The historical
`byte_session_OutOfMemoryError` label covered graph construction, materialization
and path-session creation together; it does not locate the failing allocation or
prove a byte-array session failure. The captured growth limit was 268435456 bytes.

After return, source review found that this worker omitted the existing production
InjectorService heap initialization. Production calls hiddenApiOnce followed by
VMRuntime.clearGrowthLimit; the debug worker does not construct that service.
This makes the first OOM a retained negative for that exact fixture, not evidence
of OOM in the normal production-service environment. Its original outputs, errors
and measurements are preserved unchanged. No numerical or performance pass is
retroactively assigned to it.

### Corrected fixture: 2665a0ec, prodheap-v1

The debug-only correction mirrors that existing initialization without creating
InjectorService, starting injection, setting Xmx or changing production VM options.
It also records actual setup phases and best-effort exception details, uses a
separate fixed prodheap-v1 output directory, and reads terminal process memory
after release. The code and internal APK have a distinct identity from ea6ce429.

All four workers recorded successful hidden-API exemption and clearGrowthLimit,
with Runtime.maxMemory changing from 268435456 to 536870912 bytes, matching the
device's existing growth-limit/heapsize properties. This confirms the initializer
and observed limit, not normal UI/Binder/InjectorService lifecycle equivalence.

Both ON arms passed two actual-three-Random-array raw-bit comparison cases,
two formal unseeded FLOAT[1,1,26400]/fullfinite checks, and nine alternating
production-callback timing pairs. Each then made 24 live candidate calls; both
OFF arms made 24 source_off calls. Every arm produced 576000 samples, with zero
drops, underruns or clipped samples. There was no observed OOM, fallback or watch
retirement in this bounded run. Each ON alternative owner reported four resources
opened, four closed and zero close failures; this is not a count of every model
resource in the process. Four processes released and exited naturally, with their
absence checked before formal device return.

| Arm | Qualification source median / max ms | Candidate median / max ms |
| --- | --- | --- |
| 02 ON | 202.630 / 203.775 | 189.578 / 190.477 |
| 03 ON | 202.810 / 204.080 | 189.784 / 192.901 |

The approximately 6.4% median difference is the local nine-pair qualification
observation. It is not a whole-device, all-model or long-session speedup claim.
All measured pairs, warmups and slow samples were retained.

| Arm | Load ms | First push from worker start ms | Live median / P95 / max ms | Terminal VmHWM KiB | Sample maximum PSS KiB |
| --- | --- | --- | --- | --- | --- |
| 01 OFF | 2618.552 | 3631.925 | 231.132 / 234.400 / 234.967 | 970908 | 890629 |
| 02 ON | 14730.114 | 15706.744 | 199.021 / 202.950 / 203.246 | 1403468 | 1259065 |
| 03 ON | 14633.040 | 15614.622 | 199.053 / 201.049 / 201.347 | 1403496 | 1259001 |
| 04 OFF | 2567.709 | 3578.120 | 217.165 / 233.003 / 233.623 | 969552 | 890964 |

The cost is substantial: ON added about 12 seconds before first output in this
configuration. Load includes source loading, rewriting, diagnostic capture,
numeric checks and benefit screening. Worker timing excludes preceding launcher/
classloader bootstrap. ON lifecycle RSS high-water was approximately 422–424 MiB
above OFF. A faster qualified synthesis callback does not remove these startup
and memory costs, and the experiment does not restore .ort cache reuse.

VmHWM is the kernel's cumulative process RSS high-water read by the worker after
release, covering startup/qualification/live through that read. It is not a PSS,
native-allocation or Java-allocation peak, nor a guarantee about allocations after
the read. PSS and native/Java breakdowns are separate low-frequency sample maxima,
not simultaneous quantities to sum. Sampling median intervals were about
1.05–1.07 seconds, with 17/28/28/17 samples. Observer wall time was recorded and
overlapped inference; it is not worker CPU time or a quantity subtracted from it.
OS native/Dalvik Size/Alloc/Free fields of zero leave actual allocated-heap peaks
UNKNOWN; terminal Runtime Java used/max values are point-in-time readings only.

The lower ON live medians have qualification-prewarm, JIT, order, thermal,
frequency, RNG and observer confounders. Cross-arm audio and timing are not a
strict same-wet causal comparison. No listening, energy, long-run watch/fault,
normal UI-to-Binder, physical injection, hot/clip/link execution or MTK hardware
qualification follows from this shell digital-engine run. The device was formally
returned at 23:50:33, at 27 C / thermal status 0; no further device commands or
additional experiments were performed for this documentation update.
