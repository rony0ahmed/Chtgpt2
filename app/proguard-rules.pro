-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively

# Strip all android.util.Log calls in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}

# Preserve WebView @JavascriptInterface bridges used by Page, Worker, and Extension runtimes
-keepattributes JavascriptInterface,Annotation
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.example.engine.ExtensionJsBridge { *; }
-keep class com.example.engine.TabRuntimeBridge$PageScriptBridge { *; }
-keep class com.example.engine.TabRuntimeBridge$WorkerJsBridge { *; }

# Preserve BuildConfig fields and Security models
-keep class com.example.BuildConfig { *; }

# Keep realistic decoy DEX packages visible while real gate and sharded scripts repackage into o.*
-keep class com.example.license.** { *; }
-keep class com.example.auth.** { *; }
-keep class com.example.activation.** { *; }
-keep class com.example.scripts.** { *; }

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
