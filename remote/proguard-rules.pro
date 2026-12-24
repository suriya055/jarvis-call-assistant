-keep class com.surya.jarvis.shared.** { *; }
-keep class org.java_websocket.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}
-dontwarn org.slf4j.**
