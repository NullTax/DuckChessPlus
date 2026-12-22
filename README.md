<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="DuckChess+ logo" width="96" />

# DuckChess+ — Android Live Analyzer

**Android chessboard recognition and live Stockfish analysis.**

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android)
![Language](https://img.shields.io/badge/Language-Kotlin%20%2B%20Rust-7F52FF?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%20%2F%20Full-black?style=flat-square)
![Current version](https://img.shields.io/badge/Current-v2.8-blue?style=flat-square)

</div>

> Original project credit: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Android source lineage: [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).

## Download

- [Latest APK](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)
- [All releases](https://github.com/NullTax/DuckChessPlus/releases)
- Android 7.0+.

### APK size

The universal release package is approximately **100 MB** when it includes the official Stockfish 19 Android ARM64 Universal native executable (the upstream archive is approximately 99 MB). This is not the size of the app's Kotlin/Rust code alone. The earlier **~1.9 MB** figure was incorrectly mixed into the APK-size note; it is not the universal APK size. Actual package size varies by build and packaging.

---

# Version history

The version sections below are intentionally **separate and cumulative only as release history**. Version 2.8 has its own change record above version 2.7. The two versions are not merged into one feature list: v2.7 records the state and work of that release, while v2.8 records the additional changes made after it.

# DuckChess+ v2.8 — current development

This section contains **only v2.8 additions, changes, fixes, and extra behavior** made on top of the v2.7 baseline.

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

## v2.8 verification status

The v2.8 source changes have been committed to the `main` branch. They have **not yet been confirmed by a fresh successful Android CI build or a complete on-device test cycle**. In particular, the following still require verification:

- Maximum remains active and keeps publishing recommendations throughout a full game.
- Ultra continues streaming analysis and recovers cleanly after a genuine engine stall.
- Rapid board changes cancel old searches and publish only current-position recommendations.
- Native and WASM recovery paths work without leaving the analyzer stuck.
- Recognition safeguards behave correctly around captures, promotions, castling, orientation changes, and sparse endgames.
- Long-session memory use, device temperature, and battery consumption remain acceptable.

---

# DuckChess+ v2.7 — previous release baseline

This is the **separate v2.7 record**. It preserves the feature and development details that existed before the v2.8 reliability and resource changes above. Do not interpret v2.8 fixes as if they were already part of v2.7.

## New in v2.7

- **Stockfish 19 Lite / Full selector:** Lite uses the Stockfish.js WebAssembly engine; Full uses the official Stockfish 19 Android ARM64 Universal native executable. A WASM Full fallback is used where supported if native ARM64 execution is unavailable.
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

The **3200** slider endpoint is a UI strength setting, not a claim that the engine is rated 3200 Elo. Maximum and Ultra remove the Teaching Elo handicap and request unrestricted search. WASM is single-threaded and capped at 128 MB. Deep continuous analysis can increase battery use and device temperature.

---

# Technical details

## Stockfish 19 integration

- Lite Stockfish.js 19 WASM is downloaded during Gradle `preBuild`.
- Full mode downloads the official Stockfish 19 Android ARM64 Universal archive on demand.
- Full native executable path: `app/src/main/jniLibs/arm64-v8a/libstockfish.so`.
- Full native mode launches the executable on ARM64; supported non-ARM64 configurations use the WASM fallback.
- Pinned SHA-256:
  - Archive: `ebb24051aa4a222b4daaf049b882ecf1163d370c128fe02316602643f4d5e426`
  - Executable: `ffd8fc2004d3d19f9fdab95d84c92709aea92e8d3af405eda0b281b23cf1daf8`
- `extractNativeLibs=true` and `useLegacyPackaging=true` are used for native executable packaging.

## Rust hybrid core

The Rust library is in `rust/chess-core` and is accessed from Kotlin through JNI. It handles selected position-validation, movement-geometry, and attack-map tasks. Kotlin fallback remains available when the native library cannot load. This is an incremental hybrid component, not a complete legal-move implementation or chess search engine; Stockfish remains responsible for search and move selection.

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
