plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.watchpcremote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.watchpcremote"
        minSdk = 28          // Wear OS 2.x 起；三款手表均满足
        // 9.6.17：targetSdk 30 兼顾两件事——
        // 1) Android 13+ 对 targetSdk>=33 忽略 READ_EXTERNAL_STORAGE，30 可正常弹系统文件授权框并出设置页；
        // 2) 避开 Android 12+ 强制的系统 SplashScreen，权限弹窗叠加熄屏/亮屏时不会卡在系统图标页。
        // 同时兼容 OPPO 等 Android 11 手表（HID 鼠标依赖 API 28，minSdk 保持 28 是物理下限）
        targetSdk = 30
        // 版本号规则（严格 x.y.0）：versionCode = 主版本*1000 + 次版本*10 + 修订(恒0)
        // 例：3.0.0 → 3000；3.9.0 → 3090；4.0.0 → 4000；4.1.0 → 4010；4.2.0 → 4020；4.3.0 → 4030；4.4.0 → 4040；4.5.0 → 4050；4.6.0 → 4060；4.7.0 → 4070；4.8.0 → 4080；4.9.0 → 4090；5.0.0 → 5000；5.1.0 → 5010
        // 次版本(y)最多到 9，满 10 就进位到主版本(x+1)并归零，不再出现 3.10.0（更直观）
        // 说明：3.0.0 起改用 ×1000 避免与 2.10.0(=300) 撞号，且保证版本码只升不降
        versionCode = 10100
        versionName = "10.1.0"
    }

    // 让 APK 文件名自带版本号且版本号在前，方便归档查找
    android.applicationVariants.all {
        outputs.all {
            if (this is com.android.build.gradle.internal.api.ApkVariantOutputImpl) {
                outputFileName = "v${versionName}_腕上鼠标.apk"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.wear:wear:1.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
}
