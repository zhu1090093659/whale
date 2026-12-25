# Protocol frames are decoded through JsonElement; no model field is kept by reflection.
-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault
-dontwarn org.bouncycastle.**
-keepclassmembers class * extends androidx.room.RoomDatabase {
    public void init(...);
}
