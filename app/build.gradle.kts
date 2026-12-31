// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val requireAllPackages = providers.gradleProperty("requireAllPackages")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

// Load optional release signing config from root keystore.properties (gitignored)
// or environment variables (DROIDLINUX_KEYSTORE, DROIDLINUX_KEYSTORE_PASSWORD,
// DROIDLINUX_KEY_ALIAS, DROIDLINUX_KEY_PASSWORD). Environment variables take precedence.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun signingValue(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

android {
    namespace = "org.droidlinux.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "org.droidlinux.app"
        minSdk = 35
        targetSdk = 37
        versionCode = 100
        versionName = "0.1.0-m1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none")
                cFlags += listOf("-O2")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("release") {
            val storePath = signingValue("DROIDLINUX_KEYSTORE", "storeFile")
            if (storePath != null) {
                storeFile = file(storePath)
                storePassword = signingValue("DROIDLINUX_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("DROIDLINUX_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("DROIDLINUX_KEY_PASSWORD", "keyPassword")
                    ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Keep compressed rootfs archives and packages stored uncompressed in the APK
        // for fast streaming extraction without double-compression overhead.
        noCompress += listOf("zst", "tzst", "deb")
    }

    packaging {
        jniLibs {
            // Mandatory on targetSdk >= 29 so libddexec.so and helper executables
            // are extracted into applicationInfo.nativeLibraryDir where execve() works.
            useLegacyPackaging = true
            // Prefer our 16 KiB-aligned NDK-compiled libtermux.so over the legacy
            // 4 KiB-aligned binary shipped inside the terminal-view AAR.
            pickFirsts += listOf("**/libtermux.so")
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
            )
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
        // Material 3 Expressive APIs are experimental opt-in in 1.5.0.
        disable += setOf("GradleDependency", "NewerVersionAvailable")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")

    // Material 3 Design Expressive (1.5.0+)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")

    // Termux PTY emulator & view powering the Milestone 1 Multi-Tab Terminal UI
    implementation("com.termux.termux-app:terminal-view:0.118.0")

    // Streaming tar.zst rootfs extraction
    implementation("com.github.luben:zstd-jni:1.5.7-29@aar")
    implementation("org.apache.commons:commons-compress:1.28.0")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Optional release gate verifying staged Milestone 1 assets exist when -PrequireAllPackages=true.
tasks.register("verifyStagedMilestone1Assets") {
    group = "verification"
    description = "Fails the build if -PrequireAllPackages=true and Milestone 1 rootfs/nativeguest assets are missing."
    doLast {
        if (!requireAllPackages.get()) return@doLast
        val requiredFiles = listOf(
            file("src/main/assets/NOTICE"),
            file("src/main/assets/LICENSES/GPL-3.0.txt"),
            file("src/main/assets/rootfs/manifest.json"),
            file("src/main/assets/rootfs/ubuntu-26.04-base-arm64.tar.zst"),
            file("src/main/assets/nativeguest/libddnatv-hook.so"),
        )
        val missing = requiredFiles.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing required staged Milestone 1 assets (run packages/build-packages.sh --milestone 1 --stage-for-gradle):\n" +
                    missing.joinToString("\n") { "  - ${it.path}" },
            )
        }
    }
}

tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn("verifyStagedMilestone1Assets")
}
