// Slice 9: Android prototype of the ZH Kotlin engine.
// The JVM core (../src/main/kotlin/zhe) is shared with this app through
// the app module's sourceSets — one source tree, two runtimes.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
}
