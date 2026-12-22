plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.rodrig20.isodroid"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rodrig20.isodroid"
        minSdk = 24
        targetSdk = 34
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("VERSION_NAME")
            ?: project.findProperty("appVersion")?.toString()
            ?: "unknown"
        manifestPlaceholders["appLabel"] = "ISOdroid"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Fixed debug keystore (committed) so debug/PR builds keep a stable signature across
        // machines and CI runs, allowing updates to install over previous builds.
        // NOT for release — release uses the secrets-backed keystore below.
        getByName("debug") {
            storeFile = file("../debug.keystore.jks")
            storePassword = "android"
            keyAlias = "debug"
            keyPassword = "android"
        }
        create("release") {
            storeFile = file("../" + System.getenv("KEYSTORE_FILE"))
            // AGP reads the store as JKS unless the type is given, and a
            // PKCS12 store read as JKS fails with "Tag number over 30".
            storeType = System.getenv("KEYSTORE_TYPE")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        getByName("debug") {
            // Distinct app ID + name/icon so debug installs side-by-side with the release.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            manifestPlaceholders["appLabel"] = "ISOdroid Debug"
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // PR builds: distinct app ID + name/icon so they install side-by-side with release/debug.
        create("pr") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".pr"
            val prNumber = System.getenv("PR_NUMBER")?.takeIf { it.isNotBlank() }
            val prSha = System.getenv("PR_COMMIT_SHA")?.takeIf { it.isNotBlank() }?.take(6)
            versionNameSuffix = when {
                prNumber != null && prSha != null -> "-pr$prNumber-$prSha"
                prNumber != null -> "-pr$prNumber"
                else -> "-pr"
            }
            val label = when {
                prNumber != null && prSha != null -> "ISOdroid $prNumber $prSha"
                prNumber != null -> "ISOdroid PR $prNumber"
                prSha != null -> "ISOdroid $prSha"
                else -> "ISOdroid PR"
            }
            manifestPlaceholders["appLabel"] = label
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }

    packaging {
        jniLibs {
            // smbd ships as libsmbd.so and must be extracted to disk to run as root.
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.1"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)

    // Compose dependencies
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.icons.extended)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.accompanist.systemuicontroller)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
