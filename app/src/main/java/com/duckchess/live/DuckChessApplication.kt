package com.duckchess.live

import android.app.Application
import com.duckchess.live.storage.ChessPlusStorage

/**
 * Installs crash capture before any Activity or service initialization.
 * The handler delegates to Android's previous handler after synchronously
 * persisting the bounded report.
 */
class DuckChessApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ChessPlusStorage.installCrashHandler(this)
    }
}
