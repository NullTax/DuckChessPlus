<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="DuckChess+ logo" width="96" />

# DuckChess+ — Android Live Analyzer (v2.7)

**Android live chessboard recognition, position analysis, and Stockfish recommendations**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Language-Kotlin%20%2B%20Rust-7F52FF?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%20%2F%20Full-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v2.7-D9FF61?style=flat-square)

</div>

> **Intended use:** Learning, position analysis, opening practice, and tactical training. Do not use live assistance to cheat in rated games.
>
> Original project credit: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Android source lineage: [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).

---

## Download & installation

- **Latest APK:** [DuckChessPlus.apk](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)
- **Releases:** [DuckChessPlus releases](https://github.com/NullTax/DuckChessPlus/releases)
- **Supported Android versions:** Android 7.0+; Android 12–15+ overlay behavior is supported.
- **Emulators:** BlueStacks and LDPlayer are supported, subject to their screen-capture and architecture capabilities.

### APK size clarification

The universal release package is approximately **100 MB** when it includes the official Stockfish 19 Android ARM64 Universal native executable (the upstream engine archive is approximately 99 MB). This is the full distributable package size class, not the size of the Kotlin/Rust application code alone. The previously quoted **~1.9 MB** figure was incorrectly placed beside the APK-size claim in an earlier README; it is not the size of the universal APK and is not presented here as an APK size. Actual release size can vary by packaging and build.

### Ways to use the analyzer

1. **Play Now in App:** Open a supported Chess.com or Lichess web chessboard inside DuckChess+. The embedded web experience uses HTTPS-only navigation, secure-window protections, and session handling.
2. **Floating overlay:** Use the floating analyzer over a browser or chess app that permits screen capture. Overlay touch-through behavior was added for Android 12/13/14/15+.
3. **Recognition tips:** Keep the board visible, use standard board/piece themes where possible, and collapse the settings panel if it covers the board.

---

## What's new & key features — v2.7

### New

- **Stockfish 19 Lite and Full modes.** Lite uses the Stockfish.js WebAssembly engine. Full uses the official Stockfish 19 Android ARM64 Universal native executable, with a WASM Full fallback for unsupported architectures where available.
- **Four thinking levels:** Fast, Balanced, Maximum, and Ultra.
- **Ultra thinking level:** Unrestricted engine search with continuous live updates, up to 12 native threads, and an adaptive hash ceiling of 878 MB.
- **Continuous Maximum analysis:** Maximum also uses unrestricted continuous search, up to 8 native threads, and an adaptive hash ceiling of 878 MB.
- **Rust hybrid chess core:** Native Rust board validation, move-geometry checks, and bitboard attack-map generation through JNI, with Kotlin fallback.
- **Playing-side selection:** Auto, I'm White, and I'm Black. The selection is saved between app launches.
- **Floating HUD side indicator:** Shows the resolved playing side and whether it came from Auto detection or a manual selection.
- **In-app chess web experience:** Chess.com and Lichess can be opened in the app rather than requiring a separate external chess app.

### Changes

- **English localization:** Replaced the original Vietnamese UI text with English throughout the Android app.
- **Engine architecture:** Retained the UCI analysis interface while upgrading the engine integration to Stockfish 19, including native ARM64 Full mode and the Lite WASM option.
- **Elo control:** The Teaching Elo slider spans approximately **200–3200**, with 3200 representing the top/Maximum end of the slider. This is a configurable playing-strength handicap, not a promise of a real-world rating. Maximum and Ultra remove the Elo handicap and request unrestricted Stockfish search.
- **Thinking behavior:** Fast uses short searches; Balanced uses the configured thinking time and candidate count; Maximum and Ultra use continuous UCI search on the player's turn rather than waiting for a fixed thinking timer to expire.
- **Live feedback:** During continuous search, the HUD, evaluation, depth, suggested move, and best-move arrow can update while the engine is still thinking. A changed board position causes the previous search to be stopped and a new search to begin.
- **Resource profiles:** Fast uses a light CPU/hash profile; Balanced uses a moderate profile; Maximum and Ultra use larger native resource budgets. Native hash is adaptive and capped at 878 MB; WASM hash is capped at 128 MB and remains single-threaded.
- **Candidate display:** The floating HUD can show up to six candidate arrows in the multi-line analysis modes. Maximum and Ultra prioritize one principal variation for focused continuous searching.
- **Build workflow:** Android CI is manually started rather than automatically building on every push. The workflow builds Android artifacts and runs the Rust checks as configured.
- **Repository organization:** Migrated the Android project into the dedicated `NullTax/DuckChessPlus` repository, with the Android source maintained on `main`.

### Fix

- Improved White/Black orientation handling and mid-game synchronization so the analyzer is less likely to treat the wrong side as the player.
- Added explicit player-side override to correct cases where automatic orientation detection cannot reliably infer which side the user is playing.
- Improved automatic 8×8 board location and tracking in portrait layouts, including boards that move while a web page scrolls.
- Improved Lichess Android recognition for olive-green legal-move highlights and castling.
- Fixed a stuck “Waiting for opponent” state after captures.
- Reduced false recognition from king-crown graphics and red check-border effects in low-piece endgames, particularly when kings approach one another.
- Added promotion-piece identification and display for Queen, Knight, Rook, and Bishop, including promotion labels on arrows and in the floating HUD.
- Added checks around the native Stockfish binary: architecture and pinned SHA-256 verification during the build.
- Fixed the CI signing setup so a build can use configured persistent signing credentials or a temporary test key when persistent secrets are not configured. A temporary-key APK is not update-compatible with an APK signed by a different key.

### Improvements

- Improved board and piece recognition, orientation normalization, capture/highlight handling, and arrow placement.
- Added a lightweight floating HUD with suggested moves, evaluation display, and collapse-to-logo behavior.
- Added move-category markers including Brilliant (!!), Best (★), Good (✓), and Premove.
- Added an adaptive evaluation bar and configurable arrow display/opacity.
- Added 45+ White and Black opening choices, including London System, Dog Gambit, Bongcloud, Stafford, and Alien Gambit. Alien Gambit includes its dedicated forced Knight-sacrifice recommendation behavior.
- Reduced repeated image-buffer allocations and added a 64-position LRU analysis cache to lower CPU and memory pressure.
- Added native Stockfish checksum validation and executable packaging for ARM64.
- Expanded Rust board plausibility validation: exactly one king per side, piece-count limits, pawn-rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Expanded Rust move-geometry validation for knight, bishop, rook, queen, pawn, and king movement, including unobstructed sliding paths.
- Added cached native bitboard attack maps for board attack/check analysis, while retaining Kotlin fallback when the Rust library cannot load.
- Added Rust build targets for `arm64-v8a`, `armeabi-v7a`, and `x86_64`.
- Hardened the embedded web experience with HTTPS-only navigation, network security configuration, backup/data-extraction restrictions, secure-window protection, overlay protections, strict WebAssembly origin/content-security isolation, and session-clearing controls.

---

## Thinking levels and Elo

The Teaching Elo slider and thinking level are separate controls. The slider is a strength handicap for supported modes; it does not measure or certify a FIDE/Elo rating.

| Level | Search behavior | Resource profile |
| :--- | :--- | :--- |
| **Fast** | Short player-turn search (about 200 ms), one principal variation | 1 native thread, 16 MB hash |
| **Balanced** | Uses configured thinking time and candidate count | Moderate CPU/hash allocation |
| **Maximum** | Unrestricted continuous search on the player's turn; one principal variation | Up to 8 native threads; adaptive native hash up to 878 MB |
| **Ultra** | Unrestricted continuous search on the player's turn; one principal variation | Up to 12 native threads; adaptive native hash up to 878 MB |

Maximum and Ultra do not wait for a fixed timer to expire before publishing analysis updates. The engine streams updated search information while it runs. A newly detected board position cancels/restarts the search so recommendations can follow the current position.

**878 MB is an upper ceiling, not a forced reservation.** Actual hash allocation depends on Android's reported app memory class and the native engine profile. WASM remains single-threaded and its hash is capped at 128 MB. Continuous deep analysis can increase battery use and device temperature; actual depth and playing strength depend on the hardware, position, and thermal conditions.

The **3200** slider endpoint is a UI strength setting, not a claim that the engine is rated 3200 Elo. Maximum and Ultra remove the Teaching Elo limit and use the unrestricted engine profile.

---

## Rust hybrid core

The Rust library lives in `rust/chess-core` and is accessed from Kotlin through JNI. It currently handles selected chess-position validation and attack-analysis work:

- Piece movement geometry for knight, bishop, rook, queen, pawn, and king.
- Sliding-piece path obstruction checks.
- Board plausibility checks: board length and piece alphabet, exactly one king per side, piece and pawn count limits, pawn rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Bitboard attack-map generation for pawns, knights, kings, bishops, rooks, and queens.
- Native unit tests for geometry, validation, and attack-map behavior.

Kotlin retains fallback behavior for JVM tests and devices where the native library is unavailable. Rust is an incremental hybrid component, **not** a replacement chess search engine or a claim of a complete legal-move implementation. Stockfish remains responsible for search and move selection.

---

## Security and signing notes

- The embedded web experience enforces HTTPS navigation and uses Android network security configuration.
- App backup/data-extraction restrictions and secure-window protections are enabled for sensitive web sessions.
- The embedded Stockfish WASM runtime uses an isolated origin and restrictive content-security policy.
- Release signing supports configured persistent credentials. Temporary CI signing is for test builds only and produces APKs that cannot update installations signed with a different key.
- Do not commit keystores, passwords, signing properties, or other private signing credentials to the repository.

---

## Build from source

Requirements: **JDK 17–21**, Android SDK (compile SDK 35), and the Rust/Android NDK toolchain required by the Gradle build.

```bash
# Run the Android unit tests
./gradlew testDebugUnitTest

# Build the release APK (downloads/verifies the official native Stockfish archive as configured)
./gradlew assembleRelease

# Run Rust tests from the Rust crate
cd rust/chess-core
cargo test
```

The GitHub Actions Android CI workflow is manually dispatched:

[Open Android CI workflow](https://github.com/NullTax/DuckChessPlus/actions/workflows/android-ci.yml)

---

## Credits & licensing

- **Original DuckChess project:** [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Original project credit is retained; DuckChess+ is an Android adaptation and enhancement.
- **Android source lineage:** [NullTax/duckchess-android](https://github.com/NullTax/duckchess-android).
- **Stockfish:** [Stockfish](https://stockfishchess.org/) by the Stockfish authors, distributed under GNU GPL v3.0.
- **Official Stockfish 19 native engine:** [official-stockfish/Stockfish](https://github.com/official-stockfish/Stockfish), Android ARM64 Universal release `sf_19`. The build verifies the downloaded archive and executable with pinned SHA-256 checksums.
- **Stockfish.js:** [nmrugg/stockfish.js](https://github.com/nmrugg/stockfish.js), used for Lite and non-ARM64 compatibility. See the bundled `COPYING-stockfish.js.txt` license notice and upstream release terms.

DuckChess+ is an independent community adaptation and is not an official Stockfish or Chess.com product.
