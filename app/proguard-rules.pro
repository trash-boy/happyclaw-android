# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.happyclaw.kit.**$$serializer { *; }
-keepclassmembers class io.happyclaw.kit.** {
    *** Companion;
}
-keepclasseswithmembers class io.happyclaw.kit.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.happyclaw.domain.**$$serializer { *; }
-keepclassmembers class io.happyclaw.domain.** {
    *** Companion;
}
-keepclasseswithmembers class io.happyclaw.domain.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Markdown renderer
-keep class org.intellij.markdown.** { *; }
-dontwarn org.intellij.markdown.**
