plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.indiotube.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.indiotube.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 142
        versionName = "0.1.42"
    }

    // The keystore and its passwords are never committed. Provide them in
    // ~/.gradle/gradle.properties or as -P properties to produce a signed
    // release; without them `assembleRelease` builds an unsigned APK so
    // anyone can compile the project from a fresh clone.
    val releaseKeystore = file("keystore/indiotube-release.keystore")
    val storePass = project.findProperty("indiotubeStorePassword") as String?
    val keyPass = project.findProperty("indiotubeKeyPassword") as String?
    val hasReleaseSigning = releaseKeystore.exists() && !storePass.isNullOrBlank() && !keyPass.isNullOrBlank()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = storePass
                keyAlias = "indiotube"
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            // R8 stays off on purpose: the app leans on reflection and dynamic
            // JSON parsing, and a stripped release that crashes in the field is
            // worse than a slightly larger APK. (Verified experimentally:
            // enabling R8 neither fixes desugaring rewrites nor is free —
            // it fails on Rhino's java.beans/javax.script references.)
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // NewPipeExtractor calls the Java 10+ Charset overloads of
        // java.net.URLDecoder/URLEncoder, which only exist on Android API 33+.
        // Without desugaring, tapping any video on an older device (e.g. an
        // Android 10 phone) dies with NoSuchMethodError inside the extractor
        // and takes the whole process down. Desugaring ships replacements
        // for those methods and rewrites the calls to them.
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        resources.excludes += "META-INF/DEPENDENCIES"
        resources.excludes += "META-INF/LICENSE*"
        resources.excludes += "META-INF/INDEX.LIST"
    }
    testOptions {
        unitTests {
            // Robolectric needs the merged resources to inflate the Compose
            // test host activity.
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-process:2.8.6")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    // Backports the java.* APIs NewPipeExtractor needs on API < 33 (see
    // isCoreLibraryDesugaringEnabled above). The _nio artifact is required,
    // not plain desugar_jdk_libs: only the nio flavor desugars the
    // Charset overloads of URLDecoder/URLEncoder (per NewPipeExtractor's
    // README) — with the plain artifact D8 merely outlines those calls to
    // the platform methods and they still crash below API 33.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    // QR pairing for the desktop sync: bundles the zxing decoder with a
    // camera scan activity; no Google Play Services required.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.media3:media3-test-utils:1.4.1")
    testImplementation("androidx.media3:media3-test-utils-robolectric:1.4.1")
    // Renders the real composables in a Robolectric test so the layout of a
    // screen can be asserted, not just its logic.
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
