// Version pins for the whole build live here; modules apply what they need.
//
// There is no kotlin("android") here: AGP 9 compiles Kotlin itself, using the Kotlin
// Gradle plugin version the multiplatform entry below puts on the classpath.
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
    id("app.cash.sqldelight") version "2.4.1" apply false
}
