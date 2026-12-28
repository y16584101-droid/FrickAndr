import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // AGP 9 は Kotlin 対応を内蔵しているため、org.jetbrains.kotlin.android は適用しない
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.localagent"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.example.localagent"
        minSdk = 31
        targetSdk = 37
        versionCode = 5
        versionName = "2.1.0"
        // Galaxy S25（Snapdragon 8 Elite）専用なので 64bit ARM だけを入れる
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // app/debug.keystore があればその鍵で署名する（同じ鍵なら、アプリを消さずに上書き更新できる）。
        // ない場合は Android 標準のデバッグ鍵が自動で使われるので、そのままビルドできる。
        getByName("debug") {
            val fixedKey = file("debug.keystore")
            if (fixedKey.exists()) {
                storeFile = fixedKey
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // 自分の端末に入れる用。Playで配るときは自分の鍵に差し替える
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    packaging {
        jniLibs {
            // Hexagon 側のローダーは実ファイルのパスを必要とするため、.so を展開して入れる
            useLegacyPackaging = true
            pickFirsts += "**/libc++_shared.so"
            // SM8750 の NPU は Hexagon V79。ほかの世代と、GPU/DSP、端末内コンパイル用は不要
            excludes += listOf(
                "**/libQnnGpu*.so",
                "**/libQnnDsp*.so",
                "**/libQnnHtpPrepare.so",
                "**/libQnnHtpV66*.so",
                "**/libQnnHtpV68*.so",
                "**/libQnnHtpV69*.so",
                "**/libQnnHtpV73*.so",
                "**/libQnnHtpV75*.so",
                "**/libQnnHtpV81*.so",
                "**/libQnnHtpV85*.so",
                "**/libLiteRtCompilerPlugin_Qualcomm.so",
            )
        }
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // litertlm が新しい Kotlin でビルドされていても読み込めるようにする
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

tasks.withType<Test>().configureEach {
    testLogging { exceptionFormat = TestExceptionFormat.FULL }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)

    // 軽量推論: AICore（Gemini Nano）
    implementation(libs.mlkit.genai.prompt)

    // 高度推論: LiteRT-LM と、Hexagon NPU を動かすための Qualcomm ランタイム
    implementation(libs.litertlm.android)
    implementation(libs.litert.npu.runtime.qualcomm)
    implementation(libs.qnn.runtime)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
