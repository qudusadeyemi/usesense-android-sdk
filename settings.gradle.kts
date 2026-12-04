pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "usesense-android"
include(":sdk")
include(":sdk-address")
include(":sdk-ar")
include(":demo")
