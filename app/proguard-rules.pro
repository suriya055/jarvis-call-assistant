# Keep Telecom InCallService and ForegroundService classes intact
-keep class com.surya.jarvis.call.JarvisInCallService { *; }
-keep class com.surya.jarvis.call.JarvisCallService { *; }

# Keep ViewBinding inflate methods
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}
