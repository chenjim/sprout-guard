# Keep all PadTimeGuard app classes intact while letting R8 shrink unused AndroidX/Material bloat
-keep class com.tjz.padguard.** { *; }
-dontwarn com.tjz.padguard.**
