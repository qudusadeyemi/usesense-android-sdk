import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

// Human at Address: the optional address module.
//
// Published as ai.usesense:sdk-address next to ai.usesense:sdk, with the same
// version. It holds every address screen and the background observation, with
// their permissions, receivers and dependencies (fused location, WorkManager).
// The core SDK carries none of it: the module registers itself with the Flow
// runner at app start (AddressCheck.register(), also done by
// AddressCheck.configure), and only then does the runner announce the address
// capabilities. Without it the server sends a plain form for an address step.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jlleitschuh.gradle.ktlint")
    id("com.vanniktech.maven.publish")
}

ktlint {
    android.set(true)
    ignoreFailures.set(true)
}

android {
    namespace = "com.usesense.sdk.address"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
        aarMetadata {
            minCompileSdk = 28
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        // As in :sdk: metadata readable by Kotlin 1.9 consumers (React Native).
        apiVersion = "2.0"
        languageVersion = "2.0"
        // The core's module-to-module API (FlowRunnerExtension and friends).
        freeCompilerArgs += "-opt-in=com.usesense.sdk.InternalUseSenseApi"
    }

    buildFeatures {
        compose = true
    }

    lint {
        abortOnError = false
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            // Robolectric runs the real runner Activity and the address screens.
            isIncludeAndroidResources = true
            all {
                it.jvmArgs("-Djdk.attach.allowAttachSelf=true")
                it.maxHeapSize = "2g"
            }
        }
    }
}

val sdkVersion: String by project

val hasSigningKey: Boolean = run {
    val fromProperty = providers.gradleProperty("signingInMemoryKey").orNull
    val fromEnv = System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey")
    !fromProperty.isNullOrBlank() || !fromEnv.isNullOrBlank()
}

mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            variant = "release",
            sourcesJar = true,
            publishJavadocJar = true,
        ),
    )

    // Same group and version as ai.usesense:sdk; the POM depends on ai.usesense:sdk:<sdkVersion>.
    coordinates("ai.usesense", "sdk-address", sdkVersion)

    if (hasSigningKey) {
        publishToMavenCentral(automaticRelease = true)
        signAllPublications()
    }

    pom {
        name.set("UseSense Android SDK: Human at Address")
        description.set(
            "Optional module for the UseSense Android SDK: Human at Address. The address, location, " +
                "check-in, door and agent visit steps of a Flow, background observation, and the address " +
                "progress screen and reminders. Add it next to ai.usesense:sdk only if you verify addresses.",
        )
        inceptionYear.set("2026")
        url.set("https://github.com/qudusadeyemi/usesense-android-sdk")
        licenses {
            license {
                name.set("Proprietary")
                url.set("https://github.com/qudusadeyemi/usesense-android-sdk/blob/main/LICENSE")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("usesense")
                name.set("UseSense")
                email.set("support@usesense.ai")
                url.set("https://usesense.ai")
            }
        }
        scm {
            connection.set("scm:git:git://github.com/qudusadeyemi/usesense-android-sdk.git")
            developerConnection.set("scm:git:ssh://github.com/qudusadeyemi/usesense-android-sdk.git")
            url.set("https://github.com/qudusadeyemi/usesense-android-sdk")
        }
    }
}

afterEvaluate {
    publishing {
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/qudusadeyemi/usesense-android-sdk")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                    password = System.getenv("GITHUB_TOKEN")
                }
            }
        }
    }
}

dependencies {
    // The core SDK (the runner, the extension hook, the face capture); `api` so a
    // host that adds only sdk-address still gets the SDK.
    api(project(":sdk"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")

    // Background observation (spec 8.1, 8.5): fused location, geofencing and
    // Activity Recognition, and WorkManager for the periodic floor, the bursts
    // and the uploads. Neither raises kotlin-stdlib above 2.0.x (SDK-2). work
    // 2.9.1, not 2.10: 2.10 needs compileSdk 35 in every consumer.
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // The same versions as :sdk, so the module adds no second copy to an app.
    val cameraVersion = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraVersion")
    implementation("androidx.camera:camera-camera2:$cameraVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraVersion")
    implementation("androidx.camera:camera-view:$cameraVersion")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.2")
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
    // WorkManager and CameraX answer with a ListenableFuture; at run time it comes with them (and with :sdk).
    compileOnly("com.google.guava:guava:27.0.1-android")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("io.mockk:mockk:1.13.12")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.work:work-testing:2.9.1")
    testImplementation("org.jetbrains.kotlin:kotlin-reflect:2.0.21")
}
