-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn com.arthenica.ffmpegkit.**

# Preserve yt-dlp Android wrapper, common zip/prefs helpers, Jackson reflection, and Apache Commons
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
-keep class org.apache.commons.io.** { *; }
-dontwarn org.apache.commons.io.**

-keep class kotlinx.serialization.** { *; }
