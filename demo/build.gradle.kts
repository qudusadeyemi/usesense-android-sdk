import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Push (DemoPush): the demo's Firebase app, read from local.properties.
val demoLocal = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun firebase(key: String) = "\"${demoLocal.getProperty("demo.firebase.$key", "")}\""

android {
    namespace = "com.usesense.demo"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.usesense.demo"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // Push (DemoPush): the demo's Firebase app, from local.properties so the
        // demo builds without one (no push token then).
        buildConfigField("String", "FIREBASE_APP_ID", firebase("appId"))
        buildConfigField("String", "FIREBASE_PROJECT_ID", firebase("projectId"))
        buildConfigField("String", "FIREBASE_API_KEY", firebase("apiKey"))
        buildConfigField("String", "FIREBASE_SENDER_ID", firebase("senderId"))
    }

    buildTypes {
        release {
            // R8 on, like a customer's release build (and Flutter's default), so
            // the SDK's consumer-rules.pro is exercised by our own device tests.
            // With it off, a missing keep rule only shows up in customer apps
            // (2026-11-20: protobuf renamed -> no face mesh on Flutter release).
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":sdk"))

    // Human at Address is an optional module: the address, location, check-in, door
    // and visit steps, background observation and the address progress screen.
    // DemoActivity registers it (AddressCheck.register()).
    implementation(project(":sdk-address"))

    // The door scan (Human at Address Phase 2b) is a further optional module. Build the
    // demo with it by passing -PdemoDoorScan=true; without it the door step takes photos.
    if (providers.gradleProperty("demoDoorScan").orNull == "true") {
        implementation(project(":sdk-ar"))
    }

    // Explicit stdlib: gradle.properties sets kotlin.stdlib.default.dependency=false
    // project-wide, so every module must declare kotlin-stdlib itself.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Push for the address prompts (DemoPush): hosted push and the test relay.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")

    // Mock server for demo mode
    implementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    testImplementation("junit:junit:4.13.2")
}
