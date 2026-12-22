<div align="center">

<img src="app/src/main/res/drawable-nodpi/duckchess_logo.png" alt="duckchess logo" width="96" />

# DuckChess+ — Android Live Analyzer (`v2.6`)

**Real-time live chess analysis assistant for Android devices and emulators (BlueStacks / LDPlayer)**

![Platform](https://img.shields.io/badge/Platform-Android%207.0--15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Language](https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/Engine-Stockfish%2019%20Lite%2FFull-black?style=flat-square)
![Release](https://img.shields.io/badge/Version-v2.7-D9FF61?style=flat-square)

</div>

> [!NOTE]
> **Intended use:** Learning, position analysis, opening practice, and tactical training. Do not use to cheat in rated online games.
> - **Windows PC** version: [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess)

---

## Download & Quick Install (`DuckChessPlus.apk`)

1. Download the file directly **[`DuckChessPlus.apk` (Latest version `v2.6`)](https://github.com/NullTax/DuckChessPlus/releases/latest/download/duckchess-live.apk)** or view all releases in **[Releases](https://github.com/duckconvitt/duckchess-android/releases)**.
2. Install on Android phones (Android 7.0 – Android 15+, lightweight universal package `~100 MB` with native ARM64 Stockfish 19 R8-optimized and compatible with all supported CPU architectures `arm64`, `armv7`, `x86_64`) or drag and drop the file `.apk` into the **BlueStacks / LDPlayer**.
3. **2 Flexible operating modes (`v2.6`)**:
   - **🌐 Play Now in App (Chess.com / Lichess — Recommended)**: Open a web chessboard directly inside **DuckChess+** (HTTPS-only security, permanently enables `FLAG_SECURE` protection against Recent Apps screenshots, supports smooth Google 2FA sign-in and clears original SSO cookies after sign-in) — **no screen-capture permission required**, **avoids black screens (`FLAG_SECURE`)** unlike the standalone Chess.com app!
   - **▶ Floating Overlay Outside the App**: Use over the browser **Chrome** or chess apps that do not block screen capture; version `v2.3` fully enabled touch-through interaction on **Android 12 / 13 / 14 / 15+**.
4. **Tips for reliable board recognition**: For best results, keep **the default board and piece themes** and collapse the settings panel `⚙` to avoid covering the chessboard.

5. **Stockfish 19 engine selection**: Choose **Lite** (compact Stockfish.js WASM) or **Full** (official Stockfish 19 Android ARM64 Universal native executable with CPU-feature auto-detection). Full is packaged for ARM64 devices; non-ARM64 emulators use the WASM engine and can optionally download the Stockfish.js Full fallback. The native Full executable is verified by SHA-256 during the build.

6. **Thinking levels — Fast / Balanced / Maximum / Ultra**:
   - **Fast** keeps analysis responsive with a lightweight resource profile.
   - **Balanced** uses the configured thinking time and candidate lines.
   - **Maximum** and **Ultra** remove the Elo handicap and run continuous UCI search on the player's turn. The HUD, evaluation, depth and best-move arrow update while Stockfish thinks; search is stopped and restarted when a new board position is detected.
   - Both native profiles use up to 878 MB of adaptive hash based on Android's reported app memory class. Maximum uses up to 8 threads; Ultra up to 12. WASM hash is capped at 128 MB and remains single-threaded. The 878 MB figure is a ceiling, not a forced allocation. Long continuous searches can increase heat and battery use.

7. **Floating HUD player side**: Displays the resolved playing side (White/Black) and whether it is automatically detected or manually selected.7. **Rust hybrid core**: Rust provides native board validation, move-geometry checks, and cached bitboard attack maps through JNI. Kotlin retains a fallback when the native library is unavailable. Stockfish remains responsible for chess search and move selection.

---

## What's New & Key Features (`v2.7`)

| Feature group | Details |
| :--- | :--- |
| **1. Comprehensive Security Hardening & Smooth Google 2FA Sign-In (`v2.4`)** | • Enforces `HTTPS` + `network_security_config.xml` (blocks user-installed CAs and MITM), prevents cookie extraction (`allowBackup="false"` + `data_extraction_rules`), permanently enables `FLAG_SECURE` protects against Recent Apps screenshots and tapjacking (`HIDE_OVERLAY_WINDOWS`).<br>• Supports Google/Apple 2FA sign-in inside the app without launching the external Chess.com app, automatically hides arrows while entering passwords and **automatically clears original SSO cookies** after sign-in; adds the button **`🔒 Clear Chess Website Session`** on the main screen.<br>• Fully isolates Stockfish WASM using a random 128-bit origin and strict CSP, R8 obfuscation + signing `v2 + v3` (mitigates the Janus vulnerability) keeping the APK as small as **`~1.9 MB`**. |
| **2. 100% Automatic — Black Side & Endgame Support** | • Automatically locates the chessboard 8×8 in portrait orientation and tracks it while scrolling web pages and normalizes **Black / White** orientation detection including mid-game synchronization.<br>• Filters king-crown and red check-border noise in low-piece endgames when the kings approach each other. |
| **3. Lichess Fixes & Promotion Display** | • Accurately detects olive-green highlights and castling on **Lichess Android**, fixes the stuck *"Waiting for opponent"* state after captures.<br>• Clearly displays promotion-piece markers (**`=Q`, `=N`, `=R`, `=B` — Queen/Knight/Rook/Bishop**) at the start of arrows and on the floating HUD. |
| **4. Low-End Device Optimization & ELO Slider** | • Reuses image buffers `0-allocation` + **LRU Cache 64 positions** reducing RAM/CPU load on low-end devices.<br>• Standardizes the slider **Realtime ELO** (`200 → Maximum`) for the Stockfish WASM engine. |
| **5. Lightweight Floating HUD & 45+ Openings (`⚙`)** | • Displays **Suggested move arrows** (up to **6 candidate moves**: `!!` Brilliant, `★` Best, `✓` Good, Premove) and the **Adaptive Eval Bar**.<br>• Integrates **45+ White / Black openings** (including **Alien Gambit** forced one-arrow Knight sacrifice, **London System**, **Dog Gambit**, **Bongcloud**, **Stafford**...).<br>• Tap **`−`** to collapse completely into the floating **DuckChess+ logo badge**. |

---

## Build from Source

Requirements: **JDK 17–21** and **Android SDK (`compileSdk 35`)**.

```bash
# Run all 38 JUnit test suites (Vision, Lichess, Endgame, Black Sync, Promotion, Alien Gambit & Security Hardening)
./gradlew testDebugUnitTest

# Build the universal release APK (includes the official ~100 MB native ARM64 Stockfish 19 engine)
./gradlew assembleRelease
```


## Credits & Licensing

- **Original DuckChess project:** adapted from [duckconvitt/duckchess](https://github.com/duckconvitt/duckchess). Original project credit is retained; DuckChess+ is the Android adaptation and enhancement.
- **Stockfish engine:** [Stockfish](https://stockfishchess.org/) by the Stockfish authors, distributed under the GNU General Public License v3.0.
- **Official Stockfish 19 native engine:** [official-stockfish/Stockfish](https://github.com/official-stockfish/Stockfish), Android ARM64 Universal release `sf_19`. The build downloads and SHA-256 verifies the official executable.
- **Stockfish.js fallback:** [nmrugg/stockfish.js](https://github.com/nmrugg/stockfish.js), used for Lite and non-ARM64 compatibility. See the bundled `COPYING-stockfish.js.txt` license notice and upstream release terms.

DuckChess+ is an independent community adaptation and is not an official Stockfish or Chess.com product.

## Thinking levels

Choose a search profile independently of the Teaching Elo slider:

- **Fast:** short 200 ms player-turn searches, one principal variation, one native thread, and a 16 MB hash.
- **Balanced (default):** uses the configured thinking time and candidate count, with a modest CPU/hash profile.
- **Maximum:** removes the Teaching Elo limit, searches for up to 30 seconds on the player's turn, requests up to six candidate lines, and scales native Stockfish threads and hash to the device's available CPU and memory budget. The WASM build also receives the larger hash profile.

Maximum is a resource-intensive analysis mode; actual search depth and speed depend on the device and position.

## Rust chess core

DuckChess+ includes an Android Rust native library (`rust/chess-core`) through JNI. The Rust core now provides:
- Piece movement-geometry checks, including unobstructed sliding paths.
- Board plausibility validation: exactly one king per side, legal piece-count ceilings, pawn-rank restrictions, promotion-count feasibility, and non-adjacent kings.
- Native unit tests for movement geometry and board validation.

The Kotlin implementation remains the fallback for JVM tests and devices where the native library cannot be loaded. The Android build compiles Rust for **arm64-v8a**, **armeabi-v7a**, and **x86_64**; the manual GitHub Actions workflow runs `cargo test` before packaging.

This remains an incremental hybrid architecture: Android UI and lifecycle stay in Kotlin, and upstream Stockfish remains the actual search engine. Rust handles selected validation work rather than replacing Stockfish or claiming to be a complete legal chess engine.
