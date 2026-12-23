plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.smbsync"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.smbsync"
        minSdk = 30
        targetSdk = 36
        versionCode = 10
        versionName = "2.4.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appLabel"] = "SMB Sync"
    }

    // One stable key for every build, so updates always install over the app (a lost key forces an
    // uninstall). Its path is in local.properties ("smbsync.keystore"), outside the repo; it is a standard
    // debug-style keystore, so the passwords are the well-known defaults.
    val keystore = rootProject.file("local.properties").takeIf { it.exists() }?.readLines()
        ?.firstOrNull { it.startsWith("smbsync.keystore=") }?.substringAfter("=")?.replace("\\:", ":")?.let(::file)
        ?.takeIf { it.exists() }
    if (keystore != null) {
        signingConfigs {
            create("stable") {
                storeFile = keystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        // `gradlew assembleDebug -PtestApp` builds a separate "SMB Sync (test)" app that installs next to the
        // real one, so new versions can be tried on a phone without touching the installed app or its pairs.
        debug {
            if (keystore != null) signingConfig = signingConfigs.getByName("stable")
            if (project.hasProperty("testApp")) {
                applicationIdSuffix = ".test"
                manifestPlaceholders["appLabel"] = "SMB Sync (test)"
            }
        }
        release {
            if (keystore != null) signingConfig = signingConfigs.getByName("stable")
            optimization {
                enable = false
            }
        }
    }
    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.work.runtime)
    implementation(libs.coroutines.android)
    implementation(libs.smbj)
    implementation(libs.smbj.rpc)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
