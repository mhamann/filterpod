plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("app.cash.sqldelight")
}

kotlin {
    android {
        namespace = "app.filterpod.shared"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 24
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
        // Host-JVM tests are opt-in with this plugin; run them with
        // :shared:testAndroidHostTest.
        withHostTest { }
    }
    // iOS targets slot in here when the day comes; commonMain is written for it.

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("app.cash.sqldelight:coroutines-extensions:2.4.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        androidMain.dependencies {
            implementation("app.cash.sqldelight:android-driver:2.4.1")
        }
        // JVM-driver-backed tests run on the host, so the data layer is testable
        // without a device.
        getByName("androidHostTest").dependencies {
            implementation("app.cash.sqldelight:sqlite-driver:2.4.1")
            // XmlPullParser for host-side feed-parser tests; Android ships its own.
            implementation("net.sf.kxml:kxml2:2.3.0")
        }
    }
}

sqldelight {
    databases {
        create("FilterPodDb") {
            packageName.set("app.filterpod.shared.db")
        }
    }
}
