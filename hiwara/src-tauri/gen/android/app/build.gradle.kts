import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("rust")
}

val tauriProperties = Properties().apply {
    val propFile = file("tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

android {
    compileSdk = 36
    namespace = "com.qisato.hiwara"
    defaultConfig {
        // 本改版连接的是局域网里的 site-bridge（http://192.168.x.x:8766），
        // 属明文 HTTP，release 也必须放行，否则装到手机上所有请求都会被系统拦掉。
        manifestPlaceholders["usesCleartextTraffic"] = "true"
        applicationId = "com.qisato.hiwara"
        minSdk = 24
        targetSdk = 36
        versionCode = tauriProperties.getProperty("tauri.android.versionCode", "1").toInt()
        versionName = tauriProperties.getProperty("tauri.android.versionName", "1.0")
    }
    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            val keystoreProperties = Properties()
            if (keystorePropertiesFile.exists()) {
                keystoreProperties.load(FileInputStream(keystorePropertiesFile))
            }

            keyAlias = keystoreProperties["key.alias"] as String
            keyPassword = keystoreProperties["key.alias.password"] as String
            storeFile = rootProject.file(keystoreProperties["key.store"] as String)
            storePassword = keystoreProperties["key.store.password"] as String
        }
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            packaging {                jniLibs.keepDebugSymbols.add("*/arm64-v8a/*.so")
                jniLibs.keepDebugSymbols.add("*/armeabi-v7a/*.so")
                jniLibs.keepDebugSymbols.add("*/x86/*.so")
                jniLibs.keepDebugSymbols.add("*/x86_64/*.so")
            }
        }
        getByName("release") {
            // 打开 R8 代码压缩 + 资源压缩（体积优化）。
            // proguardFiles 同时挂上：
            //   proguard-rules.pro                             —— 本工程自己的 keep 规则
            //   proguard-tauri.pro                             —— Tauri 生成（TauriActivity#getPluginManager）
            //   proguard-wry.pro                               —— Wry 生成（JNI / JavascriptInterface）
            //   proguard-android-optimize.txt                  —— AGP 默认优化规则
            // 注意 proguard-wry.pro 在 src/main/java/com/qisato/hiwara/generated/ 下，
            // 由 tauri 构建脚本每次生成，所以这里按目录 include 而不是写死路径。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "proguard-tauri.pro",
                *fileTree("src/main/java") {
                    include("**/proguard-*.pro")
                }.files.map { it.path }.toTypedArray()
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        buildConfig = true
    }
}

rust {
    rootDirRel = "../../../"
}

dependencies {
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.0")
}

apply(from = "tauri.build.gradle.kts")