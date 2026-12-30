plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.han.junyuyue"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.han.junyuyue"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "1.1.3"
    }

    signingConfigs {
        create("han") {
            // 与晓寒其他App同一固定签名，覆盖安装不丢数据。
            // v1.1.0起强制：keystore缺失直接构建失败，绝不静默回退到
            // GitHub Actions每次新生成的debug证书（那会让覆盖安装报包损坏）。
            val ks = file("keystore/han-signing.p12")
            if (!ks.exists()) {
                throw GradleException(
                    "固定签名keystore缺失: android/app/keystore/han-signing.p12，" +
                        "拒绝构建（回退debug随机签名会导致覆盖安装报包损坏）"
                )
            }
            storeFile = ks
            storePassword = "jindouyun2026"
            keyAlias = "jindouyun"
            keyPassword = "jindouyun2026"
            storeType = "PKCS12"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("han")
        }
        release {
            signingConfig = signingConfigs.getByName("han")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    androidResources { noCompress += listOf("task", "zip") }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.02")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // ML Kit on-device OCR（中文+拉丁，离线）
    implementation("com.google.mlkit:text-recognition:16.0.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.0")
    // ML Kit Japanese OCR model (v1.1.2: ja subtitles/photos use the
    // dedicated Japanese model instead of the Chinese one, ~2.5MB)
    implementation("com.google.mlkit:text-recognition-japanese:16.0.0")
    // ML Kit on-device translation (offline after one-time model download)
    implementation("com.google.mlkit:translate:17.0.3")
    // Gemma本地小模型推理（MediaPipe LLM Inference，模型文件用户下载/导入，不打包）
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    // 自带离线语音识别（Vosk，Apache-2.0，Maven Central官方包；
    // 模型文件用户在语音页下载/导入，不打包进APK）
    implementation("com.alphacephei:vosk-android:0.3.75")
}
