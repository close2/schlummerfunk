# Called from native code.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
