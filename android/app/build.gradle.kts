plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Properties

// Public Firebase/Google client config lives in the ignored local.properties
// (tapswoop.firebaseApiKey, tapswoop.firebaseApplicationId,
// tapswoop.firebaseProjectId, tapswoop.googleWebClientId). These are client
// identifiers, not secrets; the Google OAuth secret stays server-side in the
// Firebase console. Blank values keep Firebase unconfigured: sign-in and
// analytics stay inert and onboarding falls back to ungated Continue.
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun localProp(name: String): String = localProps.getProperty(name, "").trim()
fun buildConfigString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "app.recordly.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.tapswoop.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "FIREBASE_API_KEY", buildConfigString(localProp("tapswoop.firebaseApiKey")))
        buildConfigField(
            "String",
            "FIREBASE_APPLICATION_ID",
            buildConfigString(localProp("tapswoop.firebaseApplicationId")),
        )
        buildConfigField(
            "String",
            "FIREBASE_PROJECT_ID",
            buildConfigString(localProp("tapswoop.firebaseProjectId")),
        )
        buildConfigField(
            "String",
            "GOOGLE_WEB_CLIENT_ID",
            buildConfigString(localProp("tapswoop.googleWebClientId")),
        )
    }

    buildFeatures {
        // BuildConfig carries the public Firebase client identifiers above.
        buildConfig = true
    }

    providers.gradleProperty("recordlyDebugKeystore").orNull?.let { keyPath ->
        signingConfigs.getByName("debug").storeFile = file(keyPath)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // The debug package is a separate Firebase Android app; prefer its
            // application id when one is configured (tapswoop.firebaseApplicationIdDebug).
            buildConfigField(
                "String",
                "FIREBASE_APPLICATION_ID",
                buildConfigString(
                    localProp("tapswoop.firebaseApplicationIdDebug")
                        .ifBlank { localProp("tapswoop.firebaseApplicationId") },
                ),
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    // The renderer ships ~30 MB of JS/WASM; leave it uncompressed so the
    // server can stream it and the installer stays fast.
    androidResources {
        noCompress += listOf("wasm", "mp4", "webm")
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media3:media3-transformer:1.9.4")
    // Firebase Auth + Analytics (versions managed by the BOM). Initialized
    // manually from BuildConfig in FirebaseHost; no google-services plugin.
    implementation(platform("com.google.firebase:firebase-bom:33.1.2"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-analytics")
    // Android Credential Manager: the system Google account picker.
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
