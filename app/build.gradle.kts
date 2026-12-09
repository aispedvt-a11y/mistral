import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

private val buildTime: String = SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).format(Date())

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mistral.tacho"
    compileSdk = 34

    val debugKeystoreFile = rootProject.file("debug.keystore")

    tasks.register("prepareDebugKeystore") {
        val source = rootProject.file("debug.keystore.b64")
        outputs.file(debugKeystoreFile)
        doLast {
            if (!debugKeystoreFile.exists()) {
                debugKeystoreFile.writeBytes(Base64.getMimeDecoder().decode(source.readBytes()))
            }
        }
    }

    tasks.named("preBuild") {
        dependsOn("prepareDebugKeystore")
    }

    defaultConfig {
        applicationId = "com.mistral.tacho"
        minSdk = 26
        targetSdk = 34
        // dsUiFix71: РЕЛІЗ — versionCode = 71 (останній пакет змін), versionName = 1.0.
        // Автооновлення (dsUiFix42) порівнює versionCode — 71 > 49 підтягне реліз усім тестерам.
        versionCode = 71
        versionName = "1.0"
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
        // dsUiFix44: токен діагностики підставляє CI зі секрету DIAG_TOKEN;
        // у публічному репозиторії його немає — тільки в зібраному APK.
        // dsUiFix72: ВБУДОВАНИЙ ТОКЕН ВИЛУЧЕНО — публічний APK не мусить містити робочих токенів.
        // Діагностика тепер лише через особистий токен користувача в налаштуваннях (dsUiFix72).
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        getByName("debug") {
            storeType = "PKCS12"
            storeFile = debugKeystoreFile
            storePassword = "android"
            keyAlias = "mistraldebug"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes.add("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
