# Preserve Shizuku UserService entry point invoked reflectively in Shizuku's privileged process.
-keep class network.shirabe.linker.proxy.ShizukuProxyUserService { *; }
-keep class network.shirabe.linker.proxy.IShizukuProxyService** { *; }

# Preserve kotlinx.serialization generated serializers and DTOs.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class network.shirabe.linker.core.**$$serializer { *; }
-keep,includedescriptorclasses class network.shirabe.linker.net.**$$serializer { *; }
-keepclassmembers class network.shirabe.linker.core.** {
    *** Companion;
}
-keepclassmembers class network.shirabe.linker.net.** {
    *** Companion;
}
