# =====================================================================
# Mehr Anime (مهر انیمه) - Release R8 / ProGuard Configuration
# =====================================================================

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes *Annotation*

# Kotlin Metadata & Coroutines
-keep class kotlin.Metadata { *; }
-dontwarn kotlinx.coroutines.**

# OkHttp (Retrofit/Moshi removed in fix257 — no keeps for them)
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# AniList DTOs (kept as before; only the Moshi rules went in fix257)
-keep class com.example.data.remote.anilist.** { *; }
-keepclassmembers class com.example.data.remote.anilist.** { *; }

# Media3 ExoPlayer & HLS
-keep class androidx.media3.** { *; }
-keepclassmembers class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Jsoup HTML Scraper
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

# Room Database & Entities
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep class com.example.data.local.db.** { *; }
-dontwarn androidx.room.**

# WorkManager Workers
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.example.data.download.EpisodeDownloadWorker { *; }

# Coil Image Loader
-keep class coil.** { *; }
-dontwarn coil.**

# Lottie Animations & Palette
-keep class com.airbnb.lottie.** { *; }
-dontwarn com.airbnb.lottie.**
-keep class androidx.palette.** { *; }
