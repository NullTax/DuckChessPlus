p='app/src/main/java/com/duckchess/live/engine/StockfishUciEngine.kt'; s=open(p).read()
def sub(old,new):
    global s
    assert s.count(old)==1,(old[:70],s.count(old)); s=s.replace(old,new)
sub('    private var configuredWasmSkill: Int = -1\n','    private var configuredWasmSkill: Int = -1\n    private var appliedHashOverride: Int? = null\n')
a=s.index('                val desiredProfile = resourceProfile(hashMbOverride)\n')
b=s.index('            destroyProcess()\n        }\n        val requestedBinary', a)
s=s[:a]+'''                if (applyResourceProfile(existing, hashMbOverride)) {
                    Log.i("DuckChessEngine", "native_process_reused warmReadyMs=${SystemClock.elapsedRealtime() - launchStartedAtMs} threads=${configuredNativeThreads} hashMb=${configuredNativeHashMb}")
                    return true
                }
            }
'''+s[b:]
sub('            configuredNativeHashMb = startup.optInt("hash_mb", profile.second)\n','            configuredNativeHashMb = startup.optInt("hash_mb", profile.second)\n            appliedHashOverride = hashMbOverride\n')
sub('    private fun ensureStarted(nativeEngineVersion','''    /**
     * Updates the running, idle engine in place instead of restarting it. Free RAM moves
     * constantly, so Hash is only resized when the setting changes or it is off by over 2x.
     */
    private fun applyResourceProfile(handle: Long, hashMbOverride: Int?): Boolean {
        val (threads, hashMb) = resourceProfile(hashMbOverride)
        if (threads != configuredNativeThreads) {
            if (!NativeStockfishTransport.write(handle, "setoption name Threads value $threads")) return false
            configuredNativeThreads = threads
        }
        if (hashMbOverride != appliedHashOverride ||
            configuredNativeHashMb !in (hashMb / 2)..(hashMb * 2)
        ) {
            if (!NativeStockfishTransport.write(handle, "setoption name Hash value $hashMb")) return false
            configuredNativeHashMb = hashMb
            appliedHashOverride = hashMbOverride
        }
        return true
    }

    private fun ensureStarted(nativeEngineVersion''')
open(p,'w').write(s)
