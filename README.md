<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="DuckChess+ logo" width="96" />

# DuckChess+ — Android Live Analyzer

**Android chessboard recognition and live Stockfish analysis.**

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android)
![Language](https://img.shields.io/badge/Language-Kotlin%20%2B%20Rust-7F52FF?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%20%2F%20Full-black?style=flat-square)
![Current version](https://img.shields.io/badge/Current-v4.0-blue?style=flat-square)

</div>

> Original project credit: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Android source lineage: [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).
>
> **Project note:** DuckChess+ is a new, actively evolving community project. Expect bugs, occasional board-recognition mistakes, device-specific performance differences, and unfinished edges. Check that the recognized board matches the actual position before relying on an analysis suggestion.


## v4.0

### New

- **DuckChess+ v4.0 release:** consolidates the project's complete feature history and major architectural evolution under one release identity.
- **Major Rust live-core rewrite:** moves the performance-critical live-analysis, recognition-state, scheduling, and result-freshness decisions into Rust, with Android-specific responsibilities retained in Kotlin.
- **Rust-owned live Stockfish flow:** unified scheduling, position deduplication, latest-generation prioritization, cancellation of obsolete searches, and stale-result rejection.
- **Vision 4.0 performance architecture:** fast native board localization/cropping, predictive board tracking, bounded square-classification caching, periodic full-recognition refreshes, batched CNN inference, and reusable capture/JNI/image/overlay buffers.
- **Expanded native diagnostics:** timing and cache metrics for capture conversion, JNI copies, localization, image preparation, overlay cleanup, CNN classification, and total native processing.
- **Continuous live recognition improvements:** designed to keep board state current through rapid consecutive moves while preventing older verification from overwriting newer state.
- **Stockfish 19 Full/Lite support and four thinking profiles:** Fast, Balanced, Maximum, and Ultra, with separate engine/resource handling.
- **Maximum and Ultra live-analysis profiles:** high-resource, continuously searching modes with the configured native memory allocation and stronger search settings.
- **Accessibility Tap Controller:** optional Auto Play sends two ordinary screen taps (source square, then destination square) using the detected board rectangle, board orientation, and full-display dimensions. The floating HUD exposes an opt-in toggle; Auto Play is disabled by default.
- **Vision-verified execution path:** Accessibility only dispatches taps. MediaProjection, Vision 4.0, ChessTal-RS, DuckFusion, and the existing three-fresh-frame trusted-position gate remain responsible for observing and accepting the resulting board.
- **DuckFusion Rust evidence gate:** Rust compares Vision 4.0 with the embedded ChessTal-RS CNN on the same fresh capture. ChessTal now returns per-square top-class probability and top-two margin; changed squares require both recognizers to agree and meet independent confidence thresholds. Empty-square classifications are checked like piece classifications.
- **Rust-first trusted-position boundary:** changed board positions must pass DuckFusion and three distinct fresh-frame confirmations before the existing game tracker can publish them to Stockfish.
- **Rust-first architecture:** recognition evidence fusion and changed-position validation live in the native Rust core; Kotlin remains the narrow Android capture, lifecycle, permission, and UI bridge.
- **Vision 4.0 foundation:** [ChessTal-RS](https://github.com/tuliovianna-lab/chesstal-rs) is included as a Rust path dependency under its MIT license. Its 13-class ONNX model is embedded at native compile time, so inference runs inside `libduckchess_core.so` rather than a separate Python process or runtime.
- **Pinned model delivery:** the build downloads the upstream model from a fixed ChessTal-RS commit and verifies its Git blob SHA-1 and exact size before compiling the native library.
- **Rust Deep Idle probe:** the lightweight 64×64 board-pattern scan now runs in Rust, with the Kotlin probe retained as a fallback.
- **Accessibility startup guidance:** an optional Window Awareness prompt explains the service and links to Android Accessibility Settings.
- **Stable trusted-arrow hand-off:** the last accepted arrow snapshot remains displayed in both the in-app board and floating overlay while a confirmed board position waits for its matching Stockfish update. A fresh analysis replaces the prior snapshot in one UI update instead of clearing the arrows first.
- **Unclear Protection session wake-up:** the compositor is nudged once when a verification session starts, not repeatedly for every frame received during the same active session.
- **Coalesced recovery sync:** duplicate automatic clean-sync requests share one pending capture baseline. A manual sync can still upgrade an in-progress automatic request.
- **Optional unrestricted battery request:** settings can ask Android to exempt DuckChess+ from battery optimizations so background board-presence checks are less likely to be delayed. The user must approve the system request; declining does not disable Deep Idle.
- **Optional Accessibility window awareness:** an event-only Android AccessibilityService reports window-state transitions to the capture worker. It does not retrieve window contents, read text, perform gestures, or replace MediaProjection.
- **Rust/Kotlin Deep Idle wake-up:** a window transition bypasses the normal idle wait so the next available ImageReader frame receives the lightweight board-presence sentinel immediately. The one-second low-cost probe cadence remains the fallback when Accessibility is not enabled.
- **Ultra-lightweight Deep Idle board sentinel:** while no board is synchronized, the service samples a 64×64 grid directly from the ImageReader RGBA plane. It checks only for a plausible alternating 8×8 square pattern; it does not decode a full Bitmap, allocate a full-screen pixel array, run the full Rust board locator, or recognize pieces unless a candidate is found.
- **Latest floating-arrow snapshot recovery:** the floating renderer now reapplies the shared latest board rectangle, orientation, evaluation, and suggestions whenever its window becomes visible again. Reattachment and visibility changes explicitly request a redraw.
- **Unified Rust live-operation core:** merged the complete 977-line live-intelligence implementation and its regression tests directly into `rust/chess-core/src/lib.rs`. Board-presence freshness, deep-idle probe scheduling, unclear-verification entry gating, overlay revision ordering, and bounded runtime diagnostics now live alongside the existing Rust chess/vision core; the separate `live_intelligence.rs` source file has been removed.
- **Board-presence-gated Unclear Protection:** both Kotlin and Rust require a recently confirmed, valid chessboard before the eight-second verification mode can start. An empty screen, stale board rectangle, or unrelated app cannot independently trigger deep verification.
- **Deep idle without a chessboard:** while no board is synchronized, ImageReader buffers are drained without full bitmap decoding and board recognition runs only on a low-frequency one-second probe. Full-display pixel buffers, temporary bitmaps, and large overlay masks are released when the service enters deep idle.
- **Rust overlay revision ledger:** overlay publications are ordered by engine generation and revision sequence, with exact-position and orientation identity. Older queued analysis updates cannot replace newer arrow states.
- **Canonical arrow fallback:** Kotlin computes normalized arrow endpoints using the same board-orientation mapping as the renderer. Rust geometry is used only when it matches the canonical fallback, so native coordinate mismatches cannot suppress or misplace an arrow.
- **Stable manual HUD placement:** moving the floating HUD temporarily pauses capture reconciliation, and automatic board-overlap placement no longer overrides a position the user has manually chosen.
- **Temporary board-occlusion grace:** when a previously detected board is covered by Android system UI, the service pauses recognition without discarding the trusted position, probes every 250 ms, and returns to deep idle after 2.5 seconds if the board remains unavailable.
- **Rust-powered Unclear Protection (ON by default):** a dedicated settings toggle controls an automatic deep-verification mode. When recognition becomes unclear, Rust starts an eight-second hard verification window, requires three distinct fresh full-board readings to agree, validates the complete 64-square position and orientation, and refuses low-confidence or structurally implausible boards.
- **Full-board deep scan:** while Unclear Protection is active, each fresh frame redetects the board boundary from the complete capture, ignores DuckChess+ overlay paint, evaluates both board orientations, rechecks all 64 squares, and runs legal-continuation validation. The intensive consensus and timeout state are owned by Rust; Android capture and overlay lifecycle remain in Kotlin.
- **Eight-second timeout and re-arm behavior:** if the board is still unclear at the deadline, verification stops, the last trusted position is retained, and uncertain arrows remain hidden. Protection then waits for three consistent, high-confidence full-board frames before it can activate for the next unclear event; the settings toggle itself remains ON.
- **Trusted visual-baseline tracking:** each accepted board thumbnail retains the arrow mask that was present when it was captured, allowing later comparisons to ignore both old and current DuckChess+ overlay paint without discarding underlying board-change evidence.
- **Confidence-aware live confirmation:** Rust now permits two-frame confirmation for a clear ordinary transition that changes 2–4 squares, provided changed-square confidence is at least 0.93 and whole-board confidence is at least 0.90. Distinct-frame, monotonic timestamp, and 750 ms candidate-expiry protections remain active.
- **Bounded engine-stop recovery:** Added a dedicated 2.5-second stop-acknowledgement watchdog for native Stockfish and the WASM engine. If a superseded search fails to return `bestmove`, the stuck engine instance is torn down so the newest trusted position can proceed through normal engine recovery.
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
- **Rust-owned native engine supervisor:** Rust now stores isolated per-engine retry state, calculates bounded exponential recovery delays, and reports retry eligibility and remaining cooldown through JNI. Kotlin continues to own Android process creation, UCI streams, and process lifecycle.
- **Adaptive Ultra/Maximum resource budget:** Rust calculates the native thread and Hash budget from Android-provided CPU count, available/total RAM, power-saver state, and thermal status. CPU and memory headroom are preserved for live recognition and the floating HUD.
- **Stable per-process engine configuration:** Native Threads and Hash are selected at startup and remain unchanged for that process lifetime. Ordinary board updates no longer trigger repeated Hash resizing and readiness waits that can stall continuous analysis.
- **More tolerant native startup:** The UCI startup and initial resource-readiness windows are longer. The app no longer tries to modify permissions on Android-managed native-library files and logs the executable path, size, ABI, SDK, and launch exception.
- **Reliable UCI failure detection:** Unexpected native output EOF is treated as a process/stream failure even if Android still reports the child process as alive. The continuous-search idle watchdog allows up to 120 seconds without UCI output before terminating a stalled process, avoiding premature termination during long searches. The HUD distinguishes launch, process-exit, handshake, and search failures instead of calling every fallback a launch failure.
- **Regression coverage:** Added Rust tests for isolated engine-recovery sessions, bounded backoff, and resource budgets under low-memory, power-saver, and thermal conditions.
- **Reusable live-capture bitmaps:** The MediaProjection frame path now reuses its padded RGBA decode bitmap and cropped target bitmap across frames. It validates the ImageReader row layout before copying and only rebuilds the surfaces when capture dimensions change, reducing repeated bitmap allocation and recycling during live play.
- **Latest-position engine scheduling:** The native/WASM analysis executor now holds only one queued request and always prioritizes the newest generation. Older queued positions are discarded instead of accumulating behind slow engine startup or recovery.
- **Rust-owned temporal piece tracking:** Rust now retains a per-session previous 64-square visual-signature baseline and compares it with each new frame inside the native core. It returns only uniquely matched source-to-destination motion hints; repeated-piece ambiguity is rejected. Service and in-app sessions use isolated tracker state that is cleared on teardown. Kotlin retains a compatibility fallback, and motion hints remain advisory rather than overriding visual evidence or legal game-state reconciliation.
- **Automatic native Full recovery:** After a Full process failure, the app temporarily uses Lite and schedules a retry of the same latest trusted FEN after the bounded cooldown. Newer positions cancel stale retries, and cached Lite analysis cannot bypass a pending Full retry.
- **Stronger UCI process supervision:** Critical native UCI writes are checked, unexpected process-stream termination is reported, and watchdog cleanup is tied to the exact process instance so an old timeout cannot destroy a replacement process.
- **Live latency diagnostics:** After a confirmed position commit, the floating HUD can show capture-frame age, bitmap-copy duration, recognition duration, and the number of intermediate frame sequences skipped before recognition. The values are measurements, not guaranteed display frame rates.
- **Capture-session diagnostics:** Android ending the MediaProjection session is now reported as a screen-capture-session stop, distinct from Stockfish engine failure; restarting monitoring may require granting screen-capture permission again.
- **Regression coverage added:** Added Kotlin tests for capture-plane layout/overflow validation, skipped-frame accounting and native retry timing, plus Rust tests for unique motion matches, repeated-piece ambiguity, board orientation, persistent baseline reset and per-session isolation.
- **Recoverable native Full crashes:** A failed Stockfish Full process no longer remains disabled until the user changes engine settings. The engine records failures, destroys the stale process, and retries after a bounded exponential cooldown (1, 2, 4, 8, 16, then 30 seconds) when a later fresh analysis request arrives.
- **No blocking retry sleeps:** Removed repeated five-second startup sleeps from the single engine worker. Each analysis request performs one bounded native launch check, allowing newer board positions to reach the worker without waiting through a ten-second retry sequence.
- **Stable-engine recovery:** A failed Full PR search still gets one immediate attempt to recover through the stable native Full executable. Subsequent failures enter the same cooldown/retry policy and retain the explicit Lite fallback.
- **Capture-loop diagnostics:** Frame-processing exceptions are no longer silently swallowed. They are logged with a three-second throttle while the capture loop continues scheduling frames and retains the last trusted position.
- **Android/Rust boundary:** Android MediaProjection, ImageReader, process creation and process lifecycle remain in Kotlin because they are Android framework responsibilities. Rust remains responsible for chess-state validation and native vision/tracking operations; this release focuses on making the Kotlin-to-native engine boundary recoverable rather than moving Android APIs into Rust.
- **Rust live-transition material guard:** The Rust core rejects a live board candidate that invents additional white or black material relative to the last trusted position. Normal moves preserve the mover's count, captures reduce the captured side's count, and promotions do not increase it. New-game reset detection remains a separate path. Kotlin fallback applies the same rule when native Rust is unavailable.
- **Faster internal board refresh cadence:** Reduced the normal live-recognition scheduling gap from 28 ms to 20 ms and urgent follow-up gap from 18 ms to 14 ms. ImageReader arrival still drives immediate serialized processing; these are scheduling targets, not guaranteed device frame rates.
- **Expanded Rust validation:** Added a dedicated JNI transition-validation operation and regression tests for phantom-piece rejection, ordinary movement, captures, and promotion-compatible material changes. Rejected observations now clear their pending confirmation candidate without resetting the monotonic frame watermark, so a rejected board must earn three fresh confirmations again.
- **Piece identity hints:** Motion matching now emits a source-to-destination hint only when the signature match is uniquely best from both the vacated and destination squares. Ambiguous repeated-piece matches are discarded instead of being used to influence legal continuation scoring.
- **Synchronization diagnostics:** Commit logs now include frame sequence, capture-to-commit age, recognition processing duration, motion-track count, and whether a legal visual correction was applied.
- **Strict live reconciliation:** Live piece-placement and occupancy/color reconciliation no longer accepts square-mismatch tolerance. Fuzzy or multi-ply candidates must still pass the independent confirmation gate, and the legal game-history tracker remains the final authority.
- **Force Sync button:** Manual Sync now cancels stale Stockfish analysis, hides the overlay while scanning, and requires three distinct consecutive frame captures to agree on the complete recognized board and orientation. It redetects the board region, reclassifies all 64 squares, validates the resulting position, tries legal game-history reconciliation first, then uses the explicit full-position resync path when necessary. Manual reconciliation requires an exact legal placement match before fallback resync. Both MediaProjection and in-app capture paths use the same tested consensus gate.
- **Safe failure behavior:** If a manual force sync cannot detect or reconcile the board, the previous trusted position is retained and Stockfish analysis is restarted for that position instead of silently replacing it with a partial or invalid read.
- **Visible action label:** The main screen and floating HUD now label the action **Force Sync**.
- **Predictive legal visual tracking:** Rust compares noisy board readings against legal one- and two-ply continuations from the last trusted position. It scores each candidate using per-square piece-class distances, occupancy/color masks, and motion hints. Exact legal observations are left unchanged; visually decisive contradictions are rejected rather than forced into a legal-looking board.
- **Special-move-aware position prediction:** Candidate generation uses the existing Rust legal move and position-state routines, preserving capture, castling, en passant, promotion, castling-rights, and en-passant-square behavior. The existing Kotlin game-state tracker remains the final commit authority and retains its lifted-piece/premove safeguards.
- **Three-way piece hypotheses:** Recognition now retains the three strongest available piece-class matches and their visual distance margins for each square. Rust can use that evidence to resolve an ambiguous label without replacing the complete visual classifier with move legality alone.
- **Changed-square classification reuse:** Rust caches a square's previous classification when its local visual signature, theme prototypes, orientation, occupancy/color state, and local mask still match. The board is still scanned every recognition pass; cached squares avoid repeating expensive prototype comparisons while changed squares are reclassified.
- **Motion-aware evidence:** A temporal signature tracker compares newly occupied or visually changed squares with recently vacated squares. Its top movement matches are supplemental hints for legal-position scoring, never standalone proof of a move.
- **Adaptive live processing:** A detected motion match, ambiguous changed square, or legal visual correction temporarily requests the existing faster follow-up recognition cadence. Stable boards return to the normal cadence, and Android ImageReader capture/lifecycle remains in Kotlin.
- **Rust-first tracking boundary:** Legal continuation search, candidate scoring, and per-square classification reuse run in the Rust core. Kotlin continues to own Android screen capture, service lifecycle, overlay rendering, and the established final game-state commit flow.
- **Three spaced native Full checks:** Full and Full PR now retry native startup up to three times, with five seconds between checks, to tolerate transient startup or extraction timing.
- **Reliable Lite fallback:** If native Full / Full PR still cannot start, the current analysis explicitly switches to Stockfish 19 Lite instead of attempting the optional Full WASM engine. The selected Full preference remains available for a later retry after the engine selection changes.
- **Stricter live board confirmation:** Changed board positions now require three distinct, fresh frames even when confidence is high. Rust and the Kotlin fallback use the same policy, reducing one-frame classification errors that can make pieces appear to jump to incorrect squares.
- **Tighter live position reconciliation:** Live observations now reconcile at most two legal plies per frame instead of searching four-ply jumps. Manual Sync retains its wider recovery search, while live tracking is less likely to accept an implausibly distant board transition.
- **Final frame no longer dropped:** A frame arriving inside the recognition gap is now kept and recognized when the gap ends. Previously it could be skipped until the screen changed again.
- **Stalled follow-up recovery:** While a confirmation check is pending on a static screen, a redraw is requested at most every 120 ms.
- **Ambiguous uncalibrated pieces:** Near-tied piece matches now score low confidence, so a change needs three frames instead of two.
- **Immediate capture-event processing:** ImageReader callbacks now process the newest available frame directly on the serialized capture worker instead of posting a second wakeup and then waiting for the 20–28 ms polling interval. The scheduled frame task remains as a watchdog when Android does not deliver a new buffer.
- **Faster movement recognition:** The live recognizer now targets a 28 ms interval during ordinary movement and 18 ms while a confirmation or recovery check is pending. The fallback watchdog is shortened to 20 ms during motion and 12 ms for follow-up checks. Existing fresh-frame, sequence/timestamp, changed-square confidence, and two-frame/three-frame confirmation rules are preserved.
- **More responsive engine streaming:** Live Stockfish analysis snapshots can now publish every 60 ms instead of 120 ms, while the position-generation and exact-FEN guards continue to discard stale results.
- **Reliable bundled Full detection:** The Engine panel validates the actual ARM64 Stockfish 19 package entry and separately checks whether Android has extracted a runnable copy into the read-only native-library directory. The build now requests legacy native-library extraction for both APK and App Bundle installs, so the ProcessBuilder executable is available in the Android-managed location.
- **Clearer Full fallback status:** The HUD distinguishes an executable Full binary, a Full binary present in the APK but not extracted by Android, a native launch failure, and a binary genuinely absent from the APK. Android 10+ does not allow this app to work around missing native extraction by executing a copy written into its private files directory. Downloaded Full WASM remains an optional fallback.
- **Native binary regression coverage:** Added JVM tests for the ARM64 ELF header validator, including wrong architecture, wrong ELF class/endianness, and truncated-header cases.
- **Unified Rust live-observation policy:** Changed-square comparison, orientation mapping, per-square confidence selection and the existing two-frame/three-frame confirmation decision now run together in the Rust live core. Fast, Balanced, Maximum and Ultra all use this same operation.
- **Shared full-strength resource profile:** Maximum and Ultra now use the same adaptive native thread and hash targets. Low-memory, free-memory, battery-saver and thermal safeguards remain active.
- **Universal recognition and live tracking:** All thinking levels share the same ImageReader-driven capture loop, Rust-backed vision extraction/classification, structural validation, fresh-frame checks, stale-observation rejection and legal-position reconciliation. Thinking levels continue to control search behavior rather than changing the board-recognition policy.
- **Rust policy regression tests:** Added coverage for low-confidence changed squares, orientation mapping, unchanged boards, and independent-frame confirmation.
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
- **Rust live-observation gate:** Board changes now require agreement across multiple distinct captured frames. The Rust gate uses a strictly increasing frame sequence and Android image timestamp, so replaying a cached bitmap cannot count as another confirmation.
- **Confidence-adaptive confirmation:** Clearer recognition results require two agreeing frames; lower-confidence results require three before the candidate reaches game-state reconciliation.
- **Per-square confidence:** Rust/Kotlin recognition returns a confidence value for each of the 64 squares. The minimum confidence among changed squares determines whether two or three independent frames are required; structurally repaired squares are treated as uncertain.
- **Single accepted-position pipeline:** The Rust temporal gate filters stale observations before the existing legal-move tracker processes them. Engine output continues to be guarded against superseded request generations and position FENs.
- **Historical v2.10 native engine:** v2.10 used the official Stockfish development build `stockfish-dev-20261221-358d1948`, pinned to the official archive SHA-256 `52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc`. This was an upstream prerelease. v2.12 replaces the bundled native build with stable Stockfish 19 and keeps the development build only as the optional Full PR download. The non-ARM64 Full WASM fallback remains Stockfish 19.
- **Runtime engine identity:** The overlay reads the native engine's `id name` from its UCI handshake instead of assuming the executable's version from its filename.
- **Physical-memory-aware Ultra tuning:** Native hash sizing now uses Android's total and currently available physical RAM with explicit system/free-memory reserves, rather than using the app's Java heap memory class as a proxy for device RAM.
- **Live engine identity in the overlay:** The HUD reports the backend that actually started, including the native engine name read from its UCI handshake: Stockfish development build on ARM64, Stockfish 19 Full WASM, Stockfish 19 Lite WASM, or the tactical fallback. Native status includes the configured thread and hash profile.
- **Player-side quick control:** The overlay settings now offer Auto, White, and Black directly, without leaving the live board.
- **Mobile-tuned deep search:** Maximum and Ultra now have separate native CPU and hash budgets, with Ultra receiving the stronger cool-device profile.
- **Full-strength search selection:** Maximum and Ultra now prefer the pinned official Stockfish development engine on ARM64, even when the saved engine selector is set to Lite. If native execution is unavailable, the WebView fallback also prefers the Full WASM package when it has been installed.
- **Live search on both turns:** Maximum and Ultra continuously analyze the current position whether White or Black is to move. The HUD continues updating depth and evaluation while waiting for the opponent, and retains only a separately validated premove instead of displaying the opponent's best move as yours.
- **Expanded Rust vision path:** Added batched native sRGB-to-CIE-LAB conversion and native material-conservation repair to the existing hybrid recognition pipeline.
- **Fused Rust position assessment:** Added a single JNI operation that returns both attack maps and the structural plausibility result for a board.
- **Continuous-search reliability safeguards:** Added native and WASM inactivity detection for Maximum and Ultra continuous analysis.
- **Board-recognition safety gate:** Added structural validation before a newly recognized board position can modify the tracked game.
- **Separate Maximum and Ultra resource profiles:** Maximum now uses a lower adaptive native hash budget to leave more memory headroom, while Ultra retains the larger adaptive budget.
- **Stockfish Lite / Full selector:** Lite uses the Stockfish.js 19 WebAssembly engine; Full uses the pinned official Stockfish development ARM64 Universal native executable on ARM64. A Stockfish 19 Full WASM fallback is used if native ARM64 execution is unavailable.
- **Four thinking levels:** Fast, Balanced, Maximum, and Ultra.
- **Ultra mode:** Added as the highest unrestricted analysis level, with continuous search, up to 12 native threads, and an adaptive native hash ceiling of 878 MB.
- **Rust hybrid core:** Added a Rust library with JNI integration for board plausibility validation, movement geometry checks, and bitboard attack maps.
- **Manual Android CI:** Build workflow changed to manual dispatch so ordinary pushes do not automatically trigger costly Android builds.
- **Persistent signing support with test fallback:** CI can use configured persistent signing secrets, or generate a temporary test key when persistent secrets are absent.
- **Player-side override:** Added Auto / I'm White / I'm Black selection and persistence, plus a HUD indicator showing the resolved side and whether it was auto-detected or manually selected.

### Changes

- **Version identity:** the app and README now use v4.0 as the consolidated release identity; earlier v2.x and v3.x entries are retained as historical changes inside the v4.0 record rather than separate current release headings.
- **Rust-first decision flow:** Rust is the authority for live scheduling, trusted board-state transitions, and accepted engine results; Kotlin remains the platform bridge and renderer.
- **Single Rust source-file policy:** Rust implementation remains in `rust/chess-core/src/lib.rs`, using inline modules rather than additional Rust source files.
- **Vision cache policy:** reuse only bounded, high-confidence classifications and periodically bypass caches for full CNN/localization refreshes so cached results cannot become permanent truth.
- **Engine behavior remains independent from vision optimization:** recognition performance work does not intentionally reduce Stockfish strength, Elo settings, Threads, Hash, or Maximum/Ultra search profiles.
- **Live state and UI updates are generation-aware:** newer board states take precedence over stale verification, engine work, or delayed UI callbacks.
- **Single Rust core crate:** Merged ChessTal-RS board finding, image processing, FEN generation, grid slicing, and ONNX recognition into `rust/chess-core`. The separate `rust/chesstal` Cargo package and path dependency are removed.
- The native library remains `libduckchess_core.so`; JNI entry-point names and Kotlin-facing signatures are unchanged.
- Auto Play waits five seconds after a player-turn suggestion, then rechecks the same FEN, suggestion, trusted-board state, and board geometry before dispatching taps. Duplicate updates do not restart an identical pending move.
- Browser packages, DuckChess+'s embedded Web Chess, and known Chess.com/Lichess app packages are blocked as Auto Play targets. Promotion moves are held back rather than guessing a promotion choice.
- ChessTal-RS is queried for each recognized live board observation. Its grid-detection score is kept separate from per-square CNN confidence; changed-square evidence uses actual class probability and margin, with explicit a8..h1 to board-index mapping.
- The same DuckFusion gate now protects both the floating Live Analyzer and the in-app Web Chess pipeline: opening sync, mid-game sync, alternate-orientation resync, force-sync samples, live observations, and automatic new-game resets all require trusted same-frame evidence before Stockfish can receive a new position.
- Overlay arrow-mask pixels are mapped to board squares before fusion. Arrow-obscured squares cannot count as ChessTal agreement; they need very high direct Vision confidence, otherwise the board remains UNKNOWN until a clean frame arrives.
- Changed-square confidence is checked against the currently trusted board. When ChessTal-RS is unavailable or its scan score is insufficient, DuckFusion uses a stricter primary-only confidence threshold.
- Every sync path—including first-board detection, automatic sync, force sync, alternate-orientation resync, and live moves—uses three distinct fresh captures with per-frame fusion before a changed position can reach Stockfish; the former two-frame fast path is removed.
- ChessTal is used as a secondary check on low-confidence recognition. It only increases confidence when its board placement agrees with DuckChess+'s existing recognition; it does not replace a conflicting result.
- Force Sync now rotates its HUD icon while a sync is active and returns it smoothly to rest when the sync lifecycle completes.
- Vision remains independent of Fast, Balanced, Maximum, and Ultra engine resource settings.
- **Overlay-aware clean sync:** automatic and manual sync keep the HUD and arrow window mounted, visible, and touch-stable. Sync recognition excludes the retained arrow geometry through the current capture mask instead of hiding the overlay to obtain a clean frame.
- **Deep verification capture:** Unclear Protection's full-board recognizer now receives the same stable arrow mask as ordinary recognition, preventing visible DuckChess+ arrows from contaminating piece classification.
- **Battery exemption status:** the settings control checks Android's current exemption state on resume and reports whether unrestricted battery usage is enabled.
- **Viewport-relative floating arrows:** the full-screen floating renderer now maps capture-normalized board coordinates directly into its actual Canvas viewport instead of mixing physical-display coordinates with a separately located overlay window.
- **Constrained overlay window:** removed the floating arrow window's `FLAG_LAYOUT_NO_LIMITS` while retaining in-screen layout and display-cutout support, keeping its measured viewport aligned with the capture surface.
- **Probe deadline follows real frames:** Rust and Kotlin advance the Deep Idle probe timestamp only after an actual ImageReader frame has been sampled. An empty ImageReader no longer consumes the probe deadline and can leave the service waiting without a fresh frame.
- **Candidate-only wake-up:** a positive sentinel result wakes the existing authoritative full-resolution board detector and normal verification pipeline. The sentinel never declares a chessboard recognized and never bypasses existing confidence or position checks.
- **Overlay publication ordering:** the floating view uses a main-thread monotonic revision watermark alongside the existing Kotlin engine-generation and FEN checks. Rust ledger rejections are logged for diagnosis but no longer silently block a current snapshot that passed those authoritative UI guards.
- **Conditional screen processing:** only the detected chessboard region is sent through piece recognition. Notification shade and Quick Settings pixels outside that region are excluded. If system UI temporarily obscures the board itself, DuckChess+ keeps the last trusted position, hides uncertain arrows, and probes for a valid board every 250 ms for up to 2.5 seconds; only then does it enter deep idle. The shade is never treated as an unclear chess position.
- **Bounded capture wakeups:** during HUD movement and the short compositor-settling window, new ImageReader buffers are drained without invoking bitmap decoding or board recognition. Idle callbacks likewise avoid waking the full frame-processing path between scheduled probes.
- **Rust diagnostics:** added counters for idle-dropped frames, board-presence transitions, accepted/rejected overlay revisions, and unclear-verification entries/timeouts.
- **Overlay-aware movement detection:** thumbnail comparisons now exclude only the old and current overlay paint masks. Arrow-mask transitions are idempotent, and baseline refresh waits for the 115 ms redraw window plus completion of the three-fresh-frame old/new-mask transition.
- **Fresh-frame recovery:** pending, stale, invalid, rejected, missing-board-region, piece-hold, premove-settling, and consumed-frame exception paths now explicitly request fresh observations through one bounded recovery policy. The Unclear Protection deep scan is incremental across fresh capture frames and never blocks the ImageReader worker with a sleep loop.
- **Conservative baseline acceptance:** a chess-position result of unchanged can no longer replace the trusted thumbnail when the visible board still differs beyond the existing 1.25 visual-change threshold.
- **Single-owner UCI execution:** Native Stockfish startup/configuration, readiness handshakes, stream reads, response parsing, and searches run on the dedicated single-thread engine worker. Cancellation `stop` writes are serialized through the shared writer lock so a new board can interrupt a blocked search without creating a second reader. The synchronous engine entry point is private and rejects calls from outside that worker.
- **Non-blocking forced-reply premoves:** The live service and in-app analyzer no longer launch a separate 150 ms Stockfish search to calculate an optional premove when the opponent has only one legal reply. The current board's primary analysis keeps priority.
- Native engine selection is now persisted as a separate stable/PR choice, so switching builds invalidates cached analysis and restarts the active native process.
- Optional Full PR downloads are restricted to ARM64 devices, capped in archive size, extracted from the expected tar member only, checked for ELF/AArch64 identity and marked non-writable after installation.
- Stockfish WDL parsing validates all three non-negative outcome counts and normalizes the expected score to White's point of view.
- The native and WASM UCI parsers accept the same WDL information format; engines that do not emit WDL retain the existing centipawn evaluation behavior.
- **Frame-arrival-driven capture wakeups:** ImageReader notifications now wake the serialized capture loop promptly, coalescing bursts of callbacks while retaining a watchdog. The wakeup cadence is rate-limited to 28 ms normally and 20 ms while a confirmation is pending.
- **Faster motion recognition:** Active movement is recognized at a maximum 45 ms interval, reduced to 30 ms while confirming a changed position, replacing the previous fixed 120 ms motion-recognition throttle.
- **No duplicate cached-frame analysis:** Reused bitmaps remain available for visual baselines but are never counted as independent recognition observations. Duplicate frame sequences are rejected before expensive per-square vision processing.
- **Independent-frame recovery:** When a changed position is awaiting confirmation, the compositor is nudged to request another fresh capture instead of repeatedly analyzing the same cached frame.
- **Fixed live board synchronization inconsistencies:** Improved delayed, missed, and stale position updates during rapid moves, fast exchanges, captures, and consecutive moves by using prompt frame-arrival wakeups, faster fresh-frame recognition, duplicate-frame rejection, and independent-frame confirmation.
- **Fresh-frame-only clean sync:** A clean sync now waits for a frame acquired after the overlays were hidden. It no longer accepts the previous cached screenshot after an arbitrary timeout.
- **Monotonic capture metadata:** Each successfully decoded ImageReader image receives a strictly increasing sequence number and its capture timestamp. Reprocessing the same bitmap is not treated as a new observation.
- **Live diagnostics:** Internal logs record pending and confirmed board observations, frame sequence, and recognition confidence without adding verification-status sections to the app UI.
- **Maximum CPU profile:** Uses up to 75% of reported logical processors, preserving more CPU headroom for capture, recognition and the Android UI.
- **Ultra CPU profile:** Uses all reported logical processors, capped at 16, while thermal and battery conditions permit.
- **Adaptive native hash:** Maximum targets 20% and Ultra 42% of physical RAM, constrained by currently available RAM, explicit system/free-memory reserves, thermal/battery limits, 64 MB sizing buckets and a 1,024 MB ceiling. This avoids treating the Java heap memory-class value as the native engine's total RAM budget.
- **Dynamic resource safeguards:** Low-RAM devices, battery saver and Android thermal status reduce the CPU/hash budget. Resource settings are recalculated when a new board search starts.
- **Single principal variation:** Maximum and Ultra retain MultiPV 1 so search effort stays focused on the top line.
- **WASM fallback limits:** Full/Lite WebAssembly remains single-threaded with a 128 MB maximum hash; its hash table is retained between positions and resized only when the profile changes.
- **Maximum and Ultra CPU profile:** Both request up to all logical processors reported by Android, capped at 16. The actual performance still depends on device scheduling, cooling, and thermal limits.
- **Adaptive native hash:** Maximum targets 55% of the Android memory-class value; Ultra targets 70%. The selected value is bounded by a reserve-aware ceiling and a 1,024 MB maximum. This is an allocation request, not a guarantee that the OS can keep the entire table resident.
- **Best-line search:** Maximum and Ultra use `MultiPV = 1`, leaving the engine's search resources focused on the principal variation.
- **Persistent search state:** Threads and Hash are only reconfigured when the selected profile changes. Reapplying Hash for every newly recognized position is avoided so Stockfish can retain useful transposition-table data between searches.
- **Unlimited live analysis:** Continuous UCI searches have no fixed 24-hour cutoff. They stop when a newer position/settings request or an explicit service stop supersedes them. A 45-second no-output watchdog remains as an emergency recovery guard for a stalled engine.
- **Maximum native hash:** Changed to one-third of Android's reported memory class, clamped to 96–512 MB. Maximum retains up to 8 native threads.
- **Ultra native hash:** Uses half of Android's reported memory class, clamped to 128–878 MB. Ultra retains up to 12 native threads.
- **Latest-request priority:** Analysis requests waiting in the executor queue are cleared before the newest request is submitted, preventing outdated board positions from accumulating behind a continuous search.
- **Conservative idle timeout:** Continuous native and WASM search inactivity is checked against a 45-second threshold. This is a watchdog threshold, not a target thinking time or a limit on normal deep search.
- **English UI:** Translated the app interface from Vietnamese to English.
- **Engine upgrade:** Replaced the older Stockfish.js integration with Stockfish 19 while preserving the UCI analysis workflow and the ability to use a lightweight WASM engine.
- **Strength control:** Updated the Teaching Elo slider to approximately 200–3200. The 3200 endpoint is a UI handicap setting, not a certified or guaranteed real-world engine rating.
- **Thinking-level behavior:** Fast uses short, lightweight searches; Balanced uses configured thinking time and candidate count; Maximum and Ultra use continuous unrestricted search instead of a fixed short timer.
- **Maximum mode (v2.7 profile):** Continuous search with up to 8 native threads and an adaptive hash budget based on one-quarter of Android's reported memory class, clamped to 64–256 MB.
- **Ultra mode (v2.7 profile):** Continuous search with up to 12 native threads and an adaptive native hash budget based on half of Android's reported memory class, clamped to 128–878 MB.
- **Resource limits:** Native hash was adaptive and capped at 878 MB; WASM hash was capped at 128 MB and remained single-threaded.
- **Focused deep-search output:** Maximum and Ultra use one principal variation; other supported multi-line modes can show multiple candidate lines/arrows.
- **Repository:** Moved ongoing Android development into the dedicated [NullTax/DuckChessPlus](https://github.com/NullTax/DuckChessPlus) repository on `main`.

### Fix

- **Stale-state protection:** older capture verification and engine results are prevented from replacing newer board generations or reviving obsolete suggestions.
- **Recognition recovery:** preserve the last trusted position through temporary uncertainty and require fresh evidence before accepting a changed board.
- **Buffer safety:** reusable native and Kotlin pixel buffers are bounded, and recognition inputs are checked for valid dimensions and lengths before processing.
- Auto Play cancels when disabled, the board becomes uncertain or occluded, the tracked position changes, or the service stops. Failed tap dispatches are surfaced instead of being treated as completed moves.
- **Phantom-position containment:** recognizer disagreement, weak per-square class probability, ambiguous top-two margin, or a legal-continuation-only identity change is rejected as UNKNOWN. The last trusted position is retained and the rejected observation is not handed to Stockfish.
- Opening-book sync no longer invents 1.0 square confidences; Vision 4.0 must independently recognize the same opening position and provide real per-square confidence values before fusion can accept it.
- Stale/duplicate frame rejection and existing structural position checks remain in force.
- The Deep Idle native probe validates input dimensions and pixel-array length before reading captured pixels.
- **Floating-arrow viewport mapping:** detected board bounds are projected from full-screen capture coordinates into the overlay Canvas using the View's measured on-screen origin. A shorter or inset overlay viewport no longer stretches the chessboard rectangle and shifts arrow endpoints.
- Repeated Force Sync taps do not restart an already-running HUD rotation.
- **Unclear Protection OFF boundary:** disabling the setting immediately clears the active Rust verification session, cancels its recovery watchdog state, and removes pending arrow-unsuppression callbacks. The unresolved-frame path no longer suppresses arrows before checking the setting.
- **Repeated verification refreshes:** active verification requests a compositor wake only on the transition into a session. Repeated active frames no longer trigger a refresh loop or repeatedly re-render the activation status.
- **Automatic sync flicker:** duplicate automatic sync requests no longer reset the post-request frame baseline or queue repeated hide/show cycles.
- **Successful verification re-arm:** Rust no longer enters the timeout-only trusted-board cooldown after a successful three-frame verification. This prevents a changed, verified position from being stuck waiting for the old board to return.
- **Transient arrow blanking:** invalid, pending, stale, and otherwise uncertain frames retain the last trusted arrows. The renderer no longer blanks them just because one frame is inconclusive.
- **Battery request fallback:** if the direct system approval screen is unavailable, DuckChess+ opens Android's battery-optimization settings instead of failing silently.
- **Partial or clipped floating arrows:** the floating renderer now uses one coordinate space for the board rectangle and arrow endpoints, reducing clipping caused by display/window-origin disagreement. The in-app renderer is unchanged.
- **Malformed or closing capture planes:** the Deep Idle sentinel now validates the expected RGBA_8888 pixel and row strides and safely rejects invalidated or out-of-range buffers instead of letting those cases escape as capture-worker exceptions.
- **Floating arrows missing despite in-app suggestions:** guarded current arrow snapshots are applied even if the native revision ledger reports a stale entry; older Kotlin callbacks remain rejected by generation, position, and rendered-revision checks.
- **Missed overlay redraws:** identical arrow snapshots now still request a frame, and the renderer invalidates after attachment or becoming visible instead of relying on a changed-data comparison to trigger painting.
- **Deep Idle staying asleep after an empty probe:** the idle deadline is no longer advanced before a frame is actually available, allowing a later ImageReader callback to wake the sentinel promptly.
- **False Unclear Protection activation:** the Rust entry point now independently checks fresh board presence, while Kotlin requires a synchronized board, current detected geometry, and a recent positive presence confirmation.
- **No-board verification loops:** when a full-frame board re-detection fails, the service clears the live board state and enters deep idle instead of repeatedly invoking Unclear Protection against an empty or unrelated screen.
- **HUD disappearing during movement:** drag-generated screen changes no longer trigger clean-sync overlay hiding, and automatic overlap placement cannot snap the HUD away after a manual drag.
- **Stale arrow updates:** a Rust revision ledger rejects older engine generations and out-of-order updates before they reach the overlay.
- **Arrow coordinate mismatch:** incorrect native geometry falls back to tested Kotlin coordinates, with white/black orientation regression tests.
- **Missed-move baseline loss:** the capture service no longer silently adopts a changed board image as its new baseline when recognition still reports the old chess position. It preserves the trusted baseline, keeps recognition active, and uses Unclear Protection's bounded full-board verification when enabled.
- **False board acceptance during ambiguity:** three independent full-board readings, dual-orientation recognition, Rust plausibility checks, and confidence gating are required before deep verification can release a candidate position. A timeout never promotes a partial or uncertain read.
- **Stale-arrow fail-open:** the 650 ms suppression timer no longer automatically reveals arrows from the previous position. It checks for unresolved observations and continues recovery instead.
- **Premove and piece-hold recovery:** unresolved visual mismatches are not cleared by a premove preview or an in-progress piece hold, and old arrows are not restored while a known mismatch remains latched.
- **Stuck continuous searches:** A search that keeps streaming information but does not acknowledge `stop` can no longer hold the engine queue indefinitely. The watchdog terminates only the same still-active native process/search generation with an outstanding `bestmove`.
- **Stale search recovery:** A superseded native request that fails during teardown is discarded instead of being treated as a fresh engine failure and starting unnecessary fallback/recovery work.
- **WASM stop stalls:** The WASM worker now applies the same bounded stop-acknowledgement window and resets a non-responsive engine.
- Full PR startup failures during executable lookup, process launch or UCI readiness fall back to the packaged stable native Stockfish 19 engine.
- Engine switching now resets the active backend and analysis cache when either Lite/Full mode or stable/PR native build selection changes.
- Removed explanatory text that permanently occupied the settings screen while retaining the underlying help inside info popups.
- Prevents duplicate or out-of-order observations from confirming a changed board.
- Reduces transient piece-animation and single-frame misclassification commits by requiring independent frame agreement.
- Prevents a clean sync from silently restoring an outdated board from a cached image.
- Temporarily suppresses previous-position arrows while a changed board is being confirmed.
- Retains legal move reconciliation for ordinary moves, captures, castling, en passant, promotions, and missed intermediate frames; Kotlin continues to own Android capture, lifecycle, and UI integration while Rust owns the temporal observation gate.
- **Accurate engine reporting:** The overlay no longer relies only on the saved Lite/Full preference. It reports the backend selected after engine startup, including when native Full fails and the app falls back to WASM or the tactical analyzer.
- **Overlay side override:** Auto / White / Black can now be changed from the floating HUD's quick settings.
- **Opponent-turn live updates:** Maximum and Ultra no longer discard intermediate analysis while waiting for the opponent. Evaluation and depth continue updating; any displayed premove is kept separate and is never inferred from the opponent's candidate move.
- **Full fallback selection:** The WebView engine now honors the Full-engine preference requested by Maximum and Ultra and uses the downloaded Full WASM files when available.
- **Avoid repeated hash resets:** Unchanged CPU/hash settings are not resent for every new board position, avoiding unnecessary transposition-table resizing and lost search reuse.
- **Stop-before-go race:** Added a generation check immediately after issuing `go` in both native and WASM search paths. If a newer request arrived during search startup, the just-started search is stopped instead of being left running.
- **Silent native search:** Added a watchdog that tears down a native Stockfish process if its continuous UCI output goes silent, preventing a reader/worker from remaining blocked indefinitely.
- **Silent WASM search:** Added matching inactivity detection; a WASM engine that stops producing events now triggers the engine recovery/error path instead of silently waiting through the continuous-search ceiling.
- **Incomplete continuous results:** A continuous search is no longer accepted as a clean completed result unless it receives the expected `bestmove` after being stopped.
- **Invalid recognition frames:** Invalid FEN or structurally implausible recognized piece counts are rejected before reconciliation. The last trusted game state is preserved when a frame is uncertain.
- **Manual sync feedback:** When a manually requested sync produces an invalid/uncertain board position, the app reports that recognition is uncertain instead of replacing the tracked position.
- Corrected cases where White/Black orientation or mid-game synchronization caused the wrong side to be treated as the player.
- Added manual side selection for cases where automatic side detection is wrong or ambiguous.
- Improved board tracking for portrait layouts and pages where the board shifts while scrolling.
- Addressed Lichess board recognition for olive-green move highlights and castling.
- Fixed the analyzer becoming stuck on “Waiting for opponent” after captures.
- Reduced false piece recognition caused by king-crown artwork and red check-border effects in low-piece endgames.
- Added recognition/display handling for promotion to Queen, Knight, Rook, or Bishop, including promotion labels in move arrows and the HUD.
- Added native Stockfish architecture and pinned SHA-256 verification checks to prevent an incorrect or corrupted engine binary from silently being packaged.
- Updated CI signing behavior to support persistent credentials or a temporary test key. APKs signed with different keys are not mutually update-compatible.

### Improvements

- **Low-allocation live vision:** reuse capture, JNI, image, CNN, and overlay buffers to reduce repeated allocation and processing overhead.
- **Fast board tracking:** predictive tracking avoids a full multiscale board search on every frame, while periodic full localization and full CNN passes guard against drift.
- **Responsive overlays:** retain valid arrows through temporary uncertainty, avoid unnecessary redraws when geometry is unchanged, and keep publication aligned with current board generations.
- **Stockfish resource preservation:** retain the existing Stockfish 19 Full/Lite options and the Fast, Balanced, Maximum, and Ultra profiles while improving the surrounding live pipeline.
- **Mobile performance focus:** optimize the recognition and rendering path without claiming unlimited engine strength or unlimited hardware resources.
- The pinned ChessTal ONNX model is still downloaded at build time and verified by exact size and Git blob SHA-1 before being embedded. Its class map and MIT license are retained in the unified crate.
- DuckFusion thresholds, three-frame confirmation, arrow-mask handling, Kotlin fallbacks, and Stockfish resource profiles are unchanged.
- Recognition modules remain organized as separate Rust modules instead of being flattened into the core `lib.rs`.
- Accessibility remains optional for normal analysis. Auto Play requires both the enabled Accessibility service and the explicit floating-HUD toggle.
- Preserve Stockfish 19 Lite/Full, Threads, Hash, Elo, Fast/Balanced/Maximum/Ultra, and all existing search resource profiles.
- Preserve the v3.10 overlay viewport/arrow geometry and anti-flicker on unchanged frames. Clear stale arrows and stop the old search immediately when a changed board is untrusted; clear old arrows again at trusted-position hand-off until matching Stockfish analysis arrives.
- The repository currently contains one ChessTal-RS model integration; no second independent ChessTal model was present to combine. The fusion interface is designed so an additional verified recognizer can be added without inventing a model or treating duplicate outputs as independent evidence.
- The earlier gate-only foundation has been superseded by the screen-tap execution path documented in v3.12. Auto Play remains blocked on the embedded browser, common browser packages, and known online chess app packages; it is intended for supported local chess apps.
- **Separate Debugging mode:** an optional Wireless ADB companion now has its own control-center entry beside Engine/Settings. It uses a locally encrypted ADB host key, a user-initiated Accessibility assistant scoped to the Android Settings pairing-code screen, Rust ADB-over-TLS pairing, and a detached loopback-only helper with authenticated status/stop IPC. The helper attempts to set its own oom_score_adj to -1000 and reports its actual value alongside the app PID's separately measured value; this never changes the normal app/service process. The feature remains optional and requires device-side pairing, helper-start, and OOM checks on the target Android build.
- Keep the existing board recognition, legal-position checks, trusted-position handling, arrow alignment, and anti-flicker behavior as the baseline.
- Preserve existing arrow visibility policy; arrows are not configured to disappear immediately after a move.
- ChessTal's current CNN is a 13-class secondary recognizer, not a guarantee of recognizing every custom piece design. Broader theme support still requires measured classifier and out-of-distribution improvements.
## Download
- [Latest APK](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)
- [All releases](https://github.com/NullTax/DuckChessPlus/releases)
- Android 7.0+.
### APK size
The universal release package is approximately **100 MB** when it includes the pinned official stable Stockfish 19 Android ARM64 Universal native executable. The optional Full PR development engine is downloaded separately after the user chooses it, and is not bundled in the standard APK. This is not the size of the app's Kotlin/Rust code alone. Actual package size varies by build and packaging.
- **Pure stability policies and regression tests:** added tests for trusted-arrow retention, atomic replacement by fresh analysis, no-board clearing, automatic sync coalescing, manual sync upgrade, and one wake-up per verification session.
- **Stockfish unchanged:** no reductions to Threads, Hash, search limits, Elo handling, Maximum, Ultra, or engine resource profiles.
- **User-controlled background behavior:** the app explains the possible battery impact before opening system settings. No battery setting is changed automatically, and Stockfish search resources remain untouched.
- **Idle wake-up without opening DuckChess+:** when the optional Accessibility service is enabled, switching into a chess app prompts the next capture frame to be checked immediately; MediaProjection remains the only source of visual board pixels.
- **Permission minimization:** the Accessibility service listens only for window-state/window-list changes and has `canRetrieveWindowContent=false`. It is optional; core capture and board recognition continue to use MediaProjection. To enable the wake signal, open Android Settings → Accessibility → Downloaded apps/services → DuckChess+ Window Awareness (the exact menu wording varies by device).
- **Stockfish preserved:** engine resources, Threads, Hash, search behavior, Elo controls, Maximum/Ultra, and Unclear Protection behavior are unchanged. Deep Idle still uses a small sentinel before waking full board recognition.
- **Low-allocation sentinel:** the board-presence scan reuses its small sample buffer and performs bounded coarse candidate checks. Four off-centre samples per square reduce interference from piece artwork at square centres.
- **Full analysis remains unchanged:** Stockfish search, evaluation, Threads, Hash, MultiPV, Elo handling, and Maximum/Ultra resource profiles are untouched. Unclear Protection remains independent and is not required for arrow publication.
- **Recognition safety preserved:** sentinel candidates must still pass the existing Rust/Kotlin full board locator and verification flow. No predictive piece tracking or excluded Rust architecture modules were added.
- **Idle memory reduction:** full-frame pixel arrays and reusable capture bitmaps are released after the board disappears, while the small screen signature needed for low-frequency change detection is retained.
- **Native engine idle release:** after three seconds without a synchronized board (or while the device is locked / the host activity is foregrounded), the native Stockfish process is stopped and released, freeing its hash allocation. The next valid board relaunches the engine and reapplies the unchanged Threads/Hash profile.
- **Strength preserved:** Stockfish Threads, Hash, search depth, continuous-search behavior, Elo settings, and Maximum/Ultra resource profiles are unchanged. No recognition thresholds were reduced to achieve idle savings.
- **Rust scope stays focused:** no Adaptive Resource Manager or Recognition State Coordinator module was added. The new Rust work is limited to board presence, idle-state decisions, unclear-verification gating, overlay revision ordering, diagnostics, and tests.
- **Capture-path diagnostics and bounded retries:** recovery logs identify why reconciliation was escalated, while compositor nudges are throttled to avoid an unbounded redraw loop.
- **Recognition and engine behavior preserved:** normal recognition thresholds, existing Rust observation confirmation rules, Stockfish strength/resource settings, and validated motion-tracking behavior remain unchanged. Deep verification adds its own whole-board confidence gate (at least 0.90 overall and at least 0.55 on every square). No new predictive piece-movement tracking was added.
- **Faster live analysis updates:** Native and WASM streamed snapshots can publish at 40 ms intervals instead of 60 ms, while generation and exact-FEN checks still reject stale updates.
- **Conservative recognition behavior:** Single-square, low-confidence, and larger/ambiguous board changes retain three-frame confirmation. Existing recognition classification, legal reconciliation, orientation mapping, overlay capture masking, and motion-tracking behavior remain intact.
- **Strength preserved:** Maximum and Ultra keep their existing native Full engine, Threads/Hash resource profile, and unrestricted continuous search. No new predictive piece-movement tracking was added.
- Ultra reaches the device's reported CPU-core limit on cool, non-power-save devices instead of sharing Maximum's thread count.
- WebAssembly hash settings are cached so consecutive live positions do not repeatedly resize the table and discard useful transposition data.
- Maximum leaves additional CPU headroom for simultaneous screen recognition and overlay drawing.
- Elevated thermal status and battery saver lower the requested workload to help avoid sustained thermal pressure. Android exposes thermal status through the [PowerManager thermal APIs](https://developer.android.com/reference/android/os/PowerManager#getCurrentThermalStatus()).
- The overlay displays the active backend and native thread/hash configuration alongside the live depth/evaluation status.
- Live capture polls at approximately 35 ms and performs bounded recognition during active piece movement (at most once every 120 ms), then continues checking settled frames.
- Every live recognition result passes the Rust-backed structural position validator and occupied-square consistency check before it can advance the tracked game; invalid reads trigger a follow-up read and suppress stale arrows.
- Both sides of the same live game receive continuous, streaming analysis in Maximum and Ultra.
- A new trusted board position replaces the previous search; stale output from an old position remains guarded by the request-generation and FEN checks.
- Rust now performs bulk CIE-LAB conversion for the canonical board image in one JNI call, with the original Kotlin lookup-table converter retained as a fallback.
- Rust now performs the constrained army-material repair used when a visual misclassification creates impossible piece counts. Kotlin retains its original repair path when the native library is unavailable.
- Rust now combines White and Black attack-map generation with the structural board-plausibility result, reducing repeated JNI calls for a single `ChessPosition`.
- Native recognition and chess-position functions remain optional accelerators; Kotlin fallback and the Stockfish search engine remain in place.
- Maximum and Ultra retain continuous UCI analysis and live search updates while the engine is active.
- A newly submitted position/settings request takes priority over stale queued analysis work.
- The native inactivity watchdog cancels its scheduled guard when fresh UCI output arrives and when the search exits.
- The WASM inactivity check monitors engine event activity while polling.
- The recognition plausibility gate runs before game reconciliation, reducing the chance that an ambiguous visual frame changes the tracked game.
- Maximum and Ultra now have distinct native hash budgets instead of sharing the same upper ceiling.
- Added continuous UCI search for Maximum and Ultra. Search information can stream into the HUD while the engine is still thinking, including updated evaluation, depth, suggested move, and best-move arrow.
- A newly recognized board position stops the previous continuous search and starts analysis for the new position, preventing stale analysis from being treated as current.
- Added Rust-side validation for board size and piece symbols, exactly one king per side, piece/pawn count limits, pawn-rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Added Rust movement-geometry checks for knight, bishop, rook, queen, pawn, and king movement, including sliding-piece obstruction.
- Added cached Rust bitboard attack maps for pawn, knight, king, bishop, rook, and queen attacks, with Kotlin fallback if the native library is unavailable.
- Added Rust build targets for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
- Added a 64-position LRU analysis cache and reduced repeated image-buffer allocations to reduce repeated work.
- Added verification of the downloaded Stockfish archive and extracted executable using pinned SHA-256 values.
- Hardened the embedded web experience with HTTPS-only navigation, Android network security configuration, backup/data-extraction restrictions, secure-window protection, WASM origin/content-security isolation, and session-clearing controls.
The Teaching Elo slider and thinking level are separate controls. The slider is a strength handicap for supported modes; it does not certify a real-world Elo rating.
| Level | Behavior | v2.7 resource profile |
| :--- | :--- | :--- |
| **Fast** | Short player-turn search (about 200 ms), one principal variation | 1 native thread, 16 MB hash |
| **Balanced** | Uses configured thinking time and candidate count | Moderate CPU/hash allocation |
| **Maximum** | Continuous unrestricted search on the player's turn; one principal variation | Up to 8 native threads; adaptive native hash 64–256 MB |
| **Ultra** | Continuous unrestricted search on the player's turn; one principal variation | Up to 12 native threads; adaptive native hash 128–878 MB |
The **3200** slider endpoint is a UI strength setting, not a claim that the engine is rated 3200 Elo. Maximum and Ultra remove the Teaching Elo handicap and request unrestricted search. WASM is single-threaded and capped at 128 MB. On supported ARM64 devices, Maximum and Ultra prefer the native Full engine; on other devices, capability depends on whether the Full WASM fallback is installed. Deep continuous analysis can increase battery use and device temperature, and thermal throttling can reduce sustained performance.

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
## Rust and native architecture

The Rust core lives in the single source file `rust/chess-core/src/lib.rs`, with inline modules, and is exposed to Android through JNI as `libduckchess_core.so`. Rust owns the computationally intensive live pipeline: board localization and recognition support, position validation, attack-map and movement geometry, recognition evidence fusion, trusted-state transitions, live Stockfish scheduling, result freshness, and related performance-sensitive work. Kotlin remains the Android adapter for MediaProjection, permissions, lifecycle, process I/O, Accessibility dispatch, HUD/UI, and rendering.

The live engine scheduler deduplicates positions, prioritizes the newest board generation, cancels obsolete searches, and rejects stale results. The native state owner validates accepted board changes and controls publication; Kotlin transports and renders accepted results rather than duplicating those decisions. Stockfish remains the chess search engine.

The vision pipeline combines fast Rust board localization/cropping, predictive board tracking, square-recognition caching, periodic full localization and full CNN passes, batched CNN classification, and reusable image/JNI/capture/overlay buffers. Caches are bounded, confidence-gated, dimension/model-version checked, and periodically bypassed for fresh full recognition. Performance diagnostics cover capture conversion, JNI copies, localization, image preparation, overlay cleanup, CNN classification, total native processing, and cache activity.

Live-state correctness is generation-aware: older verification or engine work must not overwrite a newer board, apply stale corrections, or revive obsolete suggestions. Recognition remains subject to legal-position validation and trusted-state checks; temporary uncertainty should not replace a newer accepted state. The architecture is designed to keep verification off the live-critical path and preserve responsive board updates.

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

[Open the manual Android CI workflow](https://github.com/NullTax/DuckChessPlus/actions/workflows/android-ci.yml).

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
