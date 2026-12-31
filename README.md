<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="DuckChess+ logo" width="96" />

# DuckChess+ — Android Live Analyzer

**Rust Core–driven Android chessboard recognition and live Stockfish analysis.**

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android)
![Architecture](https://img.shields.io/badge/Architecture-Rust%20Core%20%2B%20Android%20Kotlin-7F52FF?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%20%2F%20Full-black?style=flat-square)
![Current version](https://img.shields.io/badge/Current-v5.2-blue?style=flat-square)

</div>

> Original project credit: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Android source lineage: [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).
>
> **Project note:** DuckChess+ is a new, actively evolving community project. Expect bugs, occasional board-recognition mistakes, device-specific performance differences, and unfinished edges. Check that the recognized board matches the actual position before relying on an analysis suggestion.

## v5.2

### New

- **Live manual orientation and player-side switching:** selecting I'm White or I'm Black immediately applies the corresponding board orientation and updates the player piece-color lock during an active game. Switching back to Auto keeps and locks the currently accepted orientation instead of allowing later recognition frames to flip it unexpectedly.
- **Synchronized orientation and piece locks:** the Rust live pipeline keeps the board orientation and player-color lock in sync. Both locks are released at checkmate and can be reacquired for a verified new game after the starting layout is recognized.

### Changes

- **Continuous Ultra depth progression — target specification:** retain live intermediate evaluations and suggestions while search deepens toward depth 120; depth 120 is a milestone, not a ceiling. There must be no hardcoded depth cap or one-shot search that pauses live updates. New accepted positions must supersede stale searches immediately. This remains a target specification until implemented and verified; it is not represented as a completed engine change in this APK.

### Improvements

- **Orientation regression coverage:** added Rust tests for manual White/Black switching, Auto retaining the current accepted orientation, and releasing both locks at checkmate.

## v5.1

### New

- **Expanded Rust V Cache:** expanded the active native visual cache with 16-byte visual descriptors, sampled fingerprints followed by mandatory exact-pixel verification, confidence-aware retention ranking, bounded per-square variants, periodic fresh recognition, and integrity auditing.
- **Crash-report startup flow:** installs the crash handler from the Android Application lifecycle and presents pending crash/previous-exit reports at startup. The report dialog provides View and Close actions; View displays the first five report lines while the complete report remains stored. Pending reports are presented sequentially.

### Changes

- **Larger but bounded visual cache:** increased the square-cache budget to 32 MiB and the per-square variant limit to eight. Cache retention uses confidence-aware ranking and bounded eviction. Periodic revalidation batches eight squares while preserving the previous 60-scan refresh interval for every square.
- **Cache integrity and invalidation:** added integrity auditing, accounting repair, and model/preprocessing epoch invalidation. Cache hits still require compatible dimensions and versions, a matching sampled fingerprint, and exact pixel equality.
- **Crash-report recovery:** supports JVM uncaught exceptions and Android historical process-exit reports where the OS provides them, including native crashes and ANRs. Reports use shared Crash storage when available and app-private fallback storage otherwise; duplicate historical reports are suppressed when a matching crash report already exists.

### Improvements

- **Recognition hot-path efficiency:** reuses miss and APR candidate buffers, avoids a per-frame copy of all 64 classification results, and uses fixed-size reference arrays for CNN inputs. These changes reduce allocator activity without changing the recognizer, confidence thresholds, or APR acceptance rules.
- **Endgame performance diagnostics:** existing search samples now also record board piece/pawn counts, capture-conversion time, native vision round-trip time, skipped-frame gaps, and the latest bounded vision diagnostic string alongside Stockfish depth, nodes/sec, Hash fill, RAM, and thermal state. The live-analysis publication interval is unchanged.
- **Bounded report retention:** retains a limited number of reports per type and retries briefly when an Android historical exit report is still being written.

## v5.0

### New

- **Rust Core diagnostics and Rust Logs viewer:** added a bounded native diagnostic event buffer and a dedicated Rust Logs viewer accessible from the main screen beside Debugging. Events cover accepted and rejected vision frames, Force Sync requests, DuckIdler transitions, Stockfish configuration and search state, best-move output, and native errors.
- **Focused crash and previous-exit reports:** added Java crash reports, native-crash and ANR/previous-exit capture, and focused context such as the active engine state. Reports are saved under the Chess+ Crash/Diagnostics folders when shared storage is available, with an app-private fallback for crash reports.
- **Background analysis preservation:** added a foreground analysis notification and lifecycle handling to keep live Stockfish analysis available while the in-app workspace is backgrounded or the screen turns off, subject to Android's service and power-management rules.

### Changes

- **Completed Rust ownership of chess decisions:** moved the remaining board calculations, position/game-state queries, legal-position status, attack information, and move-status evaluation behind the Rust Core. Kotlin chess-position code is reduced to the Android/JNI boundary instead of maintaining a competing rules implementation.
- **Rust-only opening, tactical, and move-quality policies:** made Rust the authoritative opening catalogue and lookup path, including legal opening-candidate filtering and Alien Gambit guidance/arrows. The tactical fallback, live player-move ownership, suggestion-arrow decisions, and pending move-quality tracking also use Rust policy; duplicate Kotlin decision implementations were removed.
- **Rust-owned capture conversion:** moved capture-pixel packing and conversion into the Rust Core and added reusable-buffer handling so the live pipeline avoids repeated per-frame conversion allocations.
- **Engine warm-up and dispatch:** prewarms the selected native Stockfish process when live monitoring starts and preserves that warm process for the first analysis. Accepted player positions are committed before dispatch, queued directly for analysis, and protected from starvation when repeated board frames arrive. The in-app move-quality feedback path is retained.
- **In-place native resource updates:** updates to a running native engine's resource options are applied without unnecessarily restarting Stockfish. Maximum retains its 878 MB Hash profile and Ultra its 1,024 MB Hash profile; those modes keep their fixed Hash targets rather than accepting per-request adaptive Hash overrides.
- **Rust-owned background policy:** moved the screen-off engine-preservation decision into the Rust Core and removed the duplicate Kotlin keep-alive/wake-lock service path. Android retains only the platform-specific foreground-service and capture lifecycle integration.
- **Shared Chess+ storage and diagnostics:** replaced the SAF-based tracking/log-export flow with the shared Chess+ directory when Android all-files access is granted. Rust initializes the storage tree; diagnostics and crash reports use the dedicated folders. Tracking files have a hard 1 MiB per-file limit, and Rust performs stale-file cleanup once at app startup, retaining the newest file per event type instead of deleting older files during an active session.
- **Orientation and player-color locking:** the existing live-vision observation locks orientation and the selected White/Black side only after the exact standard starting layout is verified with at least 15 confidently recognized pieces. Manual-side views are checked too. Checkmate or a verified new-board reset releases both locks; a new game is accepted through the existing three-frame synchronization path. The extra start-position verifier sleeps on unchanged boards and does not start a second capture or recognition pass.
- **Clear operational HUD states:** the HUD reports concise states such as Playing, Waiting, Idling, Starting, Recovering, Unavailable, and Running instead of displaying a long Stockfish engine/thinking-mode label. The main-screen Rust Logs control is separate from the Debugging dialog.
- **In-app overlay coordination:** external overlay analysis is suppressed while DuckChess+'s own in-app chessboard is active, and stale suggestion arrows are cleared immediately after a newly accepted board position.

### Fix

- **Native Stockfish lifecycle races:** serialized process startup, command I/O, stop acknowledgement, and teardown in Rust. Corrected process-guard and JNI handling, exposed launch/read failures, and avoided duplicate stop/teardown operations.
- **Force Sync and search continuity:** prevented duplicate concurrent Force Sync requests and fixed the case where Force Sync could drop an already-running search. Stale capture generations are rejected before they can replace newer board or engine state.
- **Same-position engine recovery:** completed and failed engine requests now release their request state so the same unchanged position can be retried. This covers both live and in-app analysis and avoids leaving a position permanently marked as already requested.
- **Dispatch and capture lifecycle:** fixed repeated-frame queue starvation, released capture guards when the in-app activity leaves the foreground, and prevented frame gates from blocking DuckIdler reacquisition. Transient board misses are distinguished from confirmed board absence.
- **Idle/resume scheduling:** corrected DuckIdler transition handling so a plausible accepted board wakes the live pipeline before engine scheduling. The idle wake path avoids unnecessary legal-move generation, and obsolete or duplicate Stockfish stops are avoided on ordinary board updates.
- **Native and tracking diagnostics:** corrected previous-exit report formatting and Rust diagnostics module paths; bounded hot-path logging while retaining useful Stockfish, vision, and scheduler events.

### Improvements

- **Non-blocking live vision:** changed contended V-Caching, workspace, overlay, and capture-buffer paths to bypass busy reusable buffers rather than wait on shared locks. Bypass counts and wait measurements are available for diagnostics.
- **Faster board-presence handling:** shortened and throttled DuckIdler recovery probes, improved board-crop geometry checks, and made temporary recognition misses less likely to trigger an unnecessary idle transition.
- **Regression coverage:** expanded tests for Rust capture conversion, chess-position/game-state calculations, move-quality and player-move decisions, opening and tactical policy, engine resource profiles, engine-request retries, and DuckIdler transitions.
- **Temporary workflow cleanup:** short-lived workflows used during individual fix iterations were removed after those checks; no temporary per-fix workflow is retained in the release.

## v4.9

This release documents the continued implementation work across the Android application, with the main focus on consolidating chess logic, live recognition coordination, and native engine control into the Rust Core.

### New

- **Central Rust Core:** expanded `rust/chess-core/src/lib.rs` into the main native chess and live-analysis implementation. Rust now owns the trusted live position, chess-position operations, legal-move and attack logic, opening lookup and guidance, tactical fallback search, engine-request state, native Stockfish transport, live scheduling, recognition decisions, and move-quality policy.
- **Rust-owned native Stockfish transport:** moved native Full process startup, process I/O, UCI command transport, startup/configuration handshake, search lifecycle, stop coordination, and UCI information parsing into the Rust library. Kotlin's native transport class is a JNI adapter.
- **Chess-position and rules operations:** added native FEN parsing and serialization, position-key generation, position validity checks, SAN generation, check detection, attack-map reuse, legal-move generation, and special-move handling, including castling, en passant, and promotion.
- **Rust tactical fallback:** added a bounded native search path using legal move generation, move ordering, evaluation, negamax, and quiescence. It handles check evasions, checkmate scores, insufficient material, and rule-draw positions. Stockfish remains the primary engine.
- **Rust-owned opening intelligence:** moved opening catalogue storage and position indexing into Rust, with validated line replay and legal-candidate filtering. Opening guidance classification and Alien Gambit guidance decisions are also routed through Rust. The Kotlin compatibility fallback now lazily caches separate White and Black opening indexes rather than rebuilding them for every lookup when native Rust is unavailable.

### Changes

- **Rust-owned board publication and synchronization:** Rust StateOwner is the authoritative owner of the trusted board, FEN, orientation, and board generation. Capture/session tickets and frame sequence information are checked before a recognition result can change that state. Accepted position updates invalidate obsolete engine requests and overlay publications.
- **Generation-safe engine requests:** Rust coordinates request generations and verifies engine results against the active request, board generation, and exact FEN. Kotlin fallback request tokens stay aligned with Rust generation floors so fallback transitions cannot make a newer request appear older.
- **Ultra history ownership:** moved confirmed move-history storage and validation into Rust. Ultra receives an anchor FEN plus confirmed UCI moves only when replay reproduces the current trusted position. History preparation uses isolated snapshots outside the live-state lock and vision worker. The chain is bounded to 384 half-moves and re-anchors after uncertain transitions, corrections, resynchronization, mismatches, or incomplete history. A mid-game anchor cannot recover repetition information from before that anchor.
- **Engine policy ownership:** Rust coordinates the selected Lite/Full backend, thinking-level policy, resource profile, request lifecycle, and result validation. The selected backend remains respected across Fast, Balanced, Maximum, and Ultra; the Android layer handles platform-specific compatibility and presentation.
- **Latest-frame capture and analysis handoff:** in-app and external capture paths keep only the newest pending frame while a Rust analysis frame is running. New frames replace obsolete pending frames instead of building an unbounded backlog. A dedicated analysis worker processes stable frame snapshots independently of the Android capture callback.
- **Live scheduling and status policy:** Rust selects accepted-position HUD status, visible suggestion count, live player-move ownership, move-quality tracking decisions, engine mode/resource policy, and the next capture/idle cadence. Kotlin renders the resulting state rather than maintaining competing copies of these decisions.

### Fix

- **Stale-frame side effects:** older or superseded frames can no longer roll back scheduler progress, clear a newer Force Sync request, change board-presence state, alter DuckIdler resume state, or advance live correction counters. Checks run before publication and after long-running recognition work.
- **Force Sync invalidation:** requesting Force Sync advances the capture generation and marks synchronization pending, invalidating recognition already in flight instead of allowing an older frame to commit afterward.
- **Stale engine output:** superseded native and WASM requests are rejected before search dispatch where possible, and returned results are checked against Rust request state and the exact active board. Request state is cleared during shutdown. Before the first live engine score arrives, the HUD shows a pending evaluation state instead of presenting a fabricated zero.
- **Native stop reliability:** Rust owns native search-stop coordination and its acknowledgement watchdog. A process that fails to acknowledge stop within the bounded timeout is discarded and reset rather than blocking later searches. Startup failures clean up partially launched processes, and UCI information backlogs are bounded without dropping important control events.
- **Live capture lifecycle:** the analysis consumer remains available across capture restarts. Active-frame work completes before Rust session destruction and Stockfish shutdown run on the analysis worker. Capture shutdown is not redundantly performed during service destruction.
- **Frame-state cleanup:** pending and active frame snapshots are scrubbed when capture/session state changes, and obsolete pending frames are discarded during teardown.
- **Tactical and position edge cases:** corrected tactical handling for check evasions, checkmate at the quiescence horizon, insufficient-material and rule-draw positions, and bishop-colour draw detection. Corrected FEN compatibility, legal-position validation fixtures, opening-guidance JNI result delimiters, and Alien Gambit forced-check detection.
- **Engine adapter integration:** aligned native and WASM stop-policy interfaces, exposed Rust result types required by the JNI boundary, fixed JNI mutability/string handling, and corrected Kotlin position-key fallback syntax.

### Improvements

- **Multi-variant V-Caching:** each visual square can retain up to four exact crop variants under an 8 MiB cache budget. Per-square LRU eviction allows a previously seen visual state to be reused when a square returns to an earlier appearance, without allowing the cache to grow without bound.
- **Cache concurrency:** expensive piece-signature classification runs outside the shared cache mutex. Only touched entries are merged afterward, preserving variants learned by concurrent scans instead of overwriting the shared cache with an older snapshot.
- **Recognition cache validation:** cache reuse requires matching model and preprocessing versions, compatible crop dimensions, visual fingerprint checks, and exact pixel verification. Fingerprints are an early rejection step, not a substitute for pixel equality.
- **Recognition and correction remain separate:** APR enhances uncertain secondary-recognizer crops within its existing per-scan bound. DuckFusion remains an independent evidence-correction layer across thinking levels. Rust StateOwner validates any proposed correction against the current generation and trusted position.
- **DuckIdler integration:** the Rust workload coordinator reduces expensive recognition and engine activity when the board is absent or a validated checkmate-idle state is active. It resumes only after the Rust board state accepts a plausible new position.
- **Regression coverage added:** added Rust coverage for chess-position validity, move geometry, SAN/FEN conversion, perft and special moves, opening-line replay, opening-guidance decisions, tactical search, engine selection and resource policy, request-generation races, stale-frame rejection, Force Sync invalidation, cache variants, LRU eviction, and concurrent cache merges.

## v4.8

### New
- **Persistent Chess+ storage:** added a user-selected Android Storage Access Framework (SAF) folder containing `Chess+/Config`, `Chess+/Tracking/search_sessions`, `Chess+/Tracking/position_history`, `Chess+/Tracking/resource_history`, `Chess+/Diagnostics`, and a reserved `Chess+/Games` directory. The app requests only read/write access to the chosen directory tree; it does not request broad all-files access.
- **Settings backup and restore:** writes a schema-versioned `Config/settings.json` containing supported app settings, plus a device profile with Android API level, supported ABIs, and total RAM. When the user connects a folder containing a supported settings backup, recognized values are validated and restored into the app's normal private settings store.
- **Persistent performance records:** writes newline-delimited JSON records for accepted positions, confirmed move history, engine search telemetry, selected engine mode, requested resource ceilings, applied native/WASM resource settings, engine UCI identity, and the reported NNUE evaluation-file identity. Engine start/failure events are recorded in diagnostics. Tracking is best-effort and does not capture screenshots or unrelated phone files.

### Changes
- **Lite and Full selection is respected in every thinking level:** Maximum and Ultra no longer silently replace a user's Lite selection with Full. Both modes retain continuous live search, full-strength settings, and Elo-handicap removal while using the selected backend.
- **Shared backend improvements:** Lite and Full use the same generation-safe confirmed move-history handoff for Ultra and the same telemetry interpretation wherever their UCI backend reports the relevant metrics. Lite remains a single-threaded WASM backend with a 128 MB Hash ceiling; Full uses the existing native ARM64 engine and adaptive device-resource profile.
- **Complete confirmed move context:** Ultra sends Stockfish an anchor FEN followed by Rust-accepted UCI moves when the chain replays exactly to the current trusted FEN. Maximum retains its original FEN-only position handoff. DuckFusion corrections, forced/initial resynchronization, uncertain transitions, mismatched histories, and histories beyond the bounded 384-half-move window re-anchor safely at the current FEN. A mid-game anchor cannot recover repetition history from before that anchor.
- **Adaptive native resource ceilings:** Maximum is capped at 878 MB Hash and Ultra at 1,024 MB. These are upper limits, not forced allocations: available RAM, low-memory state, power saving, and thermal status can lower the actual profile. Resource changes are re-evaluated at safe engine process boundaries; Hash and Threads are not resized in the middle of a live search. Resource records distinguish pre-dispatch requested ceilings from post-start configured Threads/Hash and the contemporaneous RAM, power-save, and thermal conditions.
- **Search telemetry:** parses depth, selective depth, nodes, nodes per second, hash occupancy, tablebase hits, and elapsed search time when reported by the engine. Search samples are persisted at a throttled interval and at final results rather than on every UI update.
- **Bounded log retention:** tracking files rotate at approximately 1 MB and retain up to 12 recent files per event type, preventing an indefinitely growing diagnostic log set.

### Fix
- Prevented Maximum and Ultra from overriding the selected Lite backend.
- Prevented a scheduled Hash ceiling from bypassing device-aware memory and thermal limits.
- Included Ultra's confirmed move-history identity in the analysis cache key so the same FEN with different repetition context cannot reuse an incompatible cached result.
- Preserved Ultra's move history when a newer request retries native Full after a transient failure.

### Improvements
- Added regression tests for respecting Lite/Full selection and for replaying confirmed move histories, unchanged frames, DuckFusion correction re-anchoring, and mismatched move-chain fallback.
- Added storage and tracking without making the chess analyzer depend on external-folder availability. If folder access is skipped, removed, or revoked, private app settings and chess functionality continue working.
- The folder contents can remain after uninstall, but Android removes the app's persisted SAF permission. After reinstall, the user must select the same folder again before DuckChess+ can read the settings backup or continue tracking there.
- Tracking preserves performance evidence for later comparison; it does not train Stockfish's NNUE network or autonomously change engine weights. The verified Stockfish 19 Lite and Full binaries remain the selected engines; no unverified development executable is substituted.

## v4.7

### New
- **DuckIdler:** added a Rust-native workload coordinator that idles expensive live recognition and engine work when the existing board-detection path reports no board. It keeps only the low-frequency existing capture/detection probe active.
- **Checkmate idle:** DuckIdler enters a terminal idle state only after Stockfish reports its checkmate UCI result and Rust validates the current engine request, board generation, FEN, and terminal position.

### Changes
- **Safe resume:** when a board returns after temporary absence, the existing recognition pipeline resumes and Rust StateOwner must accept the observation before Stockfish restarts.
- **Next-game detection:** after checkmate, the existing vision observation, confidence, and Rust position-plausibility checks nominate a changed board. StateOwner then uses its existing three-frame high-confidence Force Sync before resuming normal analysis.
- **Low-frequency idle cadence:** existing live frame processing and probing drop to a one-second cadence while DuckIdler is idle. Explicit Force Sync keeps its faster existing cadence.

### Fixes
- Prevented stale Stockfish checkmate results from idling a newer board generation or FEN.
- Preserved the checkmate idle latch when the board temporarily disappears, and prevented a checkmated board or low-confidence changed board from immediately restarting engine work.
- Kept DuckFusion, APR, RIBS, and StateOwner roles intact; DuckFusion does not run while the terminal idle latch is active.

### Improvements
- Added Rust regression coverage for board-absence idle, checkmate latch behavior, confidence/plausibility gating, and resumption.
- Added DuckIdler state to native live diagnostics.

## v4.6

### New
- **Multi-variant V-Caching:** retain up to four exact crop variants per visual square under an 8 MiB global budget, with per-square and global LRU eviction.

### Changes
- **Geometry-tolerant cache reuse:** small board-location or scale changes no longer flush every square-cache entry. A cache hit still requires matching dimensions, model/preprocessing versions, sampled fingerprint, and exact pixel bytes.
- **Tracked crop consistency:** direct tracked crops now use ties-to-even eighth-board boundaries and the same fixed-point RGB-to-grayscale conversion as the shared image path.

### Fixes
- Prevented unnecessary full-cache invalidation when detected board geometry changes while preserving exact-pixel validation and stale-scan ordering.
- Bumped the square-preprocessing cache version so results created with the previous tracked-crop grayscale conversion cannot be reused.

### Improvements
- Changed tracked square extraction to row-wise source/destination slices to reduce repeated per-pixel address calculations.
- Added regression coverage for multi-variant reuse, LRU eviction, geometry changes, exact-pixel fingerprint collisions, crop boundary alignment, and grayscale consistency.

## v4.5

### New

- **Accepted-turn status:** the HUD derives whose turn it is from the newly accepted Rust position and switches to the existing analyzing/live-search status immediately, without waiting for Stockfish's first evaluation.

### Changes

- **Move-quality response:** submit the first played-move grade at depth 4 instead of waiting for depth 8, and poll the independent Rust worker every 24 ms while its result is pending.

### Fixes

- **Redundant engine stop:** an accepted board change now relies on the replacement analysis request to stop the previous search instead of issuing a separate stop first. Native stop requests are tracked by search generation to prevent duplicate UCI stop commands and preserve the stop-before-go race guard.

### Improvements

- Added elapsed-time diagnostics for board acceptance/UI publication, engine request queueing, native stop acknowledgement, UCI readiness, go, and the first engine information line.

## v4.4

### New

- **Latest-only Move Quality Worker:** moved played-move grading to an independent background worker in Rust. It uses one replaceable pending slot; newer requests supersede queued work, and older in-flight results are discarded before publication.
- **Cinematic quality symbols:** replaced persistent move-quality arrows and word labels with category-specific symbols: Brilliant `!!`, Best `★`, Excellent `!`, Good `✓`, Inaccuracy `?!`, Mistake `?`, and Blunder `??`. Each category has its own color and entrance animation.

### Changes

- **Symbol-only persistence:** the classification symbol remains through the opponent's turn and move. It is cleared when the next move by the selected player is recognized. The existing ON/OFF setting is unchanged.
- **Plain candidate arrows:** primary suggestions are solid green; alternatives are solid yellow. Both use the same shaft thickness and shape. Yellow alternatives have no glow, halo, or bloom.
- **Fast and Balanced candidates:** both modes now use the configured candidate count, up to six. Maximum and Ultra retain one primary green recommendation.
- **Native Full selection:** the engine selector identifies the packaged Native ARM64 engine separately from the downloaded Full WASM fallback. Native Full is selectable for Fast and Balanced as well; Maximum and Ultra retain their Full override.

### Fixes

- **Non-blocking quality grading:** Stockfish's callback now only submits an immutable grading request to the Rust worker. Classification runs independently and does not acquire the RIBS session lock or Stockfish UCI locks.
- **Stale grading rejection:** the worker validates session, board generation, and exact post-move FEN. A submitted grade may finish through one opponent reply; a new selected-player move, board correction/resync, or newer grading request invalidates older work.
- **Missing candidate arrows:** Fast no longer hard-codes MultiPV 1. Rust retains legal alternatives even when their evaluation is more than one pawn behind the top line, and merges still-legal prior candidates while fresh MultiPV lines arrive.
- **Fallback candidate count:** the tactical fallback can also return up to six candidates.
- **Yellow arrow glow:** removed the special Brilliant glow pass from suggestion arrows and removed the corresponding excess glow mask. Recognition masking now covers the plain arrow geometry and the small persistent quality-symbol badge.

### Improvements

- Added Rust tests for latest-request replacement, stale in-flight result rejection, one-opponent-reply preservation, position-change invalidation, six-candidate Fast/Balanced profiles, partial MultiPV merging, and retaining legal alternatives with large evaluation gaps.
- Added Kotlin regression tests for Native Full selection and visible thinking-level labels across Fast, Balanced, Maximum, and Ultra.

## v4.3

### New

- **Rust-native move-quality classification:** moved engine-candidate evaluation, Brilliant-sacrifice checks, and played-move grading into `rust/chess-core/src/lib.rs`. Kotlin now transports engine lines and renders Rust's classifications.
- **Full move-quality feedback set:** added Best, Excellent, Good, Inaccuracy, Mistake, Blunder, and Brilliant result categories for the player's completed move.
- **Move Quality Feedback setting:** added a persistent ON/OFF control. Turning feedback off hides its presentation without disabling Stockfish analysis or candidate arrows.

### Changes

- **Candidate arrow hierarchy:** the primary recommendation is green; alternative recommendations in positions 2–6 are yellow. Maximum and Ultra continue to show one primary green recommendation.
- **Played-move feedback arrow:** every quality label—including Brilliant, Best, Good, Inaccuracy, Mistake, and Blunder—is presented on a yellow arrow with a text label. The former circular quality marker is removed.
- **Feedback lifetime:** the latest quality result remains visible through the opponent's thinking and move. It is dismissed when the next move by the selected player is recognized; an opponent move does not dismiss it.
- **Animated feedback presentation:** added short eased fade-in and fade-out transitions and retained sharp L-shaped routing for knight moves.

### Fixes

- **Legal move-to-position validation:** Rust grades a played move only when applying that legal move to the saved pre-move FEN reproduces the exact newly recognized post-move position. Mismatched or stale positions do not receive a grade.
- **Generation-safe feedback:** a grade is accepted only for the matching board generation and current engine result. A later move invalidates pending feedback work rather than allowing an old grade to appear.
- **Recognition-mask alignment:** Rust masks the played-move arrow, knight elbow, arrowhead, glow, and rectangular feedback label. The removed circular quality-marker region is no longer masked.

### Improvements

- **One Rust classifier for both engines:** Stockfish and the tactical fallback now use the same Rust candidate classifier. The Kotlin move-quality classifier and its duplicate tests were removed.
- **Single-PV Brilliant handling:** Maximum and Ultra can identify an engine-supported sacrifice that preserves the evaluated position without requiring MultiPV alternatives.
- **Bounded evaluation-loss grading:** played-move categories use side-to-move-normalized before/after evaluation differences. These are DuckChess+ heuristic thresholds, not an implementation or claim of equivalence to Chess.com's proprietary grading rules.
- Added Rust regression coverage for candidate ordering/categories, white and black score perspectives, legal before/after position matching, played-move grade thresholds, Brilliant hints, explicit feedback-arrow clearing, and feedback-label masking.

## v4.2

### New

- **Rust Immediate Board Synchronization (RIBS):** Rust StateOwner remains the single authoritative board owner. Reliable Live Vision observations publish immediately; stale capture tickets, engine results, and arrow publications remain generation-checked.
- **Live DuckFusion correction:** connected the existing evidence-fusion logic to observations already produced by the normal Live Vision frame stream. After a newly accepted position, two distinct, high-confidence fresh frames agreeing with the immediately previous trusted position can propose restoration of that complete saved Position. StateOwner validates the generation, capture ticket, and exact current board before applying it.

### Changes

- **Knight L-shaped suggestion arrows:** Knight moves render as two straight shaft segments with a hard 90-degree elbow and a pointed arrowhead aligned to the final leg. Other piece arrows remain direct; the Rust recognition mask covers both legs, the elbow, glow, and arrowhead.
- **Angular suggestion arrows:** increased shaft and arrowhead proportions, removed rounded arrow stroke caps, and changed the Rust recognition mask to square-ended shaft geometry with matching wider head coverage. The mask retains a small recognition safety margin and continues to cover brilliant-arrow glow and destination badges.
- Integrated **Adaptive Piece Rendering (APR)** into the active Rust Live Vision scan. APR enhances only uncertain square crops, is capped at 16 attempted squares per scan, and batches those crops through the existing recognizer. It does not alter captured pixels or trigger another full-board scan.
- Folded the former read-only LatestOnlyVerifier temporal watch into DuckFusion. It reuses ordinary Live Vision observations; no additional capture, verifier, or recognition pass is introduced.
- V-Caching now retains the final post-APR classification, including deterministic low-confidence fallbacks, for exact unchanged pixels. The preprocessing cache version was bumped so old entries cannot be reused.
- Moved side-to-move and fullmove metadata into the Rust frame result. Kotlin consumes those values for UI state instead of parsing FEN for those board-state decisions.

### Fixes

- DuckFusion corrections are accepted only when the same frame ticket is still newest, the board generation still matches, and the current board is exactly the expected position.
- A correction restores the complete saved Position, including side-to-move, castling, en-passant, and move counters, rather than rebuilding a partial position from the screenshot.
- Corrected positions immediately invalidate outdated engine work and arrow generations. DuckFusion does not delay normal accepted moves or Stockfish dispatch.

### Improvements

- Added per-session reusable APR enhancement buffers and APR attempt, acceptance, fallback, and timing diagnostics.
- Added regression coverage for two-frame DuckFusion correction proposals, stale-generation rejection, and StateOwner restoration of complete position state.
- Preserved exact-pixel cache validation, LRU memory limits, periodic full-recognition refresh, and per-session Live Vision workspaces.

## v4.1

### New

- **Adaptive Piece Rendering (APR):** added a secondary-recognizer-only adaptive contrast pass for uncertain ChessTal square crops. APR transforms bounded grayscale tile copies, never draws synthetic piece glyphs, never changes the captured source frame, and is not part of primary Live Vision.
- **Versioned Visual Caching (V-Caching):** added explicit board-geometry, model, and preprocessing versions to cached square classifications, plus sampled visual fingerprints as a fast rejection filter before exact pixel verification.

### Changes

- Replaced the process-wide JNI capture buffer with reusable per-session capture storage and released its lock immediately after native vision processing.
- Moved reusable Live Vision scan scratch and square-cache state into per-session workspaces to avoid cross-session contention.
- Updated square-cache eviction to least-recently-used ordering while retaining the existing 2 MiB cache budget and periodic full-recognition scans.
- Limited APR to at most 16 uncertain secondary square crops per scan and reused its enhancement buffers between scans.

### Fixes

- A board-size, board-position, extraction-mode, model-version, or preprocessing-version change now invalidates cached square results before reuse.
- A matching sampled fingerprint is never treated as proof of visual equality; exact pixel bytes remain the final cache-hit check.
- APR keeps the original classification whenever the transformed crop does not produce a sufficiently strong confidence and margin improvement.

### Improvements

- Added diagnostics for fingerprint rejects, exact cache checks, geometry invalidations, cache-lookup and CNN-inference time, capture/workspace lock wait, and APR candidates, accepted results, fallbacks, and processing time.
- Kept primary Live Vision on original captured pixels; APR is isolated to the separate ChessTal secondary scanning bridge.

## v4.0

### New

- **Unified Rust live-analysis core:** expanded the native Rust core from selected chess/vision helpers into the central live-analysis coordinator, connected to Android through JNI.
- **Rust-owned live pipeline:** added native ownership of board observations, position reconciliation, recognition recovery, move matching, verification generations, engine scheduling/results, arrow publication, and Auto Play authorization.
- **Native live vision and state orchestration:** brought capture-driven board processing, trusted-position state, recovery decisions, and live publication policies into the Rust pipeline.
- **Predictive board tracking:** added Rust-side board-geometry tracking and per-square recovery planning so ordinary frames can reuse the tracked board instead of repeatedly running full-screen localization.
- **ChessTal-RS secondary recognition:** integrated the CNN-based recognizer and its image processing, board finding, grid slicing, and FEN support into the unified Rust crate. The embedded model is provisioned and verified during the build.
- **DuckFusion evidence validation:** combined primary Vision 4.0 recognition with ChessTal per-square class probability and top-two margin, including orientation normalization and arrow-obscured-square handling.
- **Fast provisional screen reads:** added an immediate legal-read path for clean, unambiguous board changes, with background verification kept separate from the live capture path.
- **Optional Wireless Debugging mode:** added a dedicated Android Wireless Debugging setup and connection flow, including pairing assistance, device-local discovery, and a Rust-backed ADB/TLS bridge.
- **Rust live-state and idle controller:** added native board-presence, Unclear Protection, deep-idle scheduling, overlay revision, and live-diagnostics state policies.
- **Native theme learning support:** added a built-in and learned theme bank for board and piece appearance adaptation.
- **Expanded live diagnostics:** added stage-level timing and counters for capture, frame copies, localization, recognition, verification, engine startup/results, dropped frames, and overlay publication.

### Changes

- **Rust becomes the decision-making owner:** live board acceptance, generation ordering, engine invalidation, arrow snapshots, and Auto Play tap authorization are decided in Rust. Kotlin remains the Android adapter for MediaProjection, lifecycle, process I/O, Accessibility dispatch, HUD/UI, and drawing.
- **Single Rust source layout:** consolidated Rust implementation into `rust/chess-core/src/lib.rs` with inline modules, removing the separate live Rust source files and keeping the native crate organized internally.
- **Capture cadence and geometry:** moved in-app capture-interval decisions and overlay-arrow coordinate calculation into Rust while preserving Android-side capture and rendering.
- **Engine scheduling:** unified live search requests, deduplicated repeated positions, prioritized the newest board generation, and canceled obsolete searches rather than allowing stale work to accumulate.
- **Engine result publication:** moved acceptance and stale-result decisions into Rust; Kotlin receives the accepted result and transports it to the HUD/overlay without duplicating the policy.
- **Session isolation:** gave independent vision sessions their own persistent Rust motion-tracking state and reset/released that state at the correct service or activity lifecycle boundaries.
- **Vision evidence policy:** applied independent same-frame recognition evidence across opening sync, mid-game sync, force sync, alternate-orientation recovery, live moves, and in-app chess synchronization.
- **Three-frame trusted sync:** made changed-position synchronization use distinct fresh captures and evidence checks, while retaining the trusted position when a candidate is uncertain or rejected.
- **Fast clean-read path:** allowed clean, legal, single-ply observations to reconcile immediately while retaining the confirmed baseline for uncertain observations and rapid move chains.
- **Background verification:** moved expensive secondary checks away from the live capture path and ran them against immutable snapshots. Newer requests supersede older verification work.
- **Auto Play execution boundary:** Rust validates the active board generation and move ticket before each tap; Accessibility remains a dispatcher rather than a source of chess-position truth.
- **Wireless Debugging controls:** added a separate debugging mode with pairing and connection phases, secure key persistence, local-address discovery, manual port fallbacks, bounded retries, automatic reconnect supervision, and clearer recovery/status reporting.
- **Deep-idle behavior:** introduced adaptive capture pacing, lightweight board-presence probes, bounded occlusion handling, and wake signals when Android window state changes.
- **Unclear Protection lifecycle:** connected the setting to a Rust verification controller with board-presence gating, confidence-aware full-board checks, timeout/cooldown handling, and trusted-position agreement before rearming.
- **Stockfish recovery:** strengthened native Full startup/retry supervision, latest-position prioritization, serialized UCI command handling, fallback reporting, and recovery diagnostics without changing the established thinking-level choices.
- **Memory management:** added explicit bounds for reusable frame, JNI, image, overlay, and recognition-cache storage; idle paths release large buffers when they are no longer needed.
- **Overlay publication:** introduced revision/generation-aware arrow snapshots and stable capture-to-view geometry, keeping the renderer focused on drawing the latest accepted state.
- **Build integration:** consolidated native model provisioning and verification into the Rust build, and updated Android CI setup and native-library checks.

### Fixes

- **Out-of-order verification protection:** an older background verification result cannot overwrite a newer board, apply stale corrections, or restore obsolete engine suggestions.
- **Stale engine-result protection:** newer board generations invalidate searches and results from superseded positions; UI publication is guarded against concurrent board advances.
- **Rapid-move reconciliation:** improved handling of consecutive moves, captures, castling, promotions, premoves, and multi-ply visual transitions without letting an older observation roll back a newer state.
- **Trusted-board preservation:** rejected or uncertain frames no longer replace the last trusted position or feed an unverified position to Stockfish.
- **Arrow-mask correctness:** squares obscured by suggestion arrows are excluded from secondary-recognizer agreement unless independently supported by clean visual evidence.
- **Orientation consistency:** corrected and tested board-index mapping and secondary-recognition normalization for both White and Black orientations.
- **Force Sync recovery:** fixed recovery and confirmation paths so manual sync can obtain fresh frames, retain the prior trusted game on failure, and avoid stale confirmation counts.
- **Board-location recovery:** improved fallback behavior after native locator misses and added periodic geometry relocation to recover from scrolling or board movement.
- **Capture recovery:** added bounded fresh-frame and capture-surface recovery for stalled or missing frames, with safeguards against repeated retries.
- **Recognition-cache safety:** invalidated cached evidence when theme prototypes or model inputs change; rejected invalid confidence values and bounded cache retention.
- **Auto Play safety:** restricted execution to explicitly identified bot games, canceled pending actions when the board/session changes or the feature stops, and required a current Rust authorization ticket before dispatch.
- **Wireless Debugging reliability:** serialized helper launches, replaced stale helpers safely, bounded discovery/retry behavior, hardened pairing/key handling, and corrected connection-state recovery.
- **Deep-idle and occlusion recovery:** prevented stale arrows or unclear-state activation when the board is absent or covered, and ensured capture probing resumes when fresh frames or relevant window changes arrive.
- **Overlay and HUD correctness:** fixed invisible or stale floating arrows, restored retained arrows when the overlay returns, preserved manual HUD placement during dragging, and corrected capture-to-overlay coordinate mapping.
- **Native build and CI issues:** fixed Rust/JNI imports and compile errors, Kotlin/JNI bridge mismatches, native packaging checks, Android SDK setup warnings, and compiler warnings identified during build troubleshooting.

### Improvements

- **Vision 4.0 throughput:** added direct cropping from the located board, predictive tracking, bounded square-result caching, periodic full localization and full CNN passes, and batched inference for cache misses.
- **Reduced per-frame allocation:** reused MediaProjection pixel buffers, JNI frame buffers, image-processing scratch space, and overlay-mask/inpainting buffers, with explicit memory caps.
- **Lower repeated recognition work:** reused trusted unchanged-square observations and skipped repeated classification of identical rejected pixels while retaining periodic full recognition to detect drift.
- **Faster live updates:** reduced unnecessary full-screen work and repeated image conversion while keeping live capture updates responsive.
- **Stable arrows:** avoided unnecessary redraws when arrow geometry is unchanged, retained valid suggestions through temporary uncertainty, and tied publication to the newest accepted board generation.
- **Responsive verification:** background verification no longer acts as a gate for clean live updates; pending verification is coalesced toward the newest frame.
- **Better observability:** exposed stage-specific timing, cache hits/misses/evictions, board-tracking refreshes, frame-copy latency, dropped-frame counts, and engine recovery/result timing.
- **Deep-idle efficiency:** uses lightweight probes while the board is absent or occluded and releases large vision buffers and an idle native Stockfish process after sustained inactivity, without changing the configured engine strength.
- **Safer resource use:** applies bounded retries, cache sizes, buffer capacities, and recovery intervals to avoid unbounded background work.
- **Regression coverage:** expanded Rust and Android tests for board tracking, recognition confidence, generation ordering, sync consensus, orientation mapping, capture pacing, Auto Play authorization, overlay geometry, and recovery behavior.
- **Preserved engine configuration:** Stockfish 19 Lite/Full selection, Fast/Balanced/Maximum/Ultra modes, Elo control, and the established native/WASM resource profiles remain part of the app; the v4.0 vision and orchestration work is not intended to weaken engine strength.

## v3.13

### Changes
- **Single Rust core crate:** Merged ChessTal-RS board finding, image processing, FEN generation, grid slicing, and ONNX recognition into `rust/chess-core`. The separate `rust/chesstal` Cargo package and path dependency are removed.
- The native library remains `libduckchess_core.so`; JNI entry-point names and Kotlin-facing signatures are unchanged.

### Improvements
- The pinned ChessTal ONNX model is still downloaded at build time and verified by exact size and Git blob SHA-1 before being embedded. Its class map and MIT license are retained in the unified crate.
- DuckFusion thresholds, three-frame confirmation, arrow-mask handling, Kotlin fallbacks, and Stockfish resource profiles are unchanged.
- Recognition modules remain organized as separate Rust modules instead of being flattened into the core `lib.rs`.

## v3.12

### New
- **Accessibility Tap Controller:** optional Auto Play sends two ordinary screen taps (source square, then destination square) using the detected board rectangle, board orientation, and full-display dimensions. The floating HUD exposes an opt-in toggle; Auto Play is disabled by default.
- **Vision-verified execution path:** Accessibility only dispatches taps. MediaProjection, Vision 4.0, ChessTal-RS, DuckFusion, and the existing three-fresh-frame trusted-position gate remain responsible for observing and accepting the resulting board.

### Changes
- Auto Play waits five seconds after a player-turn suggestion, then rechecks the same FEN, suggestion, trusted-board state, and board geometry before dispatching taps. Duplicate updates do not restart an identical pending move.
- Browser packages, DuckChess+'s embedded Web Chess, and known Chess.com/Lichess app packages are blocked as Auto Play targets. Promotion moves are held back rather than guessing a promotion choice.

### Fixes
- Auto Play cancels when disabled, the board becomes uncertain or occluded, the tracked position changes, or the service stops. Failed tap dispatches are surfaced instead of being treated as completed moves.

### Improvements
- Accessibility remains optional for normal analysis. Auto Play requires both the enabled Accessibility service and the explicit floating-HUD toggle.

## v3.11

### New
- **DuckFusion Rust evidence gate:** Rust compares Vision 4.0 with the embedded ChessTal-RS CNN on the same fresh capture. ChessTal now returns per-square top-class probability and top-two margin; changed squares require both recognizers to agree and meet independent confidence thresholds. Empty-square classifications are checked like piece classifications.
- **Rust-first trusted-position boundary:** changed board positions must pass DuckFusion and three distinct fresh-frame confirmations before the existing game tracker can publish them to Stockfish.
- **Rust-first architecture:** recognition evidence fusion and changed-position validation live in the native Rust core; Kotlin remains the narrow Android capture, lifecycle, permission, and UI bridge.

### Changes
- ChessTal-RS is queried for each recognized live board observation. Its grid-detection score is kept separate from per-square CNN confidence; changed-square evidence uses actual class probability and margin, with explicit a8..h1 to board-index mapping.
- The same DuckFusion gate now protects both the floating Live Analyzer and the in-app Web Chess pipeline: opening sync, mid-game sync, alternate-orientation resync, force-sync samples, live observations, and automatic new-game resets all require trusted same-frame evidence before Stockfish can receive a new position.
- Overlay arrow-mask pixels are mapped to board squares before fusion. Arrow-obscured squares cannot count as ChessTal agreement; they need very high direct Vision confidence, otherwise the board remains UNKNOWN until a clean frame arrives.
- Changed-square confidence is checked against the currently trusted board. When ChessTal-RS is unavailable or its scan score is insufficient, DuckFusion uses a stricter primary-only confidence threshold.
- Every sync path—including first-board detection, automatic sync, force sync, alternate-orientation resync, and live moves—uses three distinct fresh captures with per-frame fusion before a changed position can reach Stockfish; the former two-frame fast path is removed.

### Fixes
- **Phantom-position containment:** recognizer disagreement, weak per-square class probability, ambiguous top-two margin, or a legal-continuation-only identity change is rejected as UNKNOWN. The last trusted position is retained and the rejected observation is not handed to Stockfish.
- Opening-book sync no longer invents 1.0 square confidences; Vision 4.0 must independently recognize the same opening position and provide real per-square confidence values before fusion can accept it.
- Stale/duplicate frame rejection and existing structural position checks remain in force.

### Improvements
- Preserve Stockfish 19 Lite/Full, Threads, Hash, Elo, Fast/Balanced/Maximum/Ultra, and all existing search resource profiles.
- Preserve the v3.10 overlay viewport/arrow geometry and anti-flicker on unchanged frames. Clear stale arrows and stop the old search immediately when a changed board is untrusted; clear old arrows again at trusted-position hand-off until matching Stockfish analysis arrives.
- The repository currently contains one ChessTal-RS model integration; no second independent ChessTal model was present to combine. The fusion interface is designed so an additional verified recognizer can be added without inventing a model or treating duplicate outputs as independent evidence.
- The earlier gate-only foundation has been superseded by the screen-tap execution path documented in v3.12. Auto Play remains blocked on the embedded browser, common browser packages, and known online chess app packages; it is intended for supported local chess apps.
- **Separate Debugging mode:** an optional Wireless ADB companion now has its own control-center entry beside Engine/Settings. It uses a locally encrypted ADB host key, a user-initiated Accessibility assistant scoped to the Android Settings pairing-code screen, Rust ADB-over-TLS pairing, and a detached loopback-only helper with authenticated status/stop IPC. The helper attempts to set its own oom_score_adj to -1000 and reports its actual value alongside the app PID's separately measured value; this never changes the normal app/service process. The feature remains optional and requires device-side pairing, helper-start, and OOM checks on the target Android build.

## v3.10

### New
- **Vision 4.0 foundation:** [ChessTal-RS](https://github.com/tuliovianna-lab/chesstal-rs) is included as a Rust path dependency under its MIT license. Its 13-class ONNX model is embedded at native compile time, so inference runs inside `libduckchess_core.so` rather than a separate Python process or runtime.
- **Pinned model delivery:** the build downloads the upstream model from a fixed ChessTal-RS commit and verifies its Git blob SHA-1 and exact size before compiling the native library.
- **Rust Deep Idle probe:** the lightweight 64×64 board-pattern scan now runs in Rust, with the Kotlin probe retained as a fallback.
- **Accessibility startup guidance:** an optional Window Awareness prompt explains the service and links to Android Accessibility Settings.

### Changes
- ChessTal is used as a secondary check on low-confidence recognition. It only increases confidence when its board placement agrees with DuckChess+'s existing recognition; it does not replace a conflicting result.
- Force Sync now rotates its HUD icon while a sync is active and returns it smoothly to rest when the sync lifecycle completes.
- Vision remains independent of Fast, Balanced, Maximum, and Ultra engine resource settings.

### Fixes
- The Deep Idle native probe validates input dimensions and pixel-array length before reading captured pixels.
- **Floating-arrow viewport mapping:** detected board bounds are projected from full-screen capture coordinates into the overlay Canvas using the View's measured on-screen origin. A shorter or inset overlay viewport no longer stretches the chessboard rectangle and shifts arrow endpoints.
- Repeated Force Sync taps do not restart an already-running HUD rotation.

### Improvements
- Keep the existing board recognition, legal-position checks, trusted-position handling, arrow alignment, and anti-flicker behavior as the baseline.
- Preserve existing arrow visibility policy; arrows are not configured to disappear immediately after a move.
- ChessTal's current CNN is a 13-class secondary recognizer, not a guarantee of recognizing every custom piece design. Broader theme support still requires measured classifier and out-of-distribution improvements.

## Download

- [Latest APK](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)
- [All releases](https://github.com/NullTax/DuckChessPlus/releases)
- Android 7.0+.

### APK size

The universal release package is approximately **100 MB** when it includes the pinned official stable Stockfish 19 Android ARM64 Universal native executable. The optional Full PR development engine is downloaded separately after the user chooses it, and is not bundled in the standard APK. This is not the size of the app's Kotlin/Rust code alone. Actual package size varies by build and packaging.

---

## New in v3.9

- **Stable trusted-arrow hand-off:** the last accepted arrow snapshot remains displayed in both the in-app board and floating overlay while a confirmed board position waits for its matching Stockfish update. A fresh analysis replaces the prior snapshot in one UI update instead of clearing the arrows first.
- **Unclear Protection session wake-up:** the compositor is nudged once when a verification session starts, not repeatedly for every frame received during the same active session.
- **Coalesced recovery sync:** duplicate automatic clean-sync requests share one pending capture baseline. A manual sync can still upgrade an in-progress automatic request.

## Changes in v3.9

- **Overlay-aware clean sync:** automatic and manual sync keep the HUD and arrow window mounted, visible, and touch-stable. Sync recognition excludes the retained arrow geometry through the current capture mask instead of hiding the overlay to obtain a clean frame.
- **Deep verification capture:** Unclear Protection's full-board recognizer now receives the same stable arrow mask as ordinary recognition, preventing visible DuckChess+ arrows from contaminating piece classification.

## Fixes in v3.9

- **Unclear Protection OFF boundary:** disabling the setting immediately clears the active Rust verification session, cancels its recovery watchdog state, and removes pending arrow-unsuppression callbacks. The unresolved-frame path no longer suppresses arrows before checking the setting.
- **Repeated verification refreshes:** active verification requests a compositor wake only on the transition into a session. Repeated active frames no longer trigger a refresh loop or repeatedly re-render the activation status.
- **Automatic sync flicker:** duplicate automatic sync requests no longer reset the post-request frame baseline or queue repeated hide/show cycles.
- **Successful verification re-arm:** Rust no longer enters the timeout-only trusted-board cooldown after a successful three-frame verification. This prevents a changed, verified position from being stuck waiting for the old board to return.
- **Transient arrow blanking:** invalid, pending, stale, and otherwise uncertain frames retain the last trusted arrows. The renderer no longer blanks them just because one frame is inconclusive.

## Improvements in v3.9

- **Pure stability policies and regression tests:** added tests for trusted-arrow retention, atomic replacement by fresh analysis, no-board clearing, automatic sync coalescing, manual sync upgrade, and one wake-up per verification session.
- **Stockfish unchanged:** no reductions to Threads, Hash, search limits, Elo handling, Maximum, Ultra, or engine resource profiles.

---

## New in v3.8

- **Optional unrestricted battery request:** settings can ask Android to exempt DuckChess+ from battery optimizations so background board-presence checks are less likely to be delayed. The user must approve the system request; declining does not disable Deep Idle.

## Changes in v3.8

- **Battery exemption status:** the settings control checks Android's current exemption state on resume and reports whether unrestricted battery usage is enabled.

## Fixes in v3.8

- **Battery request fallback:** if the direct system approval screen is unavailable, DuckChess+ opens Android's battery-optimization settings instead of failing silently.

## Improvements in v3.8

- **User-controlled background behavior:** the app explains the possible battery impact before opening system settings. No battery setting is changed automatically, and Stockfish search resources remain untouched.

## New in v3.7

- **Optional Accessibility window awareness:** an event-only Android AccessibilityService reports window-state transitions to the capture worker. It does not retrieve window contents, read text, perform gestures, or replace MediaProjection.
- **Rust/Kotlin Deep Idle wake-up:** a window transition bypasses the normal idle wait so the next available ImageReader frame receives the lightweight board-presence sentinel immediately. The one-second low-cost probe cadence remains the fallback when Accessibility is not enabled.

## Changes in v3.7

- **Viewport-relative floating arrows:** the full-screen floating renderer now maps capture-normalized board coordinates directly into its actual Canvas viewport instead of mixing physical-display coordinates with a separately located overlay window.
- **Constrained overlay window:** removed the floating arrow window's `FLAG_LAYOUT_NO_LIMITS` while retaining in-screen layout and display-cutout support, keeping its measured viewport aligned with the capture surface.

## Fixes in v3.7

- **Partial or clipped floating arrows:** the floating renderer now uses one coordinate space for the board rectangle and arrow endpoints, reducing clipping caused by display/window-origin disagreement. The in-app renderer is unchanged.
- **Malformed or closing capture planes:** the Deep Idle sentinel now validates the expected RGBA_8888 pixel and row strides and safely rejects invalidated or out-of-range buffers instead of letting those cases escape as capture-worker exceptions.

## Improvements in v3.7

- **Idle wake-up without opening DuckChess+:** when the optional Accessibility service is enabled, switching into a chess app prompts the next capture frame to be checked immediately; MediaProjection remains the only source of visual board pixels.
- **Permission minimization:** the Accessibility service listens only for window-state/window-list changes and has `canRetrieveWindowContent=false`. It is optional; core capture and board recognition continue to use MediaProjection. To enable the wake signal, open Android Settings → Accessibility → Downloaded apps/services → DuckChess+ Window Awareness (the exact menu wording varies by device).
- **Stockfish preserved:** engine resources, Threads, Hash, search behavior, Elo controls, Maximum/Ultra, and Unclear Protection behavior are unchanged. Deep Idle still uses a small sentinel before waking full board recognition.

---
## New in v3.6

- **Ultra-lightweight Deep Idle board sentinel:** while no board is synchronized, the service samples a 64×64 grid directly from the ImageReader RGBA plane. It checks only for a plausible alternating 8×8 square pattern; it does not decode a full Bitmap, allocate a full-screen pixel array, run the full Rust board locator, or recognize pieces unless a candidate is found.
- **Latest floating-arrow snapshot recovery:** the floating renderer now reapplies the shared latest board rectangle, orientation, evaluation, and suggestions whenever its window becomes visible again. Reattachment and visibility changes explicitly request a redraw.

## Changes in v3.6

- **Probe deadline follows real frames:** Rust and Kotlin advance the Deep Idle probe timestamp only after an actual ImageReader frame has been sampled. An empty ImageReader no longer consumes the probe deadline and can leave the service waiting without a fresh frame.
- **Candidate-only wake-up:** a positive sentinel result wakes the existing authoritative full-resolution board detector and normal verification pipeline. The sentinel never declares a chessboard recognized and never bypasses existing confidence or position checks.
- **Overlay publication ordering:** the floating view uses a main-thread monotonic revision watermark alongside the existing Kotlin engine-generation and FEN checks. Rust ledger rejections are logged for diagnosis but no longer silently block a current snapshot that passed those authoritative UI guards.

## Fixes in v3.6

- **Floating arrows missing despite in-app suggestions:** guarded current arrow snapshots are applied even if the native revision ledger reports a stale entry; older Kotlin callbacks remain rejected by generation, position, and rendered-revision checks.
- **Missed overlay redraws:** identical arrow snapshots now still request a frame, and the renderer invalidates after attachment or becoming visible instead of relying on a changed-data comparison to trigger painting.
- **Deep Idle staying asleep after an empty probe:** the idle deadline is no longer advanced before a frame is actually available, allowing a later ImageReader callback to wake the sentinel promptly.

## Improvements in v3.6

- **Low-allocation sentinel:** the board-presence scan reuses its small sample buffer and performs bounded coarse candidate checks. Four off-centre samples per square reduce interference from piece artwork at square centres.
- **Full analysis remains unchanged:** Stockfish search, evaluation, Threads, Hash, MultiPV, Elo handling, and Maximum/Ultra resource profiles are untouched. Unclear Protection remains independent and is not required for arrow publication.
- **Recognition safety preserved:** sentinel candidates must still pass the existing Rust/Kotlin full board locator and verification flow. No predictive piece tracking or excluded Rust architecture modules were added.

---

## New in v3.5

- **Unified Rust live-operation core:** merged the complete 977-line live-intelligence implementation and its regression tests directly into `rust/chess-core/src/lib.rs`. Board-presence freshness, deep-idle probe scheduling, unclear-verification entry gating, overlay revision ordering, and bounded runtime diagnostics now live alongside the existing Rust chess/vision core; the separate `live_intelligence.rs` source file has been removed.
- **Board-presence-gated Unclear Protection:** both Kotlin and Rust require a recently confirmed, valid chessboard before the eight-second verification mode can start. An empty screen, stale board rectangle, or unrelated app cannot independently trigger deep verification.
- **Deep idle without a chessboard:** while no board is synchronized, ImageReader buffers are drained without full bitmap decoding and board recognition runs only on a low-frequency one-second probe. Full-display pixel buffers, temporary bitmaps, and large overlay masks are released when the service enters deep idle.
- **Rust overlay revision ledger:** overlay publications are ordered by engine generation and revision sequence, with exact-position and orientation identity. Older queued analysis updates cannot replace newer arrow states.
- **Canonical arrow fallback:** Kotlin computes normalized arrow endpoints using the same board-orientation mapping as the renderer. Rust geometry is used only when it matches the canonical fallback, so native coordinate mismatches cannot suppress or misplace an arrow.
- **Stable manual HUD placement:** moving the floating HUD temporarily pauses capture reconciliation, and automatic board-overlap placement no longer overrides a position the user has manually chosen.
- **Temporary board-occlusion grace:** when a previously detected board is covered by Android system UI, the service pauses recognition without discarding the trusted position, probes every 250 ms, and returns to deep idle after 2.5 seconds if the board remains unavailable.

## Changes in v3.5

- **Conditional screen processing:** only the detected chessboard region is sent through piece recognition. Notification shade and Quick Settings pixels outside that region are excluded. If system UI temporarily obscures the board itself, DuckChess+ keeps the last trusted position, hides uncertain arrows, and probes for a valid board every 250 ms for up to 2.5 seconds; only then does it enter deep idle. The shade is never treated as an unclear chess position.
- **Bounded capture wakeups:** during HUD movement and the short compositor-settling window, new ImageReader buffers are drained without invoking bitmap decoding or board recognition. Idle callbacks likewise avoid waking the full frame-processing path between scheduled probes.
- **Rust diagnostics:** added counters for idle-dropped frames, board-presence transitions, accepted/rejected overlay revisions, and unclear-verification entries/timeouts.

## Fixes in v3.5

- **False Unclear Protection activation:** the Rust entry point now independently checks fresh board presence, while Kotlin requires a synchronized board, current detected geometry, and a recent positive presence confirmation.
- **No-board verification loops:** when a full-frame board re-detection fails, the service clears the live board state and enters deep idle instead of repeatedly invoking Unclear Protection against an empty or unrelated screen.
- **HUD disappearing during movement:** drag-generated screen changes no longer trigger clean-sync overlay hiding, and automatic overlap placement cannot snap the HUD away after a manual drag.
- **Stale arrow updates:** a Rust revision ledger rejects older engine generations and out-of-order updates before they reach the overlay.
- **Arrow coordinate mismatch:** incorrect native geometry falls back to tested Kotlin coordinates, with white/black orientation regression tests.

## Improvements in v3.5

- **Idle memory reduction:** full-frame pixel arrays and reusable capture bitmaps are released after the board disappears, while the small screen signature needed for low-frequency change detection is retained.
- **Native engine idle release:** after three seconds without a synchronized board (or while the device is locked / the host activity is foregrounded), the native Stockfish process is stopped and released, freeing its hash allocation. The next valid board relaunches the engine and reapplies the unchanged Threads/Hash profile.
- **Strength preserved:** Stockfish Threads, Hash, search depth, continuous-search behavior, Elo settings, and Maximum/Ultra resource profiles are unchanged. No recognition thresholds were reduced to achieve idle savings.
- **Rust scope stays focused:** no Adaptive Resource Manager or Recognition State Coordinator module was added. The new Rust work is limited to board presence, idle-state decisions, unclear-verification gating, overlay revision ordering, diagnostics, and tests.

## New in v3.4

- **Rust-powered Unclear Protection (ON by default):** a dedicated settings toggle controls an automatic deep-verification mode. When recognition becomes unclear, Rust starts an eight-second hard verification window, requires three distinct fresh full-board readings to agree, validates the complete 64-square position and orientation, and refuses low-confidence or structurally implausible boards.
- **Full-board deep scan:** while Unclear Protection is active, each fresh frame redetects the board boundary from the complete capture, ignores DuckChess+ overlay paint, evaluates both board orientations, rechecks all 64 squares, and runs legal-continuation validation. The intensive consensus and timeout state are owned by Rust; Android capture and overlay lifecycle remain in Kotlin.
- **Eight-second timeout and re-arm behavior:** if the board is still unclear at the deadline, verification stops, the last trusted position is retained, and uncertain arrows remain hidden. Protection then waits for three consistent, high-confidence full-board frames before it can activate for the next unclear event; the settings toggle itself remains ON.
- **Trusted visual-baseline tracking:** each accepted board thumbnail retains the arrow mask that was present when it was captured, allowing later comparisons to ignore both old and current DuckChess+ overlay paint without discarding underlying board-change evidence.

## Changes in v3.4

- **Overlay-aware movement detection:** thumbnail comparisons now exclude only the old and current overlay paint masks. Arrow-mask transitions are idempotent, and baseline refresh waits for the 115 ms redraw window plus completion of the three-fresh-frame old/new-mask transition.
- **Fresh-frame recovery:** pending, stale, invalid, rejected, missing-board-region, piece-hold, premove-settling, and consumed-frame exception paths now explicitly request fresh observations through one bounded recovery policy. The Unclear Protection deep scan is incremental across fresh capture frames and never blocks the ImageReader worker with a sleep loop.
- **Conservative baseline acceptance:** a chess-position result of unchanged can no longer replace the trusted thumbnail when the visible board still differs beyond the existing 1.25 visual-change threshold.

## Fixes in v3.4

- **Missed-move baseline loss:** the capture service no longer silently adopts a changed board image as its new baseline when recognition still reports the old chess position. It preserves the trusted baseline, keeps recognition active, and uses Unclear Protection's bounded full-board verification when enabled.
- **False board acceptance during ambiguity:** three independent full-board readings, dual-orientation recognition, Rust plausibility checks, and confidence gating are required before deep verification can release a candidate position. A timeout never promotes a partial or uncertain read.
- **Stale-arrow fail-open:** the 650 ms suppression timer no longer automatically reveals arrows from the previous position. It checks for unresolved observations and continues recovery instead.
- **Premove and piece-hold recovery:** unresolved visual mismatches are not cleared by a premove preview or an in-progress piece hold, and old arrows are not restored while a known mismatch remains latched.

## Improvements in v3.4

- **Capture-path diagnostics and bounded retries:** recovery logs identify why reconciliation was escalated, while compositor nudges are throttled to avoid an unbounded redraw loop.
- **Recognition and engine behavior preserved:** normal recognition thresholds, existing Rust observation confirmation rules, Stockfish strength/resource settings, and validated motion-tracking behavior remain unchanged. Deep verification adds its own whole-board confidence gate (at least 0.90 overall and at least 0.55 on every square). No new predictive piece-movement tracking was added.

## New in v3.3

- **Confidence-aware live confirmation:** Rust now permits two-frame confirmation for a clear ordinary transition that changes 2–4 squares, provided changed-square confidence is at least 0.93 and whole-board confidence is at least 0.90. Distinct-frame, monotonic timestamp, and 750 ms candidate-expiry protections remain active.
- **Bounded engine-stop recovery:** Added a dedicated 2.5-second stop-acknowledgement watchdog for native Stockfish and the WASM engine. If a superseded search fails to return `bestmove`, the stuck engine instance is torn down so the newest trusted position can proceed through normal engine recovery.

## Changes in v3.3

- **Single-owner UCI execution:** Native Stockfish startup/configuration, readiness handshakes, stream reads, response parsing, and searches run on the dedicated single-thread engine worker. Cancellation `stop` writes are serialized through the shared writer lock so a new board can interrupt a blocked search without creating a second reader. The synchronous engine entry point is private and rejects calls from outside that worker.
- **Non-blocking forced-reply premoves:** The live service and in-app analyzer no longer launch a separate 150 ms Stockfish search to calculate an optional premove when the opponent has only one legal reply. The current board's primary analysis keeps priority.

## Fixes in v3.3

- **Stuck continuous searches:** A search that keeps streaming information but does not acknowledge `stop` can no longer hold the engine queue indefinitely. The watchdog terminates only the same still-active native process/search generation with an outstanding `bestmove`.
- **Stale search recovery:** A superseded native request that fails during teardown is discarded instead of being treated as a fresh engine failure and starting unnecessary fallback/recovery work.
- **WASM stop stalls:** The WASM worker now applies the same bounded stop-acknowledgement window and resets a non-responsive engine.

## Improvements in v3.3

- **Faster live analysis updates:** Native and WASM streamed snapshots can publish at 40 ms intervals instead of 60 ms, while generation and exact-FEN checks still reject stale updates.
- **Conservative recognition behavior:** Single-square, low-confidence, and larger/ambiguous board changes retain three-frame confirmation. Existing recognition classification, legal reconciliation, orientation mapping, overlay capture masking, and motion-tracking behavior remain intact.
- **Strength preserved:** Maximum and Ultra keep their existing native Full engine, Threads/Hash resource profile, and unrestricted continuous search. No new predictive piece-movement tracking was added.

---

## New in v3.2

- **Native-only Full/Ultra behavior:** every explicit Full selection, including Maximum and Ultra, now remains native-only. A native launch or search failure no longer silently publishes WASM Lite moves; the HUD reports `NATIVE UNAVAILABLE`, and the latest trusted position remains eligible for bounded native relaunch.
- **Native recovery continuity:** retain the v3.1 Rust-owned retry schedule, stable per-process Threads/Hash profile, UCI EOF detection, process cleanup, and native readiness/search verification. Stable native Stockfish may still be used as a native-to-native recovery target when the optional PR engine fails.
- **Rust-batched overlay geometry:** Rust converts all visible move endpoints into normalized board coordinates in one JNI batch. Kotlin caches the result for drawing; Android Canvas remains responsible for actual rendering.
- **Overlay redraw coalescing:** unchanged board bounds and identical analysis/overlay snapshots no longer trigger redundant invalidations or repeated suggestion-list replacement.
- **Reusable board-capture pixels:** bitmap-based board location reuses a synchronized full-frame pixel buffer on the serialized vision worker, reducing per-frame allocation pressure without changing board-detection thresholds.
- **Recognition scope:** v3.2 does **not** add predictive piece-movement tracking. Existing validated recognition, legal-position reconciliation, fresh-frame checks, and trusted-state protections remain the regression baseline.
- **Rust-native vision bitboards:** occupancy-score ranking, occupied-square selection, two-army clustering, and white/black orientation mapping now execute together in one Rust call. The previous Kotlin implementation remains the compatibility fallback, with its thresholds and classification rules preserved.
- **Rust-native orientation evidence:** occupancy ranking, LAB-based army assignment, prototype classification, pawn-placement scoring, and back-rank evidence now run together in Rust using the existing thresholds and weights. Kotlin retains the matching fallback for devices without the native library.
- **Rust-native theme-profile scoring:** saved and built-in theme prototypes are compared against all 64 square signatures in Rust. A one-second positive/negative resolution cache avoids repeating the full profile sweep on every live capture when a board theme is unfamiliar; Kotlin retains the exact compatibility scorer.
- **Rust-native structural board repair:** impossible king counts, back-rank pawns, duplicate/missing kings, adjacent kings, excess pawns, and material overflow now use a Rust-first repair path. Kotlin retains the original repair implementation as a fallback.
- **Native repair distance completion:** when a board actually needs structural repair, Rust fills missing piece-class prototype distances using the correct visual orientation. Ordinary plausible boards skip this extra work entirely.
- **Rust-native last-move highlight detection:** the 64-square background sampling, parity medians, tint rejection, compatible-highlight tests, and single-square fallback now run in Rust. The original Kotlin implementation remains the fallback when native code is unavailable.
- **Contiguous vision signature reuse:** the recognition path now retains Rust's original flat 64-square signature buffer through native classification. Kotlin still receives per-square arrays for existing theme, repair, and temporal logic, but skips the second 64×2592-float flattening allocation and copy before classification.
- **Rust migration direction:** continue moving CPU-heavy recognition, board-state validation, engine supervision policy, and overlay geometry/state preparation into Rust in measured stages. Kotlin retains Android-only MediaProjection, ImageReader, WindowManager, lifecycle, and final View/Canvas responsibilities. Use batched snapshots rather than per-square JNI calls.
- **Rust-native overlay exclusion rasterizer:** Rust now builds the canonical board mask for arrow shafts, brilliant glows, arrowheads, marker badges, promotion badges, and premove outlines. Kotlin retains a matching fallback for JVM tests and devices without the native library.
- **Capture-safe premove rendering:** premove square indicators are thin perimeter outlines rather than translucent full-square fills, preserving the piece silhouette underneath them. Recognition excludes the outline and arrow paint while leaving most of each piece visible.
- **Old/new overlay transition protection:** when suggestions change, capture temporarily uses the union of the previous and next overlay masks for three fresh ImageReader frames before narrowing to the new mask. This guards against compositor frames that still contain the previous arrow set.
- **Capture diagnostics:** committed live-position diagnostics now include the percentage of canonical-board pixels excluded as DuckChess+ overlay paint.
- **Lower-allocation overlay drawing:** arrow endpoints remain Rust-batched and cached; Kotlin reuses its arrowhead Path and avoids per-arrow endpoint-array allocation during Canvas redraws.
- **Validation note:** native-only Full intentionally prefers an explicit unavailable state over misleading Lite suggestions. Fresh Rust tests, Kotlin tests, Android packaging, and real-device recovery/performance checks are still required before calling v3.2 device-validated.

---

## New in v3.1

- **Rust-owned native engine supervisor:** Rust now stores isolated per-engine retry state, calculates bounded exponential recovery delays, and reports retry eligibility and remaining cooldown through JNI. Kotlin continues to own Android process creation, UCI streams, and process lifecycle.
- **Adaptive Ultra/Maximum resource budget:** Rust calculates the native thread and Hash budget from Android-provided CPU count, available/total RAM, power-saver state, and thermal status. CPU and memory headroom are preserved for live recognition and the floating HUD.
- **Stable per-process engine configuration:** Native Threads and Hash are selected at startup and remain unchanged for that process lifetime. Ordinary board updates no longer trigger repeated Hash resizing and readiness waits that can stall continuous analysis.
- **More tolerant native startup:** The UCI startup and initial resource-readiness windows are longer. The app no longer tries to modify permissions on Android-managed native-library files and logs the executable path, size, ABI, SDK, and launch exception.
- **Reliable UCI failure detection:** Unexpected native output EOF is treated as a process/stream failure even if Android still reports the child process as alive. The continuous-search idle watchdog allows up to 120 seconds without UCI output before terminating a stalled process, avoiding premature termination during long searches. The HUD distinguishes launch, process-exit, handshake, and search failures instead of calling every fallback a launch failure.
- **Regression coverage:** Added Rust tests for isolated engine-recovery sessions, bounded backoff, and resource budgets under low-memory, power-saver, and thermal conditions.

## New in v3.0

- **Reusable live-capture bitmaps:** The MediaProjection frame path now reuses its padded RGBA decode bitmap and cropped target bitmap across frames. It validates the ImageReader row layout before copying and only rebuilds the surfaces when capture dimensions change, reducing repeated bitmap allocation and recycling during live play.
- **Latest-position engine scheduling:** The native/WASM analysis executor now holds only one queued request and always prioritizes the newest generation. Older queued positions are discarded instead of accumulating behind slow engine startup or recovery.
- **Rust-owned temporal piece tracking:** Rust now retains a per-session previous 64-square visual-signature baseline and compares it with each new frame inside the native core. It returns only uniquely matched source-to-destination motion hints; repeated-piece ambiguity is rejected. Service and in-app sessions use isolated tracker state that is cleared on teardown. Kotlin retains a compatibility fallback, and motion hints remain advisory rather than overriding visual evidence or legal game-state reconciliation.
- **Automatic native Full recovery:** After a Full process failure, the app temporarily uses Lite and schedules a retry of the same latest trusted FEN after the bounded cooldown. Newer positions cancel stale retries, and cached Lite analysis cannot bypass a pending Full retry.
- **Stronger UCI process supervision:** Critical native UCI writes are checked, unexpected process-stream termination is reported, and watchdog cleanup is tied to the exact process instance so an old timeout cannot destroy a replacement process.
- **Live latency diagnostics:** After a confirmed position commit, the floating HUD can show capture-frame age, bitmap-copy duration, recognition duration, and the number of intermediate frame sequences skipped before recognition. The values are measurements, not guaranteed display frame rates.
- **Capture-session diagnostics:** Android ending the MediaProjection session is now reported as a screen-capture-session stop, distinct from Stockfish engine failure; restarting monitoring may require granting screen-capture permission again.
- **Regression coverage added:** Added Kotlin tests for capture-plane layout/overflow validation, skipped-frame accounting and native retry timing, plus Rust tests for unique motion matches, repeated-piece ambiguity, board orientation, persistent baseline reset and per-session isolation.

## New in v2.19

- **Recoverable native Full crashes:** A failed Stockfish Full process no longer remains disabled until the user changes engine settings. The engine records failures, destroys the stale process, and retries after a bounded exponential cooldown (1, 2, 4, 8, 16, then 30 seconds) when a later fresh analysis request arrives.
- **No blocking retry sleeps:** Removed repeated five-second startup sleeps from the single engine worker. Each analysis request performs one bounded native launch check, allowing newer board positions to reach the worker without waiting through a ten-second retry sequence.
- **Stable-engine recovery:** A failed Full PR search still gets one immediate attempt to recover through the stable native Full executable. Subsequent failures enter the same cooldown/retry policy and retain the explicit Lite fallback.
- **Capture-loop diagnostics:** Frame-processing exceptions are no longer silently swallowed. They are logged with a three-second throttle while the capture loop continues scheduling frames and retains the last trusted position.
- **Android/Rust boundary:** Android MediaProjection, ImageReader, process creation and process lifecycle remain in Kotlin because they are Android framework responsibilities. Rust remains responsible for chess-state validation and native vision/tracking operations; this release focuses on making the Kotlin-to-native engine boundary recoverable rather than moving Android APIs into Rust.

## New in v2.18

- **Rust live-transition material guard:** The Rust core rejects a live board candidate that invents additional white or black material relative to the last trusted position. Normal moves preserve the mover's count, captures reduce the captured side's count, and promotions do not increase it. New-game reset detection remains a separate path. Kotlin fallback applies the same rule when native Rust is unavailable.
- **Faster internal board refresh cadence:** Reduced the normal live-recognition scheduling gap from 28 ms to 20 ms and urgent follow-up gap from 18 ms to 14 ms. ImageReader arrival still drives immediate serialized processing; these are scheduling targets, not guaranteed device frame rates.
- **Expanded Rust validation:** Added a dedicated JNI transition-validation operation and regression tests for phantom-piece rejection, ordinary movement, captures, and promotion-compatible material changes. Rejected observations now clear their pending confirmation candidate without resetting the monotonic frame watermark, so a rejected board must earn three fresh confirmations again.
- **Piece identity hints:** Motion matching now emits a source-to-destination hint only when the signature match is uniquely best from both the vacated and destination squares. Ambiguous repeated-piece matches are discarded instead of being used to influence legal continuation scoring.
- **Synchronization diagnostics:** Commit logs now include frame sequence, capture-to-commit age, recognition processing duration, motion-track count, and whether a legal visual correction was applied.
- **Strict live reconciliation:** Live piece-placement and occupancy/color reconciliation no longer accepts square-mismatch tolerance. Fuzzy or multi-ply candidates must still pass the independent confirmation gate, and the legal game-history tracker remains the final authority.
- **Force Sync button:** Manual Sync now cancels stale Stockfish analysis, hides the overlay while scanning, and requires three distinct consecutive frame captures to agree on the complete recognized board and orientation. It redetects the board region, reclassifies all 64 squares, validates the resulting position, tries legal game-history reconciliation first, then uses the explicit full-position resync path when necessary. Manual reconciliation requires an exact legal placement match before fallback resync. Both MediaProjection and in-app capture paths use the same tested consensus gate.
- **Safe failure behavior:** If a manual force sync cannot detect or reconcile the board, the previous trusted position is retained and Stockfish analysis is restarted for that position instead of silently replacing it with a partial or invalid read.
- **Visible action label:** The main screen and floating HUD now label the action **Force Sync**.

## New in v2.17

- **Predictive legal visual tracking:** Rust compares noisy board readings against legal one- and two-ply continuations from the last trusted position. It scores each candidate using per-square piece-class distances, occupancy/color masks, and motion hints. Exact legal observations are left unchanged; visually decisive contradictions are rejected rather than forced into a legal-looking board.
- **Special-move-aware position prediction:** Candidate generation uses the existing Rust legal move and position-state routines, preserving capture, castling, en passant, promotion, castling-rights, and en-passant-square behavior. The existing Kotlin game-state tracker remains the final commit authority and retains its lifted-piece/premove safeguards.
- **Three-way piece hypotheses:** Recognition now retains the three strongest available piece-class matches and their visual distance margins for each square. Rust can use that evidence to resolve an ambiguous label without replacing the complete visual classifier with move legality alone.
- **Changed-square classification reuse:** Rust caches a square's previous classification when its local visual signature, theme prototypes, orientation, occupancy/color state, and local mask still match. The board is still scanned every recognition pass; cached squares avoid repeating expensive prototype comparisons while changed squares are reclassified.
- **Motion-aware evidence:** A temporal signature tracker compares newly occupied or visually changed squares with recently vacated squares. Its top movement matches are supplemental hints for legal-position scoring, never standalone proof of a move.
- **Adaptive live processing:** A detected motion match, ambiguous changed square, or legal visual correction temporarily requests the existing faster follow-up recognition cadence. Stable boards return to the normal cadence, and Android ImageReader capture/lifecycle remains in Kotlin.
- **Rust-first tracking boundary:** Legal continuation search, candidate scoring, and per-square classification reuse run in the Rust core. Kotlin continues to own Android screen capture, service lifecycle, overlay rendering, and the established final game-state commit flow.

## New in v2.16

- **Three spaced native Full checks:** Full and Full PR now retry native startup up to three times, with five seconds between checks, to tolerate transient startup or extraction timing.
- **Reliable Lite fallback:** If native Full / Full PR still cannot start, the current analysis explicitly switches to Stockfish 19 Lite instead of attempting the optional Full WASM engine. The selected Full preference remains available for a later retry after the engine selection changes.
- **Stricter live board confirmation:** Changed board positions now require three distinct, fresh frames even when confidence is high. Rust and the Kotlin fallback use the same policy, reducing one-frame classification errors that can make pieces appear to jump to incorrect squares.
- **Tighter live position reconciliation:** Live observations now reconcile at most two legal plies per frame instead of searching four-ply jumps. Manual Sync retains its wider recovery search, while live tracking is less likely to accept an implausibly distant board transition.

## New in v2.15

- **Final frame no longer dropped:** A frame arriving inside the recognition gap is now kept and recognized when the gap ends. Previously it could be skipped until the screen changed again.
- **Stalled follow-up recovery:** While a confirmation check is pending on a static screen, a redraw is requested at most every 120 ms.
- **Ambiguous uncalibrated pieces:** Near-tied piece matches now score low confidence, so a change needs three frames instead of two.

## New in v2.14

- **Immediate capture-event processing:** ImageReader callbacks now process the newest available frame directly on the serialized capture worker instead of posting a second wakeup and then waiting for the 20–28 ms polling interval. The scheduled frame task remains as a watchdog when Android does not deliver a new buffer.
- **Faster movement recognition:** The live recognizer now targets a 28 ms interval during ordinary movement and 18 ms while a confirmation or recovery check is pending. The fallback watchdog is shortened to 20 ms during motion and 12 ms for follow-up checks. Existing fresh-frame, sequence/timestamp, changed-square confidence, and two-frame/three-frame confirmation rules are preserved.
- **More responsive engine streaming:** Live Stockfish analysis snapshots can now publish every 60 ms instead of 120 ms, while the position-generation and exact-FEN guards continue to discard stale results.
- **Reliable bundled Full detection:** The Engine panel validates the actual ARM64 Stockfish 19 package entry and separately checks whether Android has extracted a runnable copy into the read-only native-library directory. The build now requests legacy native-library extraction for both APK and App Bundle installs, so the ProcessBuilder executable is available in the Android-managed location.
- **Clearer Full fallback status:** The HUD distinguishes an executable Full binary, a Full binary present in the APK but not extracted by Android, a native launch failure, and a binary genuinely absent from the APK. Android 10+ does not allow this app to work around missing native extraction by executing a copy written into its private files directory. Downloaded Full WASM remains an optional fallback.
- **Native binary regression coverage:** Added JVM tests for the ARM64 ELF header validator, including wrong architecture, wrong ELF class/endianness, and truncated-header cases.

## New in v2.13

- **Unified Rust live-observation policy:** Changed-square comparison, orientation mapping, per-square confidence selection and the existing two-frame/three-frame confirmation decision now run together in the Rust live core. Fast, Balanced, Maximum and Ultra all use this same operation.
- **Shared full-strength resource profile:** Maximum and Ultra now use the same adaptive native thread and hash targets. Low-memory, free-memory, battery-saver and thermal safeguards remain active.
- **Universal recognition and live tracking:** All thinking levels share the same ImageReader-driven capture loop, Rust-backed vision extraction/classification, structural validation, fresh-frame checks, stale-observation rejection and legal-position reconciliation. Thinking levels continue to control search behavior rather than changing the board-recognition policy.
- **Rust policy regression tests:** Added coverage for low-confidence changed squares, orientation mapping, unchanged boards, and independent-frame confirmation.

## New in v2.12

- **Stable native engine baseline:** Replaced the bundled Stockfish development executable with the official stable Stockfish 19 Android ARM64 Universal release. The build downloads the official archive and verifies SHA-256 `ebb24051aa4a222b4daaf049b882ecf1163d370c128fe02316602643f4d5e426` before extracting the native executable.
- **Optional Full PR engine:** The development build is no longer the default or bundled native engine. Users can explicitly download the optional Full PR engine from the compact Engine panel. Its archive is pinned to SHA-256 `52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc` and verified before the ARM64 ELF executable is extracted into app-private storage. The selected PR engine falls back to stable Full if it is missing or fails to start.
- **Compact engine manager:** Added an Engine button beside Settings with concise Lite and Full entries. ARM64 devices show built-in Lite and stable Full; non-ARM64 devices show a right-aligned download icon for the Full WASM fallback until it is installed, then list `Full - Downloaded`. Full PR is ARM64-only and shows its own right-aligned download icon until verified and installed, then appears as `Full PR - Downloaded` in Settings.
- **On-demand setting explanations:** Replaced permanent explanatory paragraphs with circled question-mark controls beside settings. Thinking Time, Thinking Level, Engine, Teaching Elo, player side, suggested moves, board display, arrow opacity and opening choices keep their descriptions available in small popups.
- **Consistent vector icon system:** Replaced raw emoji symbols in the main screen, floating HUD, in-app browser, warnings, opening picker and live status messages with theme-tinted Android vector icons. Controls use consistent sizing, tinting, alignment and accessible descriptions.
- **WDL-aware evaluation:** Requests Stockfish's UCI win/draw/loss output where supported and maps expected score back to White's perspective. The evaluation bar can therefore use the engine's WDL estimate instead of relying only on the centipawn logistic approximation.
- **Quicker live analysis refresh:** Reduced streamed evaluation publication throttling from 250 ms to 120 ms. The existing request-generation and exact-position guards remain in place so updates from superseded positions are discarded.
- **Opponent move prediction:** While it is the opponent's turn, the HUD status can show the engine's current best move as a prediction, separately from the independently calculated player premove. The prediction is informational and is not committed as a board move.
- **Expanded Rust vision fallback:** Added a batched Rust RGB-to-luma JNI path and used it in the Kotlin signature-extraction fallback, reducing per-pixel Kotlin conversion work. The previous scalar conversion remains as a compatibility fallback.
- **Recognition baseline preserved:** The v2.11 independent-fresh-frame confirmation and board-recognition thresholds remain the live-sync baseline; this update does not weaken the confirmation gate.

## Changes in v2.12

- Native engine selection is now persisted as a separate stable/PR choice, so switching builds invalidates cached analysis and restarts the active native process.
- Optional Full PR downloads are restricted to ARM64 devices, capped in archive size, extracted from the expected tar member only, checked for ELF/AArch64 identity and marked non-writable after installation.
- Stockfish WDL parsing validates all three non-negative outcome counts and normalizes the expected score to White's point of view.
- The native and WASM UCI parsers accept the same WDL information format; engines that do not emit WDL retain the existing centipawn evaluation behavior.

## Fixes in v2.12

- Full PR startup failures during executable lookup, process launch or UCI readiness fall back to the packaged stable native Stockfish 19 engine.
- Engine switching now resets the active backend and analysis cache when either Lite/Full mode or stable/PR native build selection changes.
- Removed explanatory text that permanently occupied the settings screen while retaining the underlying help inside info popups.

## New in v2.11

- **Rust live-observation gate:** Board changes now require agreement across multiple distinct captured frames. The Rust gate uses a strictly increasing frame sequence and Android image timestamp, so replaying a cached bitmap cannot count as another confirmation.
- **Confidence-adaptive confirmation:** Clearer recognition results require two agreeing frames; lower-confidence results require three before the candidate reaches game-state reconciliation.
- **Per-square confidence:** Rust/Kotlin recognition returns a confidence value for each of the 64 squares. The minimum confidence among changed squares determines whether two or three independent frames are required; structurally repaired squares are treated as uncertain.
- **Single accepted-position pipeline:** The Rust temporal gate filters stale observations before the existing legal-move tracker processes them. Engine output continues to be guarded against superseded request generations and position FENs.

## Changes in v2.11

- **Frame-arrival-driven capture wakeups:** ImageReader notifications now wake the serialized capture loop promptly, coalescing bursts of callbacks while retaining a watchdog. The wakeup cadence is rate-limited to 28 ms normally and 20 ms while a confirmation is pending.
- **Faster motion recognition:** Active movement is recognized at a maximum 45 ms interval, reduced to 30 ms while confirming a changed position, replacing the previous fixed 120 ms motion-recognition throttle.
- **No duplicate cached-frame analysis:** Reused bitmaps remain available for visual baselines but are never counted as independent recognition observations. Duplicate frame sequences are rejected before expensive per-square vision processing.
- **Independent-frame recovery:** When a changed position is awaiting confirmation, the compositor is nudged to request another fresh capture instead of repeatedly analyzing the same cached frame.
- **Fixed live board synchronization inconsistencies:** Improved delayed, missed, and stale position updates during rapid moves, fast exchanges, captures, and consecutive moves by using prompt frame-arrival wakeups, faster fresh-frame recognition, duplicate-frame rejection, and independent-frame confirmation.


- **Fresh-frame-only clean sync:** A clean sync now waits for a frame acquired after the overlays were hidden. It no longer accepts the previous cached screenshot after an arbitrary timeout.
- **Monotonic capture metadata:** Each successfully decoded ImageReader image receives a strictly increasing sequence number and its capture timestamp. Reprocessing the same bitmap is not treated as a new observation.
- **Live diagnostics:** Internal logs record pending and confirmed board observations, frame sequence, and recognition confidence without adding verification-status sections to the app UI.

## Fixes in v2.11

- Prevents duplicate or out-of-order observations from confirming a changed board.
- Reduces transient piece-animation and single-frame misclassification commits by requiring independent frame agreement.
- Prevents a clean sync from silently restoring an outdated board from a cached image.
- Temporarily suppresses previous-position arrows while a changed board is being confirmed.
- Retains legal move reconciliation for ordinary moves, captures, castling, en passant, promotions, and missed intermediate frames; Kotlin continues to own Android capture, lifecycle, and UI integration while Rust owns the temporal observation gate.

## New in v2.10
- **Historical v2.10 native engine:** v2.10 used the official Stockfish development build `stockfish-dev-20261221-358d1948`, pinned to the official archive SHA-256 `52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc`. This was an upstream prerelease. v2.12 replaces the bundled native build with stable Stockfish 19 and keeps the development build only as the optional Full PR download. The non-ARM64 Full WASM fallback remains Stockfish 19.
- **Runtime engine identity:** The overlay reads the native engine's `id name` from its UCI handshake instead of assuming the executable's version from its filename.
- **Physical-memory-aware Ultra tuning:** Native hash sizing now uses Android's total and currently available physical RAM with explicit system/free-memory reserves, rather than using the app's Java heap memory class as a proxy for device RAM.

- **Live engine identity in the overlay:** The HUD reports the backend that actually started, including the native engine name read from its UCI handshake: Stockfish development build on ARM64, Stockfish 19 Full WASM, Stockfish 19 Lite WASM, or the tactical fallback. Native status includes the configured thread and hash profile.
- **Player-side quick control:** The overlay settings now offer Auto, White, and Black directly, without leaving the live board.
- **Mobile-tuned deep search:** Maximum and Ultra now have separate native CPU and hash budgets, with Ultra receiving the stronger cool-device profile.

## Changes in v2.10

- **Maximum CPU profile:** Uses up to 75% of reported logical processors, preserving more CPU headroom for capture, recognition and the Android UI.
- **Ultra CPU profile:** Uses all reported logical processors, capped at 16, while thermal and battery conditions permit.
- **Adaptive native hash:** Maximum targets 20% and Ultra 42% of physical RAM, constrained by currently available RAM, explicit system/free-memory reserves, thermal/battery limits, 64 MB sizing buckets and a 1,024 MB ceiling. This avoids treating the Java heap memory-class value as the native engine's total RAM budget.
- **Dynamic resource safeguards:** Low-RAM devices, battery saver and Android thermal status reduce the CPU/hash budget. Resource settings are recalculated when a new board search starts.
- **Single principal variation:** Maximum and Ultra retain MultiPV 1 so search effort stays focused on the top line.
- **WASM fallback limits:** Full/Lite WebAssembly remains single-threaded with a 128 MB maximum hash; its hash table is retained between positions and resized only when the profile changes.

## Fixes in v2.10

- **Accurate engine reporting:** The overlay no longer relies only on the saved Lite/Full preference. It reports the backend selected after engine startup, including when native Full fails and the app falls back to WASM or the tactical analyzer.
- **Overlay side override:** Auto / White / Black can now be changed from the floating HUD's quick settings.

## Improvements and extra behavior in v2.10

- Ultra reaches the device's reported CPU-core limit on cool, non-power-save devices instead of sharing Maximum's thread count.
- WebAssembly hash settings are cached so consecutive live positions do not repeatedly resize the table and discard useful transposition data.
- Maximum leaves additional CPU headroom for simultaneous screen recognition and overlay drawing.
- Elevated thermal status and battery saver lower the requested workload to help avoid sustained thermal pressure. Android exposes thermal status through the [PowerManager thermal APIs](https://developer.android.com/reference/android/os/PowerManager#getCurrentThermalStatus()).
- The overlay displays the active backend and native thread/hash configuration alongside the live depth/evaluation status.
- Live capture polls at approximately 35 ms and performs bounded recognition during active piece movement (at most once every 120 ms), then continues checking settled frames.
- Every live recognition result passes the Rust-backed structural position validator and occupied-square consistency check before it can advance the tracked game; invalid reads trigger a follow-up read and suppress stale arrows.

---

## New in v2.9

- **Full-strength search selection:** Maximum and Ultra now prefer the pinned official Stockfish development engine on ARM64, even when the saved engine selector is set to Lite. If native execution is unavailable, the WebView fallback also prefers the Full WASM package when it has been installed.
- **Live search on both turns:** Maximum and Ultra continuously analyze the current position whether White or Black is to move. The HUD continues updating depth and evaluation while waiting for the opponent, and retains only a separately validated premove instead of displaying the opponent's best move as yours.
- **Expanded Rust vision path:** Added batched native sRGB-to-CIE-LAB conversion and native material-conservation repair to the existing hybrid recognition pipeline.
- **Fused Rust position assessment:** Added a single JNI operation that returns both attack maps and the structural plausibility result for a board.

## Changes in v2.9

- **Maximum and Ultra CPU profile:** Both request up to all logical processors reported by Android, capped at 16. The actual performance still depends on device scheduling, cooling, and thermal limits.
- **Adaptive native hash:** Maximum targets 55% of the Android memory-class value; Ultra targets 70%. The selected value is bounded by a reserve-aware ceiling and a 1,024 MB maximum. This is an allocation request, not a guarantee that the OS can keep the entire table resident.
- **Best-line search:** Maximum and Ultra use `MultiPV = 1`, leaving the engine's search resources focused on the principal variation.
- **Persistent search state:** Threads and Hash are only reconfigured when the selected profile changes. Reapplying Hash for every newly recognized position is avoided so Stockfish can retain useful transposition-table data between searches.
- **Unlimited live analysis:** Continuous UCI searches have no fixed 24-hour cutoff. They stop when a newer position/settings request or an explicit service stop supersedes them. A 45-second no-output watchdog remains as an emergency recovery guard for a stalled engine.

## Fixes in v2.9

- **Opponent-turn live updates:** Maximum and Ultra no longer discard intermediate analysis while waiting for the opponent. Evaluation and depth continue updating; any displayed premove is kept separate and is never inferred from the opponent's candidate move.
- **Full fallback selection:** The WebView engine now honors the Full-engine preference requested by Maximum and Ultra and uses the downloaded Full WASM files when available.
- **Avoid repeated hash resets:** Unchanged CPU/hash settings are not resent for every new board position, avoiding unnecessary transposition-table resizing and lost search reuse.

## Improvements and extra behavior in v2.9

- Both sides of the same live game receive continuous, streaming analysis in Maximum and Ultra.
- A new trusted board position replaces the previous search; stale output from an old position remains guarded by the request-generation and FEN checks.
- Rust now performs bulk CIE-LAB conversion for the canonical board image in one JNI call, with the original Kotlin lookup-table converter retained as a fallback.
- Rust now performs the constrained army-material repair used when a visual misclassification creates impossible piece counts. Kotlin retains its original repair path when the native library is unavailable.
- Rust now combines White and Black attack-map generation with the structural board-plausibility result, reducing repeated JNI calls for a single `ChessPosition`.
- Native recognition and chess-position functions remain optional accelerators; Kotlin fallback and the Stockfish search engine remain in place.

---
## New in v2.8

- **Continuous-search reliability safeguards:** Added native and WASM inactivity detection for Maximum and Ultra continuous analysis.
- **Board-recognition safety gate:** Added structural validation before a newly recognized board position can modify the tracked game.
- **Separate Maximum and Ultra resource profiles:** Maximum now uses a lower adaptive native hash budget to leave more memory headroom, while Ultra retains the larger adaptive budget.

## Changes in v2.8

- **Maximum native hash:** Changed to one-third of Android's reported memory class, clamped to 96–512 MB. Maximum retains up to 8 native threads.
- **Ultra native hash:** Uses half of Android's reported memory class, clamped to 128–878 MB. Ultra retains up to 12 native threads.
- **Latest-request priority:** Analysis requests waiting in the executor queue are cleared before the newest request is submitted, preventing outdated board positions from accumulating behind a continuous search.
- **Conservative idle timeout:** Continuous native and WASM search inactivity is checked against a 45-second threshold. This is a watchdog threshold, not a target thinking time or a limit on normal deep search.

## Fixes in v2.8

- **Stop-before-go race:** Added a generation check immediately after issuing `go` in both native and WASM search paths. If a newer request arrived during search startup, the just-started search is stopped instead of being left running.
- **Silent native search:** Added a watchdog that tears down a native Stockfish process if its continuous UCI output goes silent, preventing a reader/worker from remaining blocked indefinitely.
- **Silent WASM search:** Added matching inactivity detection; a WASM engine that stops producing events now triggers the engine recovery/error path instead of silently waiting through the continuous-search ceiling.
- **Incomplete continuous results:** A continuous search is no longer accepted as a clean completed result unless it receives the expected `bestmove` after being stopped.
- **Invalid recognition frames:** Invalid FEN or structurally implausible recognized piece counts are rejected before reconciliation. The last trusted game state is preserved when a frame is uncertain.
- **Manual sync feedback:** When a manually requested sync produces an invalid/uncertain board position, the app reports that recognition is uncertain instead of replacing the tracked position.

## Improvements and extra behavior in v2.8

- Maximum and Ultra retain continuous UCI analysis and live search updates while the engine is active.
- A newly submitted position/settings request takes priority over stale queued analysis work.
- The native inactivity watchdog cancels its scheduled guard when fresh UCI output arrives and when the search exits.
- The WASM inactivity check monitors engine event activity while polling.
- The recognition plausibility gate runs before game reconciliation, reducing the chance that an ambiguous visual frame changes the tracked game.
- Maximum and Ultra now have distinct native hash budgets instead of sharing the same upper ceiling.

---

## New in v2.7

- **Stockfish Lite / Full selector:** Lite uses the Stockfish.js 19 WebAssembly engine; Full uses the pinned official Stockfish development ARM64 Universal native executable on ARM64. A Stockfish 19 Full WASM fallback is used if native ARM64 execution is unavailable.
- **Four thinking levels:** Fast, Balanced, Maximum, and Ultra.
- **Ultra mode:** Added as the highest unrestricted analysis level, with continuous search, up to 12 native threads, and an adaptive native hash ceiling of 878 MB.
- **Rust hybrid core:** Added a Rust library with JNI integration for board plausibility validation, movement geometry checks, and bitboard attack maps.
- **Manual Android CI:** Build workflow changed to manual dispatch so ordinary pushes do not automatically trigger costly Android builds.
- **Persistent signing support with test fallback:** CI can use configured persistent signing secrets, or generate a temporary test key when persistent secrets are absent.
- **Player-side override:** Added Auto / I'm White / I'm Black selection and persistence, plus a HUD indicator showing the resolved side and whether it was auto-detected or manually selected.

## Changes in v2.7

- **English UI:** Translated the app interface from Vietnamese to English.
- **Engine upgrade:** Replaced the older Stockfish.js integration with Stockfish 19 while preserving the UCI analysis workflow and the ability to use a lightweight WASM engine.
- **Strength control:** Updated the Teaching Elo slider to approximately 200–3200. The 3200 endpoint is a UI handicap setting, not a certified or guaranteed real-world engine rating.
- **Thinking-level behavior:** Fast uses short, lightweight searches; Balanced uses configured thinking time and candidate count; Maximum and Ultra use continuous unrestricted search instead of a fixed short timer.
- **Maximum mode (v2.7 profile):** Continuous search with up to 8 native threads and an adaptive hash budget based on one-quarter of Android's reported memory class, clamped to 64–256 MB.
- **Ultra mode (v2.7 profile):** Continuous search with up to 12 native threads and an adaptive native hash budget based on half of Android's reported memory class, clamped to 128–878 MB.
- **Resource limits:** Native hash was adaptive and capped at 878 MB; WASM hash was capped at 128 MB and remained single-threaded.
- **Focused deep-search output:** Maximum and Ultra use one principal variation; other supported multi-line modes can show multiple candidate lines/arrows.
- **Repository:** Moved ongoing Android development into the dedicated [NullTax/DuckChessPlus](https://github.com/NullTax/DuckChessPlus) repository on `main`.

## Fixes in v2.7

- Corrected cases where White/Black orientation or mid-game synchronization caused the wrong side to be treated as the player.
- Added manual side selection for cases where automatic side detection is wrong or ambiguous.
- Improved board tracking for portrait layouts and pages where the board shifts while scrolling.
- Addressed Lichess board recognition for olive-green move highlights and castling.
- Fixed the analyzer becoming stuck on “Waiting for opponent” after captures.
- Reduced false piece recognition caused by king-crown artwork and red check-border effects in low-piece endgames.
- Added recognition/display handling for promotion to Queen, Knight, Rook, or Bishop, including promotion labels in move arrows and the HUD.
- Added native Stockfish architecture and pinned SHA-256 verification checks to prevent an incorrect or corrupted engine binary from silently being packaged.
- Updated CI signing behavior to support persistent credentials or a temporary test key. APKs signed with different keys are not mutually update-compatible.

## Improvements and extra behavior in v2.7

- Added continuous UCI search for Maximum and Ultra. Search information can stream into the HUD while the engine is still thinking, including updated evaluation, depth, suggested move, and best-move arrow.
- A newly recognized board position stops the previous continuous search and starts analysis for the new position, preventing stale analysis from being treated as current.
- Added Rust-side validation for board size and piece symbols, exactly one king per side, piece/pawn count limits, pawn-rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Added Rust movement-geometry checks for knight, bishop, rook, queen, pawn, and king movement, including sliding-piece obstruction.
- Added cached Rust bitboard attack maps for pawn, knight, king, bishop, rook, and queen attacks, with Kotlin fallback if the native library is unavailable.
- Added Rust build targets for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
- Added a 64-position LRU analysis cache and reduced repeated image-buffer allocations to reduce repeated work.
- Added verification of the downloaded Stockfish archive and extracted executable using pinned SHA-256 values.
- Hardened the embedded web experience with HTTPS-only navigation, Android network security configuration, backup/data-extraction restrictions, secure-window protection, WASM origin/content-security isolation, and session-clearing controls.

## v2.7 thinking levels and Elo

The Teaching Elo slider and thinking level are separate controls. The slider is a strength handicap for supported modes; it does not certify a real-world Elo rating.

| Level | Behavior | v2.7 resource profile |
| :--- | :--- | :--- |
| **Fast** | Short player-turn search (about 200 ms), one principal variation | 1 native thread, 16 MB hash |
| **Balanced** | Uses configured thinking time and candidate count | Moderate CPU/hash allocation |
| **Maximum** | Continuous unrestricted search on the player's turn; one principal variation | Up to 8 native threads; adaptive native hash 64–256 MB |
| **Ultra** | Continuous unrestricted search on the player's turn; one principal variation | Up to 12 native threads; adaptive native hash 128–878 MB |

The **3200** slider endpoint is a UI strength setting, not a claim that the engine is rated 3200 Elo. Maximum and Ultra remove the Teaching Elo handicap and request unrestricted search. WASM is single-threaded and capped at 128 MB. On supported ARM64 devices, Maximum and Ultra prefer the native Full engine; on other devices, capability depends on whether the Full WASM fallback is installed. Deep continuous analysis can increase battery use and device temperature, and thermal throttling can reduce sustained performance.

---

---

# Technical details

## Stockfish 19 integration

- Lite Stockfish.js 19 WASM is downloaded during Gradle `preBuild`.
- Full mode downloads the official Stockfish 19 WASM engine on demand; the native ARM64 executable used by Maximum and Ultra is documented separately below.
- Full native executable path: `app/src/main/jniLibs/arm64-v8a/libstockfish.so`.
- Full native mode launches the executable on ARM64; supported non-ARM64 configurations use the WASM fallback.
- Pinned SHA-256:
  - Archive: `ebb24051aa4a222b4daaf049b882ecf1163d370c128fe02316602643f4d5e426`
  - Executable: `ffd8fc2004d3d19f9fdab95d84c92709aea92e8d3af405eda0b281b23cf1daf8`
- `extractNativeLibs=true` and `useLegacyPackaging=true` are used for native executable packaging.


## Native development engine used by v2.10

- ARM64 Maximum and Ultra use the official immutable prerelease `stockfish-dev-20261221-358d1948` from the [official Stockfish release](https://github.com/official-stockfish/Stockfish/releases/tag/stockfish-dev-20261221-358d1948).
- The Android ARM64 Universal archive is pinned by SHA-256 in `app/build.gradle`; CI verifies the packaged executable matches the extracted binary and checks its AArch64 ELF architecture.
- The app reads the engine's UCI `id name` line and displays the actual native build identity in the overlay.
- This upstream build is a prerelease and may contain bugs. Non-ARM64 Full WASM fallback remains on Stockfish 19.
- Ultra uses up to 16 reported logical processors and physical-RAM-aware hash sizing, capped at 1,024 MB and reduced when Android reports memory pressure, battery saver, or thermal pressure.
## Rust Core

The **Rust Core** is DuckChess+'s native computation, chess-state, recognition-decision, and live-engine coordination layer. Its implementation is centered in `rust/chess-core/src/lib.rs`, is compiled as `libduckchess_core.so`, and is exposed to the Android app through JNI. It is not merely a collection of optional helper functions: Rust is the authoritative owner of the trusted live chess position and the main decision policies that decide which observations, engine results, move classifications, and overlay updates are current.

The Android application still uses Kotlin where Android platform APIs and presentation require it. Kotlin owns the Android service lifecycle, MediaProjection and ImageReader capture APIs, the UI and HUD, overlay-window drawing, settings screens, Storage Access Framework folder selection, and the WebView-based WASM compatibility adapter. Those components pass captured frames, commands, and display-ready results across the JNI boundary. Chess-state decisions and native analysis coordination are handled by the Rust Core.

### 1. Authoritative board state and synchronization

- **StateOwner:** stores the current trusted chess position, its FEN representation, orientation, and board generation. It is the single authoritative board owner used by the live pipeline.
- **Capture tickets and generations:** each frame is associated with session/capture generation and ordering information. Rust checks that ticket before accepting a position update. A recognition result that has become stale while inference was running cannot overwrite a newer board.
- **Rust Immediate Board Synchronization (RIBS):** accepted board observations publish into the trusted state immediately when they pass the current validation gates. A changed trusted position invalidates analysis requests and overlay results belonging to the previous generation.
- **Force Sync:** an explicit synchronization request advances the capture generation and marks synchronization pending. Frames already being processed under the old generation are therefore prevented from committing afterward.
- **DuckFusion separation:** DuckFusion remains an independent evidence-correction layer that works across thinking levels. It can propose a correction from fresh, agreeing recognition evidence, while StateOwner verifies that the proposal still matches the current session, generation, and expected trusted position. DuckFusion does not replace StateOwner or serialize ordinary moves behind a correction pass.

### 2. Live board recognition and visual processing

Rust provides the main recognition computation used by the live pipeline, including board localization and tracked-geometry validation, square extraction and classification support, color/visual feature processing, piece-motion evidence, highlighted-square detection, legal visual-position selection, board-repair constraints, and orientation evidence.

The recognition path includes:

- **Reusable per-session workspaces:** vision scratch data and cache state are scoped to the active session to reduce unnecessary cross-session contention.
- **Tracked board geometry:** a previously located board region can be verified and reused where its dimensions and sampled visual structure remain compatible. Periodic full localization preserves a route back to a fresh board search.
- **V-Caching:** exact square-image data can be reused only when cache metadata matches. Model and preprocessing versions, crop dimensions, sampled fingerprints, and exact pixel bytes protect against reusing a classification for visually different input.
- **Multi-variant square cache:** up to eight exact crop variants per visual square are retained within a global 32 MiB budget. Confidence-aware eviction protects repeatedly reused, high-confidence entries. Periodic fresh recognition batches eight spread-out squares while preserving a 60-scan refresh cycle for every square.
- **Adaptive Piece Rendering (APR):** a bounded secondary-recognizer enhancement path processes uncertain square crops. It transforms temporary crop data; it does not draw synthetic pieces onto or alter the captured source frame.
- **DuckFusion evidence:** the correction layer consumes ordinary fresh Live Vision observations, with generation and position validation before a proposed correction is committed.
- **Overlay recognition masks:** Rust calculates arrow geometry and masks for overlay elements so suggestion arrows and move-quality symbols are less likely to be interpreted as chessboard pixels. Kotlin remains responsible for rendering the overlay window.

### 3. Chess positions, legal moves, and rule-aware utilities

The Rust Core provides the position operations needed to keep recognition, move interpretation, opening lookup, and engine input consistent:

- FEN parsing and serialization, including side to move, castling availability, en-passant state, and move counters.
- Position-key construction and validation for trusted board states and cached opening lookups.
- Chess-position plausibility and validity checks, including king counts, material/pawn constraints, pawn-rank restrictions, promotion feasibility, and king adjacency rules.
- Legal-move generation and movement geometry for pawns, knights, bishops, rooks, queens, and kings, including sliding-piece obstruction.
- Check detection and reusable bitboard attack maps.
- SAN generation and UCI move application, including promotion and special-move state.
- Perft and special-move regression coverage for validating move-generation behavior.

These utilities support position correctness and data consistency. They do not mean that the Rust Core replaces Stockfish's primary search engine.

### 4. Opening catalogue and opening guidance

Opening data and lookup policy are owned by Rust. The Core stores the opening catalogue, builds reusable position indexes, replays candidate lines from their starting positions, and checks that a suggested book move is legal in the current position. Opening classification and opening-specific guidance—including the Alien Gambit guidance path—are also evaluated natively. Kotlin receives the resolved result for display instead of maintaining a competing opening-decision implementation.

### 5. Engine request coordination and native Stockfish control

Rust owns the decision state around live engine work:

- Starts and invalidates engine-request generations and rejects results that do not match the active request, board generation, and exact position.
- Selects the engine backend and computes the native resource profile for the current thinking level and device constraints.
- Determines the requested search profile, visible candidate count, accepted-position status, and live player-move ownership.
- Coordinates native Full Stockfish process startup, UCI command transport, option configuration, search state, stop requests, stop acknowledgement, and process teardown.
- Parses native UCI information, including evaluation, principal-variation data, search depth, nodes, NPS, hash occupancy, tablebase hits, elapsed time, and reported WDL metrics. Parsed candidate lines are validated against the current position before publication.
- Uses a bounded stop-acknowledgement watchdog so a native process that does not stop can be reset instead of leaving a superseded search in control of later work.

The external Stockfish executable remains Stockfish. Rust manages the native process and communication with it; it does not rewrite or replace Stockfish's engine code. The WebView/WASM path remains an Android compatibility adapter, while Rust continues to own the shared request and result-validity rules.

### 6. Tactical fallback and move-quality policy

When the tactical fallback is needed, Rust can run its own bounded legal-move search using evaluation, move ordering, negamax, and quiescence. It handles check evasions and terminal/drawn positions and returns candidates in the same general data flow used by the app. This fallback is separate from, and does not claim to match, Stockfish's strength.

Rust also owns candidate classification and played-move quality logic, including the decisions about whether a pending grade should start, survive an opponent reply, be replaced by a newer move, or be discarded after a position correction. Kotlin presents the resulting category and symbols; it does not maintain a second authoritative chess-quality state.

### 7. Scheduling, workers, and bounded data flow

The Core contains the live scheduler and workload state used by the recognition and engine pipeline. DuckIdler can reduce expensive work when no board is present or when a validated checkmate-idle state is active. Search requests, move-quality work, and frame results use bounded or latest-only handoffs where appropriate so old work does not accumulate ahead of current board state.

On the Android side, MediaProjection and ImageReader callbacks copy the newest available frame into a replaceable pending slot. A dedicated analysis worker consumes a stable frame snapshot and invokes the Rust pipeline. If another frame arrives while analysis is running, the pending slot is replaced with the newer frame instead of creating an unbounded queue. Capture can restart without destroying the long-lived analysis consumer. During shutdown, pipeline and Stockfish cleanup is serialized behind active frame processing to avoid tearing down native state while it is still in use.

### 8. JNI boundary and platform responsibilities

JNI is the narrow boundary between the Android application and the Rust Core. Kotlin validates basic Android-facing arguments, passes frame buffers and commands, and converts native results into objects for UI display. It does not own the authoritative live board generation or duplicate the native decision policies.

Android-specific work stays in Kotlin because it depends on Android framework services and UI facilities: screen-capture consent and lifecycle, ImageReader access, foreground-service behavior, overlay permissions and drawing, app settings, user-selected storage permissions, WebView execution, and user-facing messages. This division keeps platform integration in the Android layer while keeping chess rules, trusted state, recognition decisions, and native engine coordination centralized in Rust.

### What the Rust Core is—and is not

The Rust Core is DuckChess+'s central native chess and live-analysis system: it owns trusted board state, validates live observations, provides rule-aware position operations, processes recognition evidence, manages caches, selects and coordinates engine work, controls the native Stockfish process, and rejects stale outputs.

It is **not** a replacement Stockfish engine, an Android UI framework, or a claim that every Android-specific operation is written in Rust. Stockfish remains the primary engine for full-strength chess analysis; Rust supplies the native application logic around it plus a separate tactical fallback. Kotlin remains the Android platform and presentation layer, connected to the Core through JNI.


## Inherited project functionality

The original DuckChess/Android project already contained chessboard recognition and overlay/analyzer functionality before our Stockfish 19 and DuckChess+ changes. Existing functionality that we retained or worked around should not be read as a feature we originally created. Examples include the general floating-overlay concept, chessboard display/recognition foundations, and pre-existing opening or move-display content. Individual recognition and synchronization fixes are recorded under the version where we changed them.

## Build

Requirements: JDK 17–21, Android SDK (compile SDK 35), and the Rust/Android NDK toolchain required by Gradle.

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease

cd rust/chess-core
cargo test
```

[Open the manual Build workflow](https://github.com/NullTax/DuckChessPlus/actions/workflows/build.yml). The workflow runs Rust and Android checks, prepares the configured persistent signing key (or a temporary test key if secrets are not configured), builds the non-debuggable release variant, verifies the APK signature and packaged native libraries, and uploads `DuckChessPlus-v5.1-release-signed-apk` as a 14-day artifact. A temporary test key is not update-compatible with builds signed by a different key.

## Signing and security

- Do not commit keystores, passwords, signing properties, or private signing credentials.
- Persistent signing secrets are supported by CI; temporary keys are for test builds only.
- APKs signed with different keys are not mutually update-compatible.
- The embedded web experience uses HTTPS navigation, network security configuration, backup/data-extraction restrictions, secure-window protections, and session controls.
- The Stockfish WASM runtime uses origin/content-security isolation.

## Credits and licensing

- [Original DuckChess project](https://github.com/duckconvitt/duckchess).
- [Android source lineage](https://github.com/NullTax/duckchess-android).
- [Stockfish](https://stockfishchess.org/) and [official Stockfish 19 Android ARM64 Universal release](https://github.com/official-stockfish/Stockfish/releases/tag/sf_19), GNU GPL v3.0.
- [Stockfish.js](https://github.com/nmrugg/stockfish.js), used for Lite and WASM compatibility. See the bundled license notice and upstream terms.

DuckChess+ is an independent community adaptation and is not an official Stockfish or Chess.com product.
