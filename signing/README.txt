# Local Android signing

This directory is the supported location for local signing configuration.

1. Copy `keystore.properties.example` to `keystore.properties`.
2. Fill in the paths and values for a keystore you control.
3. Keep the actual keystore and `keystore.properties` out of Git.

The Gradle build reads signing properties in this order:
- `~/.android/duckchess-signing.properties`
- `signing/keystore.properties`
- repository-root `keystore.properties`

GitHub Actions release signing uses repository Actions secrets and a temporary runner path; it does not read local files from this directory.

**Do not put an exposed or previously published keystore in this repository.** If the old key signed releases already distributed to users, coordinate key rotation before replacing it.
