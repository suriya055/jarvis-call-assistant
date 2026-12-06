# Keep Telecom InCallService and ForegroundService classes intact
-keep class com.surya.jarvis.call.JarvisInCallService { *; }
-keep class com.surya.jarvis.call.JarvisCallService { *; }

# Keep ViewBinding inflate methods
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}

# Strip verbose and debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Keep Sherpa-ONNX JNI classes intact under R8
-keep class com.k2fsa.sherpa.onnx.** { *; }
