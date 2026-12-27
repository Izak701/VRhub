import java.util.Properties

plugins {
    id("com.android.application")
}

// Ключ облачной сборки: файл создаёт GitHub из секретов. На телефоне его нет — тогда обычный отладочный ключ.
val signKey = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }

android {
    namespace = "com.vrvideo.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vrvideo.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 19
        versionName = "2.4.2"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    lint {
        checkOnly.add("NewApi")
        ignoreWarnings = true
    }
    if (signKey != null) signingConfigs.create("cloud") {
        storeFile = rootProject.file(signKey.getProperty("storeFile"))
        storePassword = signKey.getProperty("storePassword")
        keyAlias = signKey.getProperty("keyAlias")
        keyPassword = signKey.getProperty("keyPassword")
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (signKey != null) "cloud" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // запуск нейросети глубины: процессор и видеочип
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu:1.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu-api:1.4.1")
}
