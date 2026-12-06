import java.util.Properties

plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.10"
}

val ragProperties = Properties()
rootProject.file("rag.properties").takeIf { it.isFile }?.inputStream()?.use { input ->
    ragProperties.load(input)
}
val ragBaseUrl = ragProperties.getProperty("ragBaseUrl", "").trim().trimEnd('/')
val escapedRagBaseUrl = ragBaseUrl.replace("\\", "\\\\").replace("\"", "\\\"")
// Optional stable signing key for CI: when keystore.properties exists
// (written by GitHub Actions from repository secrets), the debug build is
// signed with that key so PR test APKs and tagged prereleases keep the same
// certificate and can be installed over the existing app. Without the file,
// Gradle falls back to the default debug key, exactly as before.
// keystore.properties is gitignored; never commit a keystore or passwords.
val keystoreProperties = Properties()
rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { input ->
    keystoreProperties.load(input)
}
val ciStoreFile = keystoreProperties.getProperty("storeFile")
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }

val shizukuVersion = "13.1.5"

android {
    namespace = "com.interviewassistant.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.interviewassistant.android"
        minSdk = 29
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 12
        versionName = "0.2.0-beta.11"
        buildConfigField("String", "RAG_BASE_URL", "\"$escapedRagBaseUrl\"")
    }
    signingConfigs {
        if (ciStoreFile != null) {
            create("ci") {
                storeFile = ciStoreFile
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (ciStoreFile != null) {
                signingConfig = signingConfigs.getByName("ci")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")
    implementation("com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
