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
            // R8 runs on the test build too (owner's order, 2026-10-26):
            // shrinking + optimization for a leaner DEX. Names stay readable
            // (-dontobfuscate in proguard-rules.pro) so the in-app crash trap
            // keeps reporting real stack traces.
            // Speed, not just size (owner's clarification, 2026-10-26): a
            // debuggable build is run by the system in a slow, inspectable
            // mode with no ahead-of-time compilation. R8's optimizer plus a
            // non-debuggable profile is what made the signed StorePOS builds
            // feel fast — so the test build drops debuggability too, keeping
            // the debug name, signing and artifact path.
            isDebuggable = false
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
            // The engine packages are listed explicitly instead of pointing at
            // ../../src/main/kotlin as a whole: the file sitting at the zhe
            // package root, Main.kt, is the JVM CLI harness entry (it imports
            // the test/probe suites from src/test, which are not part of the
            // app) — the app enters through its own Activity. If a new zhe
            // subpackage is added to the engine, add its directory here too.
            java.srcDirs(
                "src/main/java",
                "../../src/main/kotlin/zhe/audio",
                "../../src/main/kotlin/zhe/big",
                "../../src/main/kotlin/zhe/dds",
                "../../src/main/kotlin/zhe/fx",
                "../../src/main/kotlin/zhe/game",
                "../../src/main/kotlin/zhe/gui",
                "../../src/main/kotlin/zhe/ini",
                "../../src/main/kotlin/zhe/io",
                "../../src/main/kotlin/zhe/map",
                "../../src/main/kotlin/zhe/render3d",
                "../../src/main/kotlin/zhe/sim",
                "../../src/main/kotlin/zhe/w3d"
            )
        }
    }
}

dependencies {
    implementation(kotlin("stdlib"))
}
