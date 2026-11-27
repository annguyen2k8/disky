# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Keep WorkManager worker instantiated via reflection
-keep class de.felixnuesse.disky.worker.BackgroundWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep BroadcastReceivers and Services declared in AndroidManifest.xml
-keep class de.felixnuesse.disky.background.ErrorCopyReceiver { *; }
-keep class de.felixnuesse.disky.background.ScanService { *; }

# Keep kotlinx.serialization models and generated serializers
-keepattributes *Annotation*,InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class de.felixnuesse.disky.model.** {
    *;
}
-keepclassmembers class de.felixnuesse.disky.model.**$Companion {
    kotlinx.serialization.KSerializer serializer();
}
-keepclassmembers class de.felixnuesse.disky.model.**$$serializer {
    *;
}

# Glide RequestListener
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule {
    <init>(...);
}
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** {
    **[] $VALUES;
    public *;
}

# Preserve line numbers for readable stack traces
-keepattributes SourceFile,LineNumberTable
