import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The Rust core lives in `core/`; its Kotlin bindings and .so are build
// outputs, never committed. See AGENTS.md.
val coreDir = rootProject.layout.projectDirectory.dir("core")
val bindingsDir = layout.buildDirectory.dir("generated/uniffi")
val jniLibsDir = layout.buildDirectory.dir("generated/jniLibs")

// ABIs shipped to devices. Release is arm64-only; debug also carries x86_64 so
// the app runs on the emulator and instrumentation can exercise the JNI
// boundary there.
val deviceAbis = listOf("arm64-v8a")
val debugAbis = deviceAbis + "x86_64"
// The Rust build produces every ABI we might package; the filters below decide
// what a given APK actually contains.
val rustAbis = debugAbis

// Changes that must invalidate the Rust build/bindings, not just core/src.
val cargoInputs = files(
    rootProject.file("Cargo.toml"),
    rootProject.file("Cargo.lock"),
    coreDir.file("Cargo.toml"),
    coreDir.file("build.rs"),
    coreDir.file("uniffi.toml"),
)

android {
    namespace = "dev.yicam.client"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.yicam.client"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            ndk {
                abiFilters += debugAbis
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            ndk {
                abiFilters += deviceAbis
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDir(bindingsDir)
    sourceSets["main"].jniLibs.srcDir(jniLibsDir)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}

// --- Rust wiring -----------------------------------------------------------
// Plain Exec tasks rather than a plugin, to keep the build auditable. Both run
// before `preBuild`.

val buildRust by tasks.registering(Exec::class) {
    group = "rust"
    description = "Cross-compile the Rust core for the shipped ABIs."
    workingDir = coreDir.asFile
    val out = jniLibsDir.get().asFile.absolutePath
    val targets = rustAbis.flatMap { listOf("-t", it) }
    commandLine(listOf("cargo", "ndk", "-o", out) + targets + listOf("build", "--release", "--locked"))
    inputs.files(cargoInputs)
    inputs.dir(coreDir.dir("src"))
    outputs.dir(jniLibsDir)
}

val generateBindings by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generate the Kotlin bindings from the Rust core."
    workingDir = rootProject.projectDir
    val out = bindingsDir.get().asFile.absolutePath
    commandLine("cargo", "run", "-q", "-p", "bindgen", "--", "bindings", "src:yi_cam_core", out)
    inputs.files(cargoInputs)
    inputs.dir(coreDir.dir("src"))
    inputs.dir(rootProject.layout.projectDirectory.dir("bindgen/src"))
    outputs.dir(bindingsDir)
}

tasks.named("preBuild") {
    dependsOn(buildRust, generateBindings)
}
