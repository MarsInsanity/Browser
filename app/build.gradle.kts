import java.time.Duration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

val versionNameEnv: String = System.getenv("VERSION_NAME") ?: "0.1.0-dev"
val versionCodeEnv: Int = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1

// Release signing comes from the environment (GitHub Actions secrets) or keystore.properties.
val signingProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(env: String, prop: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: signingProps.getProperty(prop)

val releaseStoreFile = signingValue("STRATA_KEYSTORE", "storeFile")
val hasReleaseSigning = releaseStoreFile != null && file(releaseStoreFile).exists()
val requireReleaseSigning = project.findProperty("requireReleaseSigning") == "true"
if (requireReleaseSigning && !hasReleaseSigning) {
    throw GradleException("Private release signing is required; configure STRATA_* or keystore.properties")
}

android {
    namespace = "app.strata.browser"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.strata.browser"
        minSdk = 26
        targetSdk = 36
        versionCode = versionCodeEnv
        versionName = versionNameEnv
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        // Public development key for debug and local builds. CI release builds require the private
        // STRATA_* key; -PrequireReleaseSigning=true also enforces it locally.
        create("shared") {
            storeFile = file("debug-shared.keystore")
            storePassword = "strata-public-dev"
            keyAlias = "strata-dev"
            keyPassword = "strata-public-dev"
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = signingValue("STRATA_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("STRATA_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("STRATA_KEY_PASSWORD", "keyPassword")
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release")
            else signingConfigs.getByName("shared")
        }
        debug {
            signingConfig = signingConfigs.getByName("shared")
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

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        jniLibs.useLegacyPackaging = false
    }

    androidResources {
        // Filter lists and scripts are read as streams; keep them uncompressed only if large.
        noCompress += listOf("dat")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                // No favicon fetches from live sites: they made screenshots depend on the network.
                it.systemProperty("strata.offline", "true")
                // NativeBlockingTest runs against a host build of the blocker (skipped locally without one).
                val hostBlocker = rootProject.file("rust/adblock-jni/target/release/" + System.mapLibraryName("strata_adblock"))
                it.systemProperty("strata.adblockHostLib", hostBlocker.absolutePath)
                it.inputs.files(hostBlocker).withPropertyName("adblockHostLib")
            }
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
        )
    }
}

// ---- Rust (adblock-rust JNI bridge) -------------------------------------------------------
val rustDir = rootProject.file("rust/adblock-jni")
val jniOut = file("src/main/jniLibs")
val rustAbis = (findProperty("rustAbis") as String?)?.split(',')?.map { it.trim() }
    ?: listOf("arm64-v8a", "armeabi-v7a", "x86_64")

// Package only the ABIs built for: libraries other ABIs left in jniLibs by earlier builds are stale,
// and an ABI without the blocker library would run with blocking silently off.
android.defaultConfig.ndk.abiFilters += rustAbis

val buildRust by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the adblock-rust JNI library with cargo-ndk"
    onlyIf { !project.hasProperty("skipRust") }
    workingDir = rustDir
    inputs.dir(rustDir.resolve("src"))
    inputs.file(rustDir.resolve("Cargo.toml"))
    inputs.file(rustDir.resolve("Cargo.lock")).optional()
    inputs.property("abis", rustAbis)
    outputs.dir(jniOut)
    val args = mutableListOf("cargo", "ndk")
    rustAbis.forEach { args += listOf("-t", it) }
    // --lib: the compile_lists tool is for the host; building it per ABI is another fat-LTO link.
    args += listOf("-P", "26", "-o", jniOut.absolutePath, "build", "--release", "--lib")
    commandLine(args)
}

tasks.named("preBuild") { dependsOn(buildRust) }

// Unit tests run against debug only: the release variant lacks the Compose test activity
// (ui-test-manifest is debugImplementation), so `./gradlew test` would fail every ScreenshotTest.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { (it as com.android.build.api.variant.HasUnitTestBuilder).enableUnitTest = false }
}

// ScreenshotTest writes app/screenshots/*.png, which Gradle doesn't track as task outputs: a record
// run must really run, never count as up to date or come from the build cache with stale images.
val recordingScreenshots = gradle.startParameter.taskNames.any { it.contains("Roborazzi", ignoreCase = true) }

// A Compose test that never goes idle fails this task instead of using up the CI job's hour.
// Failures print the assertion message and cause chain, not just the exception class.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(15))
    if (recordingScreenshots) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("ScreenshotTest writes app/screenshots outside the task outputs") { true }
    }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
    }
}

dependencies {
    implementation(project(":sync"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.animation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.window)
    implementation(libs.androidx.work)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.palette)
    implementation(libs.androidx.media)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.androidx.test.ext)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
