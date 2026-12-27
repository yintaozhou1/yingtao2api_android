-keep class io.github.neoruaa.glasmio.glass.LiquidMenuNativeField { *; }

# WebView JS bridges (e.g. Raccoon 滑块验证的 AndroidBridge)
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

