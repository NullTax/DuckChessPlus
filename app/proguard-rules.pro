# Preserve JNI entry points for the Rust-owned native Stockfish controller.
-keep class com.duckchess.live.engine.NativeStockfishTransport { *; }
-keep class com.duckchess.live.service.NativeLivePipeline { *; }

# Preserve WebView @JavascriptInterface bridge methods (WebViewStockfishEngine)
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Strip verbose/debug/info Log calls across all bundled libraries in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# The detached Wireless Debugging helper is launched by class name via app_process.
-keep class com.duckchess.live.debug.DetachedHelper { public static void main(java.lang.String[]); }
