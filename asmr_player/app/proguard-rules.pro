-keepattributes *Annotation*, InnerClasses, Signature, Exceptions, EnclosingMethod
-dontwarn org.jetbrains.annotations.**

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.asmr.player.**$$serializer { *; }
-keepclassmembers class com.asmr.player.** {
    *** Companion;
}
-keepclasseswithmembers class com.asmr.player.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# JNI：asmr_ech.c 里用硬编码符号名导出
# (Java_com_asmr_player_data_remote_EchNative_open 等)，
# 一旦 R8 重命名该类/方法，native 通道会静默失效，必须整类保留。
-keep class com.asmr.player.data.remote.EchNative { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
