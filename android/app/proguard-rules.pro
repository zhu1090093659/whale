# Protocol frames are decoded through JsonElement; no model field is kept by reflection.
-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault
-dontwarn org.bouncycastle.**
-keepclassmembers class * extends androidx.room.RoomDatabase {
    public void init(...);
}

# WebRTC's AAR ships no consumer keep rules. The native library resolves its
# Java/JNI surface by name, so release minification must not rename or remove it.
# This is required for a release build to initialize WebRTC without crashing.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
-keep class * implements org.webrtc.PeerConnection$Observer { *; }
-keep class * implements org.webrtc.DataChannel$Observer { *; }
-keep class * implements org.webrtc.SdpObserver { *; }
