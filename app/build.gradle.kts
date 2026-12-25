plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.loomview.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.loomview.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-p2"

        // SECURITY: remote (http/https/ws/wss) sub-resources are blocked by UrlPolicy by default.
        // Developers can opt in for debugging only:  ./gradlew assembleDebug -Ploomview.allowRemoteContent=true
        // Release builds also have no INTERNET permission, so this flag has no effect there.
        val allowRemoteContent =
            (project.findProperty("loomview.allowRemoteContent") as? String)?.toBoolean() ?: false
        buildConfigField("boolean", "ALLOW_REMOTE_CONTENT", allowRemoteContent.toString())
    }

    buildTypes {
        // Verification-only variant (N-4): like debug, plus cleartext to the
        // emulator host for positive-control probes. Never distribute.
        create("verify") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = false
            // proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Note: configure your own signingConfig here before publishing to Google Play
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Core / Compose
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // DataStore (settings)
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Room (recent files / favorites)
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Hilt (DI)
    implementation("com.google.dagger:hilt-android:2.51.1")
    ksp("com.google.dagger:hilt-android-compiler:2.51.1")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Coil (thumbnails)
    implementation("io.coil-kt:coil-compose:2.6.0")

    // SAF 檔案存取輔助
    implementation("androidx.documentfile:documentfile:1.0.1")

    debugImplementation("androidx.compose.ui:ui-tooling")

    // Unit tests (pure JVM; UrlPolicy's string-based helpers)
    testImplementation("junit:junit:4.13.2")
}
