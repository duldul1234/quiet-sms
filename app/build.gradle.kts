plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.quietsms"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.quietsms"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // Fixed release key, supplied by CI from GitHub secrets (never stored in the repo). Same key every build,
    // so a new APK installs over the old one and keeps the app's settings.
    val releaseKeystore: String? = System.getenv("QS_KEYSTORE")
    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storeType = "pkcs12"
                storePassword = System.getenv("QS_KEYSTORE_PASSWORD")
                keyAlias = "quietsms"
                keyPassword = System.getenv("QS_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Local builds without the key fall back to the debug key (those APKs can't update a CI-built install).
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// No runtime dependencies: framework APIs only, for a tiny APK and nothing running in the background.
dependencies {
    testImplementation("junit:junit:4.13.2")
}
