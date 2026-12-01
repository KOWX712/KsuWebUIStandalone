-repackageclasses
-allowaccessmodification
-overloadaggressively
-renamesourcefileattribute

# WebView JavaScript bridges are looked up by name at runtime.
-keep class io.github.a13e300.ksuwebui.webui.WebViewInterface { *; }
-keep class io.github.a13e300.ksuwebui.webui.WebUIDownloadInterface { *; }
-keep class io.github.a13e300.ksuwebui.webui.file.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
