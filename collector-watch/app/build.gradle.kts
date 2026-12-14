plugins {
    id("com.android.application")
}

// 삼성 헬스 Sensor SDK: 삼성 개발자 사이트에서 받은 aar를 app/libs/에 두면 실제 IBI 구현(src/shs)을,
// 없으면 표준 심박 센서 폴백(src/noshs)을 사용한다.
val shsAar = fileTree("libs") { include("samsung-health-sensor-api*.aar") }

android {
    namespace = "dev.hyeseong.lifelog.collector.watch"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.hyeseong.secondbrain.collector.watch"
        minSdk = 30
        targetSdk = 34
        versionCode = 3
        versionName = "0.2.0"
    }

    sourceSets.getByName("main").kotlin.directories.add(if (shsAar.isEmpty) "src/noshs/java" else "src/shs/java")

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // 초경량 유지: Compose·QuickJS·JDBC 없이 최소 코루틴만 포함
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    if (!shsAar.isEmpty) {
        implementation(shsAar)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
