import javax.inject.Inject
import org.gradle.kotlin.dsl.newInstance
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

interface InjectedExecOps {
    @get:Inject val execOps: ExecOperations
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tylerhats.proxitap"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.hatsthings.proxitap"
        minSdk = 36
        targetSdk = 36
        versionCode = 7
        versionName = "3.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
            debugSymbolLevel = "FULL"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DOPUS_BUILD_PROGRAMS=OFF",
                    "-DOPUS_BUILD_TESTING=OFF",
                    "-DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF",
                    "-DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF"
                )
                cFlags += listOf("-O3")
                cppFlags += listOf("-O3", "-std=c++17")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        noCompress += "so"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "FULL"
            }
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
        prefab = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Ensure pre-stripped 3rd-party AAR native libraries (WebRTC, MLKit, CameraX) contain a symbol table
// entry prior to AGP's strip/extract tasks so BUNDLE-METADATA/com.android.tools.build.debugsymbols
// is always populated in the release App Bundle (.aab) for Google Play Console.
tasks.matching { it.name == "mergeReleaseNativeLibs" }.configureEach {
    val injected = project.objects.newInstance<InjectedExecOps>()
    val ndkDirProvider = androidComponents.sdkComponents.ndkDirectory
    doLast {
        val ndkDir = ndkDirProvider.orNull?.asFile ?: return@doLast
        if (!ndkDir.exists()) return@doLast
        val prebuiltDir = ndkDir.resolve("toolchains/llvm/prebuilt")
        val searchRoot = if (prebuiltDir.exists()) prebuiltDir else ndkDir
        val llvmObjcopy = searchRoot
            .walkTopDown()
            .maxDepth(if (prebuiltDir.exists()) 4 else 6)
            .firstOrNull { it.name == "llvm-objcopy" && it.canExecute() }
        if (llvmObjcopy != null) {
            outputs.files.asFileTree.matching { include("**/*.so") }.forEach { soFile ->
                injected.execOps.exec {
                    commandLine(
                        llvmObjcopy.absolutePath,
                        "--add-symbol",
                        "proxi_debug_sym=.text:0",
                        soFile.absolutePath
                    )
                    isIgnoreExitValue = true
                }
            }
        }
    }
}

dependencies {
    // Core Android/Compose
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")

    // Google Oboe (Apache 2.0) low-latency AAudio MMAP playback via Prefab
    implementation("com.google.oboe:oboe:1.11.2")

    // WebRTC (Stream's build of Google's WebRTC)
    implementation("io.getstream:stream-webrtc-android:1.3.10")

    // Ktor Server (Host) & Client (Peer) for WebSockets
    val ktorVersion = "3.6.3"
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
    implementation("io.ktor:ktor-client-websockets:$ktorVersion")

    // QR Code Generation
    implementation("com.google.zxing:core:3.6.0")

    // CameraX & MLKit for QR Scanning
    val cameraxVersion = "1.7.0"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // Testing
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.06.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
