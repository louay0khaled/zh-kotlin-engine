plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.louay.zhkotlin"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.louay.zhkotlin"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-slice9"
    }

    buildTypes {
        getByName("debug") {
            // Default debug signing (AGP-generated) — sideload/testing only.
        }
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            // The engine core is shared with the JVM build (../build.sh):
            // the same zhe.* sources compile for Android unchanged.
            // No copy is kept here — edit the core once, both runtimes move.
            java.srcDirs("src/main/java", "../../src/main/kotlin")
            // zhe/Main.kt is the JVM CLI harness entry (imports the test/probe
            // suites from src/test, which are not part of the app) — the app
            // enters through its own Activity instead.
            java.exclude("zhe/Main.kt")
        }
    }
}

dependencies {
    implementation(kotlin("stdlib"))
}
