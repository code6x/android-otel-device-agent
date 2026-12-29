plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release version: -PversionName=0.1.0 (the release workflow passes it).
// versionCode is made from it: 0.1.0 -> 100, 1.2.3 -> 10203.
val appVersionName = (findProperty("versionName") as String?) ?: "0.1.0-dev"
val appVersionCode = appVersionName.substringBefore('-').split('.').let { p ->
    (p.getOrNull(0)?.toIntOrNull() ?: 0) * 10000 + (p.getOrNull(1)?.toIntOrNull() ?: 0) * 100 +
        (p.getOrNull(2)?.toIntOrNull() ?: 0)
}.coerceAtLeast(1)

// Where the self-update looks for the newest release. Another address is only for the emulator
// test (docs/update-tests.md); a release never sets it.
val updateUrl = (findProperty("updateUrl") as String?)
    ?: "https://api.github.com/repos/code6x/android-otel-device-agent/releases/latest"

// Release signing comes only from the environment (see docs/release.md). No key is in git.
val keystoreFile: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "dev.code6x.otelagent"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.code6x.otelagent"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "UPDATE_URL", "\"$updateUrl\"")
    }

    signingConfigs {
        if (keystoreFile != null) {
            create("release") {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No git info in the APK: a build from a source archive (no .git) must give the same APK.
            vcsInfo.include = false
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures { buildConfig = true }

    // No signed dependency list in the APK: F-Droid and IzzyOnDroid ask for this (it is
    // encrypted with a Google key, so no one else can read or rebuild it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // All OpenTelemetry core artifacts are held at one version (the spike: mixed versions
    // crashed at start). Update them by hand: docs/release.md.
    implementation(enforcedPlatform("io.opentelemetry:opentelemetry-bom:1.69.1"))
    implementation("io.opentelemetry:opentelemetry-sdk-metrics")
    implementation("io.opentelemetry:opentelemetry-sdk-logs")
    // The OTLP protobuf marshalers, for the own file queue.
    implementation("io.opentelemetry:opentelemetry-exporter-otlp-common")
    // OpAMP (remote config). It pulls a newer OpenTelemetry API; the platform above holds it.
    implementation("io.opentelemetry.contrib:opentelemetry-opamp-client:1.63.0-alpha")
    // It also pulls OkHttp 5.5.1, which needs compileSdk 37 (not in AGP 8.10). 5.1.0 is what
    // the spike ran on Android with.
    implementation("com.squareup.okhttp3:okhttp") { version { strictly("5.1.0") } }

    // Shizuku (#4): shell-user commands for the optional collectors. The provider gets the binder.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    // Android's org.json is a stub in unit tests; use the real one there.
    testImplementation("org.json:json:20261213")
    testImplementation("io.opentelemetry.proto:opentelemetry-proto:1.12.0-alpha")
}
