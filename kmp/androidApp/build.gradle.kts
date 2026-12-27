import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    kotlin("plugin.serialization")
}

/*
 * Release signing, when the keystore is present.
 *
 * The keystore and its passwords live outside git (see keystore/ in .gitignore) and
 * are the same ones v0.3.0 shipped with — the certificate has to match, or anyone
 * already running FilterPod cannot upgrade in place. A checkout without them still
 * builds: the release type falls back to debug signing, which keeps CI and the
 * debug-vs-release performance comparison usable.
 */
val keystoreProps = Properties().also { props ->
    val file = rootProject.file("../keystore/keystore.properties")
    if (file.exists()) file.inputStream().use(props::load)
}
val hasReleaseKey: Boolean = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "app.filterpod"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    // Named so every checkout builds whisper.cpp with the same compiler. This is the
    // version AGP 9.5 would pick by default.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.filterpod"
        minSdk = 26
        targetSdk = 36
        // Succeeds the Capacitor app's versionCode 3; the cutover was an upgrade.
        versionCode = 5
        versionName = "1.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // arm64 only, matching the Capacitor app: building whisper.cpp four
            // times over is not worth the wait.
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                // Always optimize the native build, even in a debug APK. Gradle
                // otherwise passes CMAKE_BUILD_TYPE=Debug, compiling ggml's inner
                // loops at -O0 — measured on this device at ~0.27x realtime against
                // ~10x optimized, which starves the frontier and holds playback.
                // The Kotlin side stays debuggable; only the math is optimized.
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release")
                cppFlags += "-O3"
            }
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(
                    "../keystore/" + keystoreProps.getProperty("storeFile")
                        .removePrefix("../keystore/"),
                )
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasReleaseKey) "release" else "debug")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        // AudioDecoder's MP3 map is plain arithmetic over a MediaDataSource; the test
        // subclasses that and never calls a framework method, but the stub jar throws
        // from the constructor unless unmocked calls return defaults.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))

    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    // material3 stopped bringing the icons along transitively.
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.1")

    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    // Dominant-color extraction from artwork, for the now-playing glow.
    implementation("androidx.palette:palette-ktx:1.1.0")

    // The playback/filter core, moved from the Capacitor app.
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("androidx.media3:media3-datasource:1.11.2")
    constraints {
        implementation("com.google.guava:guava:33.8.0-android") {
            because("Media3 still asks for 33.3.1, which has GHSA-xxph-c9ww-hj94")
        }
    }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation(kotlin("test-junit"))

    // Decoder alignment can only be measured where MediaExtractor and MediaCodec are.
    // EMULATOR ONLY: the connectedAndroidTest task uninstalls the app when it finishes,
    // which deletes its data. Never point it at a device holding a real library.
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
