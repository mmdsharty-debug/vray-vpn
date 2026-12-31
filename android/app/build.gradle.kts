plugins {
    id("com.android.application")
    // AGP 9 has built-in Kotlin support; the org.jetbrains.kotlin.android
    // plugin must NOT be applied anymore (it hard-fails the build).
}

android {
    namespace = "com.vray.vpn"
    // Android 17's API level is 37.0 (minor-versioned "37.0" SDK);
    // plain 37 != 37.0 in AGP 9's hash lookup, so use the release form.
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }
    // AGP 9.1.1 defaults to Build-Tools 36.0.0; we carry 37.0.0.
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.vray.vpn"
        minSdk = 24
        targetSdk = 37
        versionCode = 133
        versionName = "1.9.101"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        if (!file("src/main/jniLibs/arm64-v8a/libsecret_vault.so").exists()) {
            externalNativeBuild {
                cmake {
                    cppFlags += "-std=c++17 -O3 -fvisibility=hidden -s"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // AGP 9 built-in Kotlin: kotlinOptions is gone; jvmTarget follows
    // compileOptions above (Java 17), which is what we always used.

    if (!file("src/main/jniLibs/arm64-v8a/libsecret_vault.so").exists()) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    signingConfigs {
        create("release") {
            val ksFile = file("release.jks")
            // No hardcoded password fallback: the keystore password
            // lives only in the environment (or a local, uncommitted
            // gradle property). A leaked source tree no longer hands
            // out the release signing password with it.
            val ksPass = System.getenv("KS_PASS") ?: providers.gradleProperty("KS_PASS").orNull
            val kAlias = System.getenv("KEY_ALIAS") ?: providers.gradleProperty("KEY_ALIAS").orNull ?: "vray-release"
            val kPass = System.getenv("KEY_PASS") ?: providers.gradleProperty("KEY_PASS").orNull ?: ksPass
            if (ksFile.exists() && !ksPass.isNullOrBlank() && !kPass.isNullOrBlank()) {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = kAlias
                keyPassword = kPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSigning = signingConfigs.getByName("release")
            if (releaseSigning.storeFile != null && !releaseSigning.storePassword.isNullOrBlank()) {
                signingConfig = releaseSigning
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    // WARP (1.9.67): libaether.so must exist as a real file in
    // nativeLibraryDir so AetherCoreManager can exec it. AGP 9 refuses
    // android:extractNativeLibs="true" in the manifest and requires
    // this property instead; it sets extractNativeLibs=true in the
    // merged manifest and deflates the .so files in the APK (legacy
    // packaging), so they are extracted at install.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

// AGP 9 silently packages an UNSIGNED release APK when the release
// signing config has no keystore/password bound. Fail loudly whenever
// a release packaging task is about to execute (without blocking debug
// builds or unit tests).
gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { task ->
        task.project == project &&
            (task.name.startsWith("assembleRelease") ||
                task.name.startsWith("bundleRelease") ||
                task.name.startsWith("packageRelease"))
    }
    if (buildingRelease) {
        val sc = android.buildTypes.getByName("release").signingConfig
        if (sc == null || sc.storeFile == null || sc.storePassword.isNullOrBlank()) {
            throw GradleException(
                "Release signing config missing (set KS_PASS / KEY_PASS) — refusing to build an unsigned release APK"
            )
        }
    }
}

dependencies {
    implementation(files("libs/libv2ray.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("androidx.core:core-ktx:1.13.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.json:json:20240303")
}
