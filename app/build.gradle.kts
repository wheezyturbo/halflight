plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.wheezyturbo.halflight"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.wheezyturbo.halflight"
        minSdk = 29
        targetSdk = 36
        // -Pnext makes a pretend newer version, to test updating with.
        versionCode = 5 + if (project.hasProperty("next")) 1 else 0
        versionName = "0.5.0" + if (project.hasProperty("next")) "-next" else ""
        // Where the app looks for updates. Empty turns them off, for shops that bring their own.
        buildConfigField("String", "UPDATES", "\"${project.findProperty("halflight.updates") ?: ""}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["useTestStorageService"] = "false"
    }

    signingConfigs {
        // A shared key for test builds, so each one installs over the last. It is not a secret and
        // must not be used for a store release.
        create("trial") {
            storeFile = file("trial.jks")
            storePassword = "halflight"
            keyAlias = "trial"
            keyPassword = "halflight"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("trial") }
        release {
            signingConfig = signingConfigs.getByName("trial")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

// The app itself uses nothing but Android. These are only for testing it.
dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
