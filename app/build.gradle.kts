import com.android.build.api.artifact.SingleArtifact
import java.util.Properties
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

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
val offlineModelDir = providers.gradleProperty("offlineModelDir")
if (offlineModelDir.isPresent) {
    val source = rootProject.file(offlineModelDir.get())
    val manifestFile = layout.projectDirectory.file("src/main/assets/sensevoice.properties").asFile
    val names = listOf("model.int8.onnx", "tokens.txt", "LICENSE")
    val generated = layout.buildDirectory.dir("generated/offline-model-assets")
    val prepareOfflineModel by tasks.registering(Sync::class) {
        inputs.file(manifestFile)
        inputs.files(names.map { source.resolve(it) })
        into(generated)
        from(source) {
            include(names)
            into("offline-sensevoice")
        }
        // Sync skips empty sources. A separate task below validates even a missing directory.
    }
    val verifyOfflineModel by tasks.registering {
        inputs.file(manifestFile)
        inputs.files(names.map { source.resolve(it) })
        doLast {
            val manifest = Properties().apply { manifestFile.inputStream().use(::load) }
            names.forEach { name ->
                val file = source.resolve(name)
                check(file.isFile && file.length() == manifest.getProperty("$name.bytes").toLong()) {
                    "Offline APK requires the official $name with the exact pinned size"
                }
                val sha = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sha.update(buffer, 0, count)
                    }
                }
                check(sha.digest().joinToString("") { "%02x".format(it) } == manifest.getProperty("$name.sha256")) {
                    "Offline APK rejected $name: SHA-256 does not match the pinned model"
                }
            }
        }
    }
    prepareOfflineModel.configure { dependsOn(verifyOfflineModel) }
    tasks.named("preBuild") { dependsOn(prepareOfflineModel) }
    android.sourceSets.getByName("main").assets.srcDir(generated)
}

android {
    namespace = "com.interviewassistant.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.interviewassistant.android"
        minSdk = 29
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 39
        versionName = "0.0.11"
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
    androidResources { noCompress += "onnx" }

    testOptions {
        // pdfbox-android references android.util.Log; unit tests exercise the real PDFBox text
        // extractor on the JVM against generated test resources unpacked from the same AAR.
        unitTests.isReturnDefaultValues = true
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

val pdfBoxTestResourcesDir = layout.buildDirectory.dir("generated/pdfbox-test-resources")
val pdfBoxTestAar = configurations.detachedConfiguration(
    dependencies.create("com.tom-roush:pdfbox-android:2.0.27.0"),
).apply { isTransitive = false }.singleFile
val extractPdfBoxTestResources by tasks.registering(Sync::class) {
    from(zipTree(pdfBoxTestAar)) {
        include("assets/com/tom_roush/**")
        eachFile { path = path.removePrefix("assets/") }
        includeEmptyDirs = false
    }
    into(pdfBoxTestResourcesDir)
}
android.sourceSets.getByName("test").resources.srcDir(pdfBoxTestResourcesDir)
tasks.matching { it.name == "processDebugUnitTestJavaRes" }.configureEach {
    dependsOn(extractPdfBoxTestResources)
}

androidComponents.onVariants { variant ->
    val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
    val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val verifyPermissions = tasks.register("verify${variantName}ManifestPermissions") {
        inputs.file(mergedManifest)
        doLast {
            val forbiddenPermissions = setOf(
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.WRITE_EXTERNAL_STORAGE",
                "android.permission.READ_PHONE_STATE",
            )
            val manifest = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }.newDocumentBuilder().parse(mergedManifest.get().asFile)
            val children = manifest.documentElement.childNodes
            val unexpected = (0 until children.length).mapNotNull { index ->
                val element = children.item(index) as? Element ?: return@mapNotNull null
                if (element.localName != "uses-permission" && !element.localName.startsWith("uses-permission-sdk-")) {
                    return@mapNotNull null
                }
                element.getAttributeNS("http://schemas.android.com/apk/res/android", "name")
                    .takeIf { it in forbiddenPermissions }
            }.toSortedSet()
            check(unexpected.isEmpty()) {
                "Unexpected legacy permissions in ${variant.name} merged manifest: ${unexpected.joinToString()}"
            }
        }
    }
    tasks.matching { it.name == "assemble$variantName" || it.name == "check" }.configureEach {
        dependsOn(verifyPermissions)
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
    implementation("org.apache.commons:commons-compress:1.28.0")

    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
