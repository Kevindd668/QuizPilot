plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.fujiang.answer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.fujiang.answer"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"

        // 只发 arm64，减少包体
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        // AGP 8.x 默认不再生成 BuildConfig，需要显式开启
        buildConfig = true
    }

    // 模型文件保持压缩，避免 APK 过大
    androidResources {
        noCompress += listOf("onnx")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // OCR 推理
    // 必须 ≥1.18：PP-OCRv5 的 onnx 是 IR version 10，1.17 只认到 9，加载会报
    // "Unsupported model IR version: 10, max supported IR version: 9"
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    // Google ML Kit 中文文字识别（bundled 版，模型打进 APK，不依赖 Google Play 服务）
    // 换它的原因：PP-OCRv5 在手机上单次整屏要 5 秒，ML Kit 只要 0.3–0.8 秒。
    // 精度略低，但后面有 DeepSeek 纠错兜底。
    implementation("com.google.mlkit:text-recognition-chinese:16.0.0")
    // 题库 HTTP
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 模板解析
    implementation("org.yaml:snakeyaml:2.2")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
