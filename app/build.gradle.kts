plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.local.dose"
    // AGP 9 exposes the Android minor-SDK scheme directly: compileSdk 37.2 (platform android-37.2).
    // Current AndroidX (core 1.19.1, compose-ui 1.13.0) refuses to compile against anything below 37.1.
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.local.dose"
        // 26 = Android 8.0: the first API where notification channels (and therefore a reliable
        // 5-second vibration pattern) exist. GrapheneOS devices are far newer.
        minSdk = 26
        targetSdk = 36
        // 10. What was on the owner's phone before this build was code 9 (0.1.8-alpha, installed
        // 2026-11-30 12:49) - but at 2026-12-01 22:34 that same 9 was overwritten in place by a rebuild
        // carrying the next-alarm-date fix, so "0.1.8-alpha" on his handset stopped meaning the bytes the
        // README ledger names by sha256. This number exists to end that: every build that goes onto the
        // device is counted, and `VersionLedgerTest` fails if a build is ever numbered without also being
        // in the ledger and in its own RELEASE note. A rebuilt APK never goes out under a version somebody
        // may already have installed - the rule this repo renumbered 0.1.5 to 0.1.6 to honour. See README.
        versionCode = 10
        versionName = "0.1.9-alpha"

        // SQLCipher ships 4 ABIs (~4 MB). GrapheneOS runs on Pixels, which are arm64 only;
        // dropping the rest keeps the APK small and cuts the attack surface you can be reached on.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // Both builds show the same name on the launcher, so the version line inside the app is the
            // only way to tell them apart while a test build sits beside the one being trusted.
            versionNameSuffix = " test"
        }
        release {
            // Deliberately not minified: no obfuscation of the PHI schema, and R8 in AGP 9 with
            // SQLCipher's JNI layer needs keep rules I would rather not guess at for v0.1.
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        // The reminder knock is played by the system's own ringtone player from inside the APK, which
        // needs to memory-map the file. A compressed entry has no fd to hand it, so the knock would be
        // silent and the failure would be invisible.
        noCompress.add("wav")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)

    // Lock gate: biometric OR device credential (PIN/pattern/password).
    implementation("androidx.biometric:biometric:1.4.0-rc01")
    // BiometricPrompt's trusted-UI host is a fragment, so the activity is a FragmentActivity and
    // fragment must be on the compile classpath by name rather than by luck of a transitive edge.
    implementation("androidx.fragment:fragment:1.6.2")

    // SQLCipher for the encrypted databases. androidx.sqlite is required because SQLCipher's
    // SQLiteOpenHelper returns the SupportSQLiteDatabase interfaces.
    implementation("net.zetetic:sqlcipher-android:4.20.0")
    implementation("androidx.sqlite:sqlite:2.7.1")

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)

    // The first automated tests this app has ever had, added on 2026-11-28 - the day it turned out that
    // three callers disagreed about one number on a real handset, which is exactly the kind of thing an
    // app with no tests discovers by somebody else's ears instead. JVM only: they cover the arithmetic of
    // how long a sound is busy, which is kept free of Android on purpose. See `AskSound`.
    testImplementation("junit:junit:4.13.2")
}
