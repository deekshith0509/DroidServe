import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is sourced from a (git-ignored) keystore.properties at the repo root, or env
// vars, so no secret lives in the build script. Absent → release is signed with the debug key,
// which still installs for personal sideloading (swap in a real keystore for distribution).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKeystore = (keystoreProps.getProperty("storeFile") ?: System.getenv("DS_STORE_FILE")) != null

android {
    namespace = "com.deekshith.droidserve"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.deekshith.droidserve"
        minSdk = 24
        targetSdk = 35
        versionCode = 59
        versionName = "1.25.0"
    }

    signingConfigs {
        getByName("debug").apply {
            storeFile = rootProject.file("keystore/debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (hasReleaseKeystore) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile") ?: System.getenv("DS_STORE_FILE"))
            storePassword = keystoreProps.getProperty("storePassword") ?: System.getenv("DS_STORE_PASSWORD")
            keyAlias = keystoreProps.getProperty("keyAlias") ?: System.getenv("DS_KEY_ALIAS")
            keyPassword = keystoreProps.getProperty("keyPassword") ?: System.getenv("DS_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName(if (hasReleaseKeystore) "release" else "debug")
        }
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        // StreamResolver uses java.util.Base64, which Android only supplies from API 26.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true  // required for Robolectric to resolve the manifest
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // Core Android
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Compose BOM
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    // ✅ Material Icons (required for FolderOpen, Wifi, etc.)
    implementation("androidx.compose.material:material-icons-extended")

    // ✅ DocumentFile (required for scoped storage handling)
    implementation("androidx.documentfile:documentfile:1.0.1")

    // HTTP server
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    // QR generation
    implementation("com.google.zxing:core:3.5.3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    // Real org.json on the JVM test classpath so API round-trip tests can parse the
    // exact bytes the server emits (the android.jar org.json is a stub in unit tests).
    testImplementation("org.json:json:20240303")
    // Robolectric — Android API stubs for JVM unit tests. HttpServerRouteTest boots a real
    // NanoHTTPD instance and hits it with HTTP calls, which requires android.util.Base64,
    // android.os.SystemClock, etc. Test-only; does not ship in the APK.
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core-ktx:1.5.0")
}
