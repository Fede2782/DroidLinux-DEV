plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.droidlinux.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "org.droidlinux.app"
        minSdk = 35
        targetSdk = 37
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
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
        val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
        if (!keystorePath.isNullOrBlank() && file(keystorePath).isFile) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("zst", "tzst", "deb")
    }

    packaging {
        jniLibs {
            // Required so executable helpers (libddexec.so, servers, libproot.so)
            // are extracted into applicationInfo.nativeLibraryDir on targetSdk >= 29.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    val maliBridgeDir = rootProject.file("external/MaliBridge")
    val vkbridgeJniLibsDir = layout.buildDirectory.dir("vkbridgeJniLibs")
    if (maliBridgeDir.resolve("scripts/build-server-android.sh").isFile) {
        val buildVkBridgeServer = tasks.register<Exec>("buildVkBridgeServer") {
            description = "Builds MaliBridge server binaries (libvkbridge_server.so, libvkbridge_jni.so) with 16 KiB alignment."
            inputs.dir(maliBridgeDir.resolve("common"))
            inputs.dir(maliBridgeDir.resolve("server"))
            inputs.dir(maliBridgeDir.resolve("third_party"))
            inputs.file(maliBridgeDir.resolve("scripts/build-server-android.sh"))
            inputs.dir(rootProject.file("tools/malibridge"))
            outputs.dir(vkbridgeJniLibsDir)
            commandLine(
                "bash",
                rootProject.file("tools/malibridge/build-server.sh").absolutePath,
                maliBridgeDir.absolutePath,
                androidComponents.sdkComponents.ndkDirectory.get().asFile.absolutePath,
                vkbridgeJniLibsDir.get().asFile.absolutePath,
            )
        }
        sourceSets["main"].jniLibs.directories.add(vkbridgeJniLibsDir.get().asFile.absolutePath)
        tasks.named("preBuild").configure {
            dependsOn(buildVkBridgeServer)
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.bouncycastle.prov)
    implementation(libs.commons.compress)
    implementation("${libs.zstd.jni.aar.get()}@aar")

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.robolectric)
    testImplementation(libs.zstd.jni.aar)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
}
