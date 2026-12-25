# Experimental ORT synthesis algorithm

The AI advanced page offers **Original** (default) and **Optimized (experimental)**.
The saved request applies on the next explicit voice-changing start. It does not
change the current backend, tier, voice, loudness, buffering, or running candidate.
Reset writes Original. Missing, mistyped and unknown preference values are Original.
The requested value is not evidence that an alternative was selected: the live
status and `RVC_POLYPHASE` diagnostics report the actual result and fallback reason.
MeanVC2 does not expose this RVC control.

## Support boundary

The first App policy requires manually selected full CPU ORT, L55 / 500 ms, the
standard phone100 / pitch100 / pitchf100 stream interface, and no phase-lock,
compatibility or split decoder. It does not enable AUTO, 250/300 ms, NEON, QNN or
MediaTek split synthesis. The Algorithm core recognizes two precise structural
families: 40 kHz with the existing 6:5 FIR, and native 48 kHz. Both have to pass
the same local runtime and benefit checks. A model name, file size or past result
does not choose the rewrite. Core support for L35 does not open that App tier.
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

The App explicitly calls `prepareRandomDiagnosticLimitedV2`, whose handle reports
`limited_structure / ort-poly-limited-v2-unused-imports`. It is bounded protobuf/topology validation,
**not** the official ONNX checker or complete schema/type/kernel proof. Its
`activation_allowed=false` remains a reference-stage field. The App has a separate,
session-local runtime verdict; it never changes that field or supplies a no-op
GraphValidator. The diagnostic helper internally performs the limited rewrite once.
V1 remains strict. V2 permits bounded, unique, unused extra opset declarations only
after checking the complete model/graph; original imports are retained, not erased.
Actual custom nodes, functions, training sections and nested graph attributes remain
unsupported. Export metadata and the existing family/geometry/storage guards still
apply. Consumer correspondence compares complete nodes and input slots rather than
a sample-derived consumer-count whitelist. Omitted or exact typed default Random
attributes are supported; seeds, unknown attributes and nondefaults are refused.

1. Read a bounded source snapshot, bind its canonical path, size, modification time
   and SHA-256, and load the original session from those exact bytes. Keep that
   original intact. An unavailable snapshot leaves the existing original loader.
2. On diagnostic copies only, capture **all three actual Random producer arrays**
   and their runtime FLOAT shapes. Replay source and candidate with the same arrays.
   Complete audio must be FLOAT `[1,1,26400]`, full length and finite **before**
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

Preparation and native use are serialized on the existing synthesis owner; there
is no new preparation worker. Stop invalidates an epoch immediately, then existing
drain barriers close resources after native work returns. Late preparation can
dispose only its own alternative, not the current source or another session.
Backend/voice/context changes invalidate qualification; hot voice switching uses
the original until a subsequent start requalifies. Every Options object outlives
its session and is closed after it. The original is not owned by the alternative.

There is deliberately **no persistent candidate or runtime-qualification cache**.
Old official/converted/cache verdicts are not inherited. Source/runtime/options/
format/frame/family/validation identities are checked anew on each enabled start.
Source stats are checked at preparation/control boundaries. A live lease only
checks in-memory epoch, source session, thread/options context, backend, frame size
and phase-lock, before and after the native call; no per-block path/stat I/O is
introduced. Source and candidate use the same immutable options snapshot captured
with the original byte session (threads, idle-spin setting and ORT worker affinity).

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
(3.0.0 / code211). The imported shared source is the Algorithm owner's accepted
68,251-byte working file with the V2 API above; its new interface was not part of
the earlier review ZIP or the Algorithm repository's older HEAD. Its static receipt
is `docs/evidence/ort-random-diagnostic-20261225/SUPPORTED-RESULTS.md` in that
repository. The source is imported unchanged, rather than independently reimplemented.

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

Known-ineligible backends/tiers retain the original file loader. If an experimental
byte load fails (including relative-external-data limitations or allocation failure),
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
after exactly one fallback invocation. Forced native/OOM faults, actual Android
Binder/UI service roundtrips, device timing/memory and listening are untested.

Preserved first failures: the initial offline Gradle cache lacked AGP; the existing
project toolchain cache built successfully. The first host source was refused
before creating any ORT session because its Random contract exposed missing helper
coverage. Subsequent Algorithm static review also identified undeclared export
metadata on that original. It remains an unsupported `MISSING_METADATA` negative,
not a corrupt model or failed numeric run. No metadata was invented or gate relaxed;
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
