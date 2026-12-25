plugins { id("com.android.application") }

android {
    namespace = "app.lumen.gallery"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "app.lumen.gallery"
        minSdk = 34
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.1"
    }

    // No keystore is committed. Set LUMEN_KEYSTORE / LUMEN_KEYSTORE_PASSWORD / LUMEN_KEY_ALIAS to sign
    // with your own key; otherwise the local debug key is used so that the APK installs by sideloading.
    val ks = System.getenv("LUMEN_KEYSTORE")
    signingConfigs {
        if (ks != null) create("own") {
            storeFile = file(ks)
            storePassword = System.getenv("LUMEN_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("LUMEN_KEY_ALIAS")
            keyPassword = System.getenv("LUMEN_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName(if (ks != null) "own" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    dependenciesInfo { includeInApk = false }
    packaging { resources.excludes += listOf("kotlin/**", "META-INF/**", "DebugProbesKt.bin") }
}
