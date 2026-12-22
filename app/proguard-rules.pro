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
