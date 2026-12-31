# Keep karoo-ext models, AIDL bindings, and Kotlin serialization intact
-keep class io.hammerhead.karooext.** { *; }
-keep class dev.karooadjust.extension.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.hammerhead.karooext.models.**$$serializer { *; }
-keepclassmembers class io.hammerhead.karooext.models.** {
    *** Companion;
}
-keepclasseswithmembers class io.hammerhead.karooext.models.** {
    kotlinx.serialization.KSerializer serializer(...);
}
