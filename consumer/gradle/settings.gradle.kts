pluginManagement {
    val kotlinVersion: String by settings
    val androidPluginVersion: String by settings
    plugins {
        kotlin("multiplatform") version kotlinVersion
        id("com.android.kotlin.multiplatform.library") version androidPluginVersion
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
rootProject.name = "consumer"
