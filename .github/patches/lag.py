def edit(p, pairs):
    s = open(p).read()
    for old, new in pairs:
        assert s.count(old) == 1, (old[:60], s.count(old))
        s = s.replace(old, new)
    open(p, 'w').write(s)

e = 'app/src/main/java/com/duckchess/live/engine/StockfishUciEngine.kt'
s = open(e).read()
s = s.replace('private var appliedHashOverride: Int? = null', 'private var appliedHashKey: String? = null')
a = s.index('        if (effectiveHashOverride != appliedHashOverride ||')
b = s.index('    private fun ensureStarted(', a)
s = s[:a] + '''        // Hash is set once. Free RAM moves constantly and resizing mid-game stalls the device,
        // so only a settings change or a system low-memory signal may change it.
        val key = "$level/$effectiveHashOverride"
        val mustShrink = hashMb < configuredNativeHashMb && systemLowOnMemory()
        if ((key != appliedHashKey || mustShrink) && hashMb != configuredNativeHashMb) {
            if (!NativeStockfishTransport.write(handle, "setoption name Hash value $hashMb")) return false
            configuredNativeHashMb = hashMb
        }
        appliedHashKey = key
        return true
    }

    private fun systemLowOnMemory(): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo()
        return runCatching { manager.getMemoryInfo(info); info.lowMemory }.getOrDefault(false)
    }

''' + s[b:]
a = s.index('            appliedHashOverride = hashMbOverride.takeUnless {')
b = s.index('}\n', a) + 2
s = s[:a] + '''            val startLevel = SettingsStore.get(context).settings.thinkingLevel
            appliedHashKey = "$startLevel/${hashMbOverride.takeUnless { startLevel == "maximum" || startLevel == "ultra" }}"
''' + s[b:]
assert 'appliedHashOverride' not in s
open(e, 'w').write(s)

edit('app/src/main/java/com/duckchess/live/service/LiveCaptureService.kt', [(
    '        if (result.requestSync) {\n            syncPending = true\n',
    '        // One sync at a time: another request would discard the scan that is already running.\n        if (result.requestSync && !syncPending) {\n            syncPending = true\n')])
