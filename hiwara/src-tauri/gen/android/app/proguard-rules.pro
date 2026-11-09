# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# =====================================================================
# Hiwara —— R8 保守 keep 规则（体积优化批次加入）
#
# 背景：本项目打开了 isMinifyEnabled / isShrinkResources。Tauri 的 Android
# 层大量依赖「按名字」访问：JNI native 方法、@JavascriptInterface 反射调用、
# 以及插件类的动态注册。R8 一旦把这些名字混淆/剥掉，Release APK 会在启动或
# 首次 invoke 插件时直接崩溃，而 Debug 包（不压缩）完全测不出来。
#
# 下面刻意写得保守：宁可少省几百 KB，也不要出一个打不开的包。
# 本文件放在最后层，与 tauri 生成的 proguard-tauri.pro / proguard-wry.pro
# 以及各插件的 consumer-rules 一起生效。
# =====================================================================

# --- 1. 本应用自己的类全部保留（Activity / 生成的 Wry 桥 / 插件宿主）---
-keep class com.qisato.hiwara.** { *; }
-keep interface com.qisato.hiwara.** { *; }

# --- 2. Tauri Android API 层（PluginManager、Plugin、Invoke、JS 接口等）---
-keep class app.tauri.** { *; }
-keep interface app.tauri.** { *; }
-dontwarn app.tauri.**

# --- 3. 所有 Service / BroadcastReceiver 子类（插件里注册前台服务、通知）---
-keep class * extends android.app.Service { *; }
-keep class * extends android.content.BroadcastReceiver { *; }

# --- 4. WebView 的 JavascriptInterface（JS 侧按名字回调，混淆即失效）---
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# --- 5. 被 JNI / 反射按名字访问的成员 ---
-keepclasseswithmembernames class * {
    native <methods>;
}

# --- 6. 反射用到的注解与泛型签名 ---
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# --- 7. Gson / kotlinx.serialization 等序列化模型若存在则保留（Tauri 插件可能用到）---
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-dontwarn com.google.gson.**

# --- 8. 静默已知 missing 类告警（Tauri/Wry 的可选依赖）---
-dontwarn org.apache.commons.**
-dontwarn org.json.**
-dontwarn org.mozilla.javascript.**