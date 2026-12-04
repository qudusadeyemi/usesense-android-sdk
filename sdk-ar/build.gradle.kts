import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

// The door scan (Human at Address Phase 2b): the optional AR module.
//
// Published as ai.usesense:sdk-ar next to ai.usesense:sdk and
// ai.usesense:sdk-address, with the same version. It is the only artifact that
// links ARCore: the address module finds it at runtime (META-INF/services, else
// the class name in DoorScanProvider) and reports the door capability `photo`
// without it.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jlleitschuh.gradle.ktlint")
    id("com.vanniktech.maven.publish")
}

ktlint {
    android.set(true)
    ignoreFailures.set(true)
}

android {
    namespace = "com.usesense.sdk.ar"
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
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            all { it.jvmArgs("-Djdk.attach.allowAttachSelf=true") }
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

    // Same group and version as ai.usesense:sdk; the POM depends on ai.usesense:sdk-address:<sdkVersion>.
    coordinates("ai.usesense", "sdk-ar", sdkVersion)

    if (hasSigningKey) {
        publishToMavenCentral(automaticRelease = true)
        signAllPublications()
    }

    pom {
        name.set("UseSense Android SDK: door scan (AR)")
        description.set(
            "Optional module for the UseSense Android SDK: the Human at Address door scan on ARCore. " +
                "Add it next to ai.usesense:sdk-address to offer the scan on phones that support ARCore; without it " +
                "the SDK takes frontage photos.",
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
    // The address module (the DoorScanProvider hook, the door step), and through it
    // the core SDK; `api` so a host that adds only sdk-ar still gets both.
    api(project(":sdk-address"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")

    // ARCore. The manifest marks it optional, so a phone without it still installs the app.
    implementation("com.google.ar:core:1.50.0")

    // Fused location at 1 Hz during the scan. Already a dependency of :sdk at the same
    // version, so it adds nothing to an app.
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("io.mockk:mockk:1.13.12")
}
