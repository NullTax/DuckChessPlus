<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="DuckChess+ logo" width="96" />

# DuckChess+ — Android Live Analyzer (v2.8)

**Android chessboard recognition and live Stockfish analysis.**

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android)
![Language](https://img.shields.io/badge/Language-Kotlin%20%2B%20Rust-7F52FF?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%20%2F%20Full-black?style=flat-square)
![Version](https://img.shields.io/badge/Version-v2.8-blue?style=flat-square)

</div>

> Original project credit: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Android source lineage: [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).

## Download

- [Latest APK](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)
- [All releases](https://github.com/NullTax/DuckChessPlus/releases)
- Android 7.0+.

### APK size

The universal release package is approximately **100 MB** when it includes the official Stockfish 19 Android ARM64 Universal native executable (the upstream archive is approximately 99 MB). This is not the size of the app's Kotlin/Rust code alone. The earlier **~1.9 MB** figure was incorrectly mixed into the APK-size note; it is not the universal APK size. Actual package size varies by build and packaging.

## Our development work

This section records additions and modifications made during our DuckChess → DuckChess+ work. It intentionally does not claim inherited features from the original project as our own.

### New

- **Stockfish 19 Lite / Full selector:** Lite uses the Stockfish.js WebAssembly engine; Full uses the official Stockfish 19 Android ARM64 Universal native executable. A WASM Full fallback is used where supported if native ARM64 execution is unavailable.
- **Four thinking levels:** Fast, Balanced, Maximum, and Ultra.
- **v2.8 engine reliability work:** Hardened continuous-search cancellation, added native/WASM inactivity watchdogs, rejected incomplete continuous-search results, removed stale queued analysis requests, and separated Maximum/Ultra native resource budgets.
- **v2.8 recognition safety:** Rejects structurally invalid recognized board positions before they can alter the tracked game state, preserving the last trusted position when a frame is unclear.
- **Ultra mode:** Added as the highest unrestricted analysis level, with continuous search, up to 12 native threads, and an adaptive native hash ceiling of 878 MB.
- **Rust hybrid core:** Added a Rust library with JNI integration for board plausibility validation, movement geometry checks, and bitboard attack maps.
- **Manual Android CI:** Build workflow changed to manual dispatch so ordinary pushes do not automatically trigger costly Android builds.
- **Persistent signing support with test fallback:** CI can use configured persistent signing secrets, or generate a temporary test key when persistent secrets are absent.
- **Player-side override:** Added Auto / I'm White / I'm Black selection and persistence, plus a HUD indicator showing the resolved side and whether it was auto-detected or manually selected.

### Changes

- **English UI:** Translated the app interface from Vietnamese to English.
- **Engine upgrade:** Replaced the older Stockfish.js integration with Stockfish 19 while preserving the UCI analysis workflow and the ability to use a lightweight WASM engine.
- **Strength control:** Updated the Teaching Elo slider to approximately 200–3200. The 3200 endpoint is a UI handicap setting, not a certified or guaranteed real-world engine rating.
- **Thinking-level behavior:** Fast uses short, lightweight searches; Balanced uses configured thinking time and candidate count; Maximum and Ultra use continuous unrestricted search instead of a fixed short timer.
- **Maximum mode:** Continuous search with up to 8 native threads and an adaptive native hash budget based on one-third of Android's reported memory class (clamped to 96–512 MB).
- **Ultra mode:** Continuous search with up to 12 native threads and an adaptive native hash budget based on half of Android's reported memory class (clamped to 128–878 MB).
- **Resource limits:** Native hash is adaptive and capped at 878 MB; WASM hash is capped at 128 MB and remains single-threaded.
- **Focused deep-search output:** Maximum and Ultra use one principal variation; other supported multi-line modes can show multiple candidate lines/arrows.
- **Repository:** Moved ongoing Android development into the dedicated [NullTax/DuckChessPlus](https://github.com/NullTax/DuckChessPlus) repository on `main`.

### Fixes

- Corrected cases where White/Black orientation or mid-game synchronization caused the wrong side to be treated as the player.
- Added a pre-reconciliation plausibility check to reduce false board updates from ambiguous captures, promotions, and sparse endgame frames.
- Added manual side selection for cases where automatic side detection is wrong or ambiguous.
- Improved board tracking for portrait layouts and pages where the board shifts while scrolling.
- Addressed Lichess board recognition for olive-green move highlights and castling.
- Fixed the analyzer becoming stuck on “Waiting for opponent” after captures.
- Reduced false piece recognition caused by king-crown artwork and red check-border effects in low-piece endgames.
- Added recognition/display handling for promotion to Queen, Knight, Rook, or Bishop, including promotion labels in move arrows and the HUD.
- Added native Stockfish architecture and pinned SHA-256 verification checks to prevent an incorrect or corrupted engine binary from silently being packaged.
- Updated CI signing behavior to support persistent credentials or a temporary test key. APKs signed with different keys are not mutually update-compatible.

### Improvements and extra behavior

- Added continuous UCI search for Maximum and Ultra. Search information can stream into the HUD while the engine is still thinking, including updated evaluation, depth, suggested move, and best-move arrow.
- Fixed a stop-before-go race in both native and WASM search startup: if a newer position/settings request arrives while a search is being started, the newly issued search is immediately stopped instead of being left running and blocking newer work.
- Coalesced queued analysis requests so stale board positions do not build up behind a long-running continuous search; the latest recognized position takes priority.
- Added a 45-second continuous-search inactivity watchdog for native Stockfish. If the native UCI stream goes silent, the process is torn down to release the blocked reader/worker rather than leaving analysis apparently paused.
- Added matching inactivity detection for the WASM engine; repeated silent polling now triggers engine recovery instead of waiting through the full 24-hour continuous-search ceiling.
- Prevented a stalled continuous search from publishing a partial snapshot as if it were a clean completed result; continuous searches must receive `bestmove` after stop before being accepted.
- Added a structural board-recognition gate before game reconciliation. Invalid FEN or implausible piece counts are rejected, and manual sync reports that recognition is uncertain rather than replacing the last trusted game state.
- Split Maximum and Ultra native hash budgets so Ultra can use a larger adaptive hash ceiling while Maximum leaves more memory headroom for Android, the overlay, and the host chess app.
- A newly recognized board position stops the previous continuous search and starts analysis for the new position, preventing stale analysis from being treated as current.
- Added Rust-side validation for board size and piece symbols, exactly one king per side, piece/pawn count limits, pawn-rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Added Rust movement-geometry checks for knight, bishop, rook, queen, pawn, and king movement, including sliding-piece obstruction.
- Added cached Rust bitboard attack maps for pawn, knight, king, bishop, rook, and queen attacks, with Kotlin fallback if the native library is unavailable.
- Added Rust build targets for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
- Added a 64-position LRU analysis cache and reduced repeated image-buffer allocations to reduce repeated work.
- Added verification of the downloaded Stockfish archive and extracted executable using pinned SHA-256 values.
- Hardened the embedded web experience with HTTPS-only navigation, Android network security configuration, backup/data-extraction restrictions, secure-window protection, WASM origin/content-security isolation, and session-clearing controls.

## Inherited project functionality

The original DuckChess/Android project already contained chessboard recognition and overlay/analyzer functionality before our Stockfish 19 and DuckChess+ changes. Existing functionality that we retained or worked around should not be read as a feature we originally created. Examples include the general floating-overlay concept, chessboard display/recognition foundations, and pre-existing opening or move-display content. Individual recognition and synchronization fixes listed above are the changes we made to that baseline.

## Thinking levels and Elo

The Teaching Elo slider and thinking level are separate controls. The slider is a strength handicap for supported modes; it does not certify a real-world Elo rating.

| Level | Behavior | Resource profile |
| :--- | :--- | :--- |
| **Fast** | Short player-turn search (about 200 ms), one principal variation | 1 native thread, 16 MB hash |
| **Balanced** | Uses configured thinking time and candidate count | Moderate CPU/hash allocation |
| **Maximum** | Continuous unrestricted search on the player's turn; one principal variation | Up to 8 native threads; adaptive native hash 96–512 MB |
| **Ultra** | Continuous unrestricted search on the player's turn; one principal variation | Up to 12 native threads; adaptive native hash 128–878 MB |

Maximum and Ultra stream search updates while running. A newly detected board position cancels/restarts the search. **512 MB (Maximum) and 878 MB (Ultra) are ceilings, not forced reservations**; actual native hash depends on Android's reported memory class and the engine profile. WASM is single-threaded and capped at 128 MB. Deep continuous analysis can increase battery use and device temperature.

The **3200** slider endpoint is a UI strength setting, not a claim that the engine is rated 3200 Elo. Maximum and Ultra remove the Teaching Elo handicap and request unrestricted search.

## Rust hybrid core

The Rust library is in `rust/chess-core` and is accessed from Kotlin through JNI. It handles selected position-validation, movement-geometry, and attack-map tasks. Kotlin fallback remains available when the native library cannot load. This is an incremental hybrid component, not a complete legal-move implementation or chess search engine; Stockfish remains responsible for search and move selection.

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
- The embedded web experience uses HTTPS navigation, network security configuration, backup/data-extraction restrictions, secure-window protections, and session controls.
- The Stockfish WASM runtime uses origin/content-security isolation.

## Credits and licensing

- [Original DuckChess project](https://github.com/duckconvitt/duckchess).
- [Android source lineage](https://github.com/NullTax/duckchess-android).
- [Stockfish](https://stockfishchess.org/) and [official Stockfish 19 Android ARM64 Universal release](https://github.com/official-stockfish/Stockfish/releases/tag/sf_19), GNU GPL v3.0.
- [Stockfish.js](https://github.com/nmrugg/stockfish.js), used for Lite and WASM compatibility. See the bundled license notice and upstream terms.

DuckChess+ is an independent community adaptation and is not an official Stockfish or Chess.com product.
