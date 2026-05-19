plugins {
    alias(libs.plugins.android.application)
    // AGP 9.x bundles Kotlin support internally — no separate KGP plugin needed.
}

android {
    namespace = "ru.kuznetsov.adaptivebrightnesscamera"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "ru.kuznetsov.adaptivebrightnesscamera"
        minSdk = 26           // GLES 3.0 is guaranteed from API 18; 26 gives us JobScheduler + ImageReader improvements
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
    }
}

// AGP 9.x applies KGP internally and registers the kotlin extension.
// jvmToolchain sets the Kotlin JVM target to match compileOptions above.
kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.constraintlayout)

    // CameraX — core + Camera2 back-end + lifecycle integration
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)

    // Kotlin coroutines (CompletableDeferred, lifecycleScope)
    implementation(libs.coroutines.android)

    // Lifecycle extensions (lifecycleScope in Activity)
    implementation(libs.lifecycle.runtime.ktx)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
