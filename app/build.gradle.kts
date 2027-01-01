plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "club.touchtech.openmemeband"
    // 37.1: Compose 1.13 needs the API 37 minor release to compile against. targetSdk stays 37.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "club.touchtech.openmemeband"
        minSdk = 29
        targetSdk = 37
        // CI numbers nightly and stable builds alike by run/commit count, so updates always move forward.
        versionCode = System.getenv("OMB_VERSION_CODE")?.toIntOrNull() ?: 63
        // Stable version in source. Nightly CI auto-bumps past the latest v* tag and appends "-alpha<n>".
        val baseVersionName = "0.0.23"
        versionName = System.getenv("OMB_VERSION_NAME")?.ifBlank { null } ?: baseVersionName
        // The channel a CI build is published on, "stable" or "nightly" (see .github/workflows). It is
        // the updater's starting channel; empty (local and pull-request builds) turns the updater off.
        val channel = System.getenv("OMB_UPDATE_CHANNEL").orEmpty().filter { it in 'a'..'z' }
        buildConfigField("String", "UPDATE_CHANNEL", "\"$channel\"")
        buildConfigField("long", "BUILD_TIME_SEC", "${System.currentTimeMillis() / 1000L}L")
    }

    signingConfigs {
        getByName("debug") {
            // A shared debug key here (gitignored) lets your debug builds update each other across
            // machines. Without it, debug builds use the machine's own default debug key.
            val shared = file("debug.keystore")
            if (shared.isFile) {
                storeFile = shared
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        // Prefer the persistent cached bridge keystore when set; fall back to OMB_RELEASE_KEYSTORE.
        val persistentKs = System.getenv("OMB_PERSISTENT_KEYSTORE")?.takeIf { it.isNotBlank() }
        val ksPath = persistentKs ?: System.getenv("OMB_RELEASE_KEYSTORE")
        ksPath?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = if (persistentKs != null) {
                    System.getenv("OMB_PERSISTENT_STORE_PASSWORD")
                } else {
                    System.getenv("OMB_RELEASE_STORE_PASSWORD")
                }
                keyAlias = if (persistentKs != null) {
                    System.getenv("OMB_PERSISTENT_KEY_ALIAS")
                } else {
                    System.getenv("OMB_RELEASE_KEY_ALIAS")
                }
                keyPassword = if (persistentKs != null) {
                    System.getenv("OMB_PERSISTENT_KEY_PASSWORD")
                } else {
                    System.getenv("OMB_RELEASE_KEY_PASSWORD")
                }
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        // CI puts the signed band apps here (bandapps/omb-nav.rpk) before assembling; local builds
        // without them just don't offer the bundled install.
        getByName("main") {
            assets.directories.add("build/generated/bandapps")
        }
    }
}

dependencies {
    implementation(project(":protocol"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.datastore.preferences)
    implementation(libs.core.ktx)
    implementation(libs.health.connect)
    // Reads the password-protected Mi Fitness export (ZipCrypto or AES). Apache-2.0.
    implementation(libs.zip4j)
    implementation(libs.zxing.core)
    implementation(libs.webkit)

    // Built-in BandTube (YouTube extractor + headless ExoPlayer frame streamer)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    testImplementation("junit:junit:4.13.2")
}
