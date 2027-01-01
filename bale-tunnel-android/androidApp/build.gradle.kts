import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace  = "ai.bale.proxy"
    compileSdk = 34
    // Pinned NDK (cargo-ndk uses it to cross-compile the Rust crates).
    // r28 supports the API 24 floor webrtc-rs needs (getifaddrs).
    ndkVersion = "28.0.13004108"
    val tagVersion = System.getenv("BALE_VERSION_NAME")?.takeIf { it.isNotBlank() }
    val parsedVersionCode = tagVersion
        ?.split('.')
        ?.mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        ?.let { p ->
            val major = p.getOrElse(0) { 0 }
            val minor = p.getOrElse(1) { 0 }
            val patch = p.getOrElse(2) { 0 }
            major * 10_000 + minor * 100 + patch
        }
        ?.takeIf { it > 0 }

    defaultConfig {
        applicationId = "ai.bale.proxy"
        // 24 (Android 7.0) is required by the webrtc-rs transport: it
        // links getifaddrs/freeifaddrs for network-interface enumeration,
        // which Android's libc only exposes at API >= 24. ~98% of devices.
        minSdk        = 24
        targetSdk     = 34
        // Default must stay above every previously shipped build
        // (1.0 / code 1) so Android accepts install-over updates.
        versionCode   = parsedVersionCode ?: 101
        versionName   = tagVersion ?: "1.1"
        // Packaged ABIs are chosen per build type (below) — do NOT set
        // abiFilters here. defaultConfig.abiFilters merges (set union)
        // into every build type, so anything listed here is forced into
        // ALL of them (that's why release was shipping x86_64). cargo-ndk
        // cross-compiles all three ABIs regardless via its own `-t` list
        // and stages them in ../rust/jniLibs; abiFilters only selects
        // which of those get packaged into the APK.
    }
    // The Rust workspace stages its output into ../rust/jniLibs
    // in the standard cargo-ndk <abi>/<lib>.so layout. Picked up
    // here as the JNI source set.
    sourceSets["main"].jniLibs.srcDir(file("../rust/jniLibs"))

    val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
    val ksPass = System.getenv("ANDROID_KEYSTORE_PASSWORD")
    val ksAlias = System.getenv("ANDROID_KEY_ALIAS")
    val ksKeyPass = System.getenv("ANDROID_KEY_PASSWORD")
    // Fixed signing key committed with the fork (base64 PKCS12).
    // Without it, CI builds fall back to each runner's ephemeral
    // debug keystore: every APK then has a different signature and
    // Android refuses to install it over the previous one
    // ("App not installed"), forcing an uninstall that wipes the
    // Bale login. Env-provided keystore (tag releases) still wins.
    val bundledKsB64 = file("../keystore/release.p12.b64")
    val bundledKs: java.io.File? = if (bundledKsB64.exists()) {
        val out = layout.buildDirectory.file("release.p12").get().asFile
        out.parentFile.mkdirs()
        out.writeBytes(java.util.Base64.getMimeDecoder().decode(bundledKsB64.readText()))
        out
    } else null
    val envSigning = !ksPath.isNullOrBlank() && file(ksPath).exists()
            && !ksPass.isNullOrBlank() && !ksAlias.isNullOrBlank() && !ksKeyPass.isNullOrBlank()
    val hasReleaseSigning = envSigning || bundledKs != null

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeType = "PKCS12"
                storeFile = if (envSigning) file(ksPath!!) else bundledKs!!
                storePassword = if (envSigning) ksPass else "bale-tunnel-signing-2027"
                keyAlias = if (envSigning) ksAlias else "bale"
                keyPassword = if (envSigning) ksKeyPass else "bale-tunnel-signing-2027"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled   = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
            // arm64 covers ~all modern devices; armv7 keeps old 32-bit
            // phones working. No x86_64 — that's emulators only, not worth
            // ~7 MB in a shipped release.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }
    buildFeatures { viewBinding = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-process:2.7.0")
    // No webrtc-sdk AAR — the transport is webrtc-rs (pure Rust), so there
    // are no libwebrtc Java sidecars to load.
}

// ── Rust → JNI shim build ───────────────────────────────────────────────
// Invokes cargo-ndk to cross-compile the Rust workspace for the
// ABIs declared above and stages the .so output into ../rust/
// jniLibs/<abi>/. `preBuild` depends on this so a clean Gradle
// build runs the Rust compile first and then merges the
// artefacts into the APK.
val rustDir         = file("$projectDir/../rust")
val rustJniLibs     = file("$rustDir/jniLibs")
// The portable `lktunnel` core lives at the repo top-level — moved
// out of the android-only workspace so CLI / host-side consumers
// can share it. The android shims still live at $rustDir.
val lktunnelCore    = file("$projectDir/../../lktunnel-rust/lktunnel")
// The Bale-signaling core. Same arrangement — host-shared crate
// at the repo top-level, JNI shim under $rustDir.
val baleSignaling   = file("$projectDir/../../bale-signaling-rust/bale-signaling")
val rustAbiArgs     = listOf("arm64-v8a", "armeabi-v7a", "x86_64").flatMap { listOf("-t", it) }
val cargoProfileFlag = if (project.hasProperty("rustDebug")) emptyList() else listOf("--release")

val cargoBuild by tasks.registering(Exec::class) {
    group       = "build"
    description = "Cross-compile the Rust workspace for Android ABIs via cargo-ndk."
    workingDir  = rustDir
    val sdkDir      = android.sdkDirectory.absolutePath
    val ndkVer      = android.ndkVersion
    val ndkHome     = "$sdkDir/ndk/$ndkVer"
    environment("ANDROID_NDK_HOME", ndkHome)
    val homeCargoBin = "${System.getProperty("user.home")}/.cargo/bin"
    environment("PATH", "$homeCargoBin:${System.getenv("PATH") ?: ""}")
    val cargo = "$homeCargoBin/cargo"
    // Link the native libs against the same API level as `minSdk`.
    // cargo-ndk otherwise defaults to API 21, but the webrtc-rs transport
    // links getifaddrs/freeifaddrs which Android's libc only provides at
    // API >= 24 — so without this the .so fails to link once webrtc-rs is
    // in the shim. Kept in sync with `minSdk` (24) above.
    val apiLevel = (android.defaultConfig.minSdk ?: 24).toString()
    // Wrap in bash so a cargo failure surfaces its tail as GitHub
    // Actions ::error:: annotations (visible without log access).
    val cargoCmd = (listOf(cargo, "ndk") + rustAbiArgs +
        listOf("--platform", apiLevel, "-o", rustJniLibs.absolutePath, "build") + cargoProfileFlag)
        .joinToString(" ")
    commandLine(
        "bash", "-c",
        cargoCmd + " 2>&1 | tee /tmp/cargo-build.log; " +
        "rc=\${PIPESTATUS[0]}; " +
        "if [ \$rc -ne 0 ]; then " +
        "tail -n 60 /tmp/cargo-build.log | sed 's/%/%25/g' | while IFS= read -r l; do echo \"::error title=CARGO::\$l\"; done; " +
        "exit \$rc; fi"
    )
    // Source-set inputs — anything a human edit would touch.
    inputs.file("$rustDir/Cargo.toml")
    inputs.dir("$lktunnelCore/src")
    inputs.file("$lktunnelCore/Cargo.toml")
    inputs.dir("$baleSignaling/src")
    inputs.file("$baleSignaling/Cargo.toml")
    // Single merged JNI shim — see `lktunnel-jni/Cargo.toml` for
    // the rationale. Produces `liblktunnel_jni.so`.
    inputs.dir("$rustDir/lktunnel-jni/src")
    inputs.file("$rustDir/lktunnel-jni/Cargo.toml")
    // Shared JNI helper crate (HandleRegistry + runtime + JVM
    // cache + continuation bridge). Used by the merged shim, so
    // edits here must invalidate the cached .so.
    inputs.dir("$rustDir/jni-shared/src")
    inputs.file("$rustDir/jni-shared/Cargo.toml")
    outputs.dir(rustJniLibs)
}

afterEvaluate {
    tasks.matching { it.name == "preBuild" }.configureEach {
        dependsOn(cargoBuild)
    }
}

androidComponents {
    onVariants { variant ->

        val appName = "BaleTunnel"
        val buildType = variant.buildType

        // Get versionName safely from outputs
        variant.outputs.forEach { output ->

            val versionName = output.versionName.orElse("1.0").get()

            (output as VariantOutputImpl).outputFileName.set(
                "${appName}-${versionName}-${buildType}.apk"
            )
        }
    }
}

gradle.buildFinished {
    val f = failure
    if (f != null) {
        fun esc(s: String) = s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        println("::error title=GRADLE_FAILURE::" + esc(f.message ?: f.toString()))
        var c = f.cause
        var depth = 0
        while (c != null && depth < 8) {
            println("::error title=CAUSE_" + depth + "::" + esc(c.message ?: c.toString()))
            c = c.cause
            depth++
        }
    }
}
