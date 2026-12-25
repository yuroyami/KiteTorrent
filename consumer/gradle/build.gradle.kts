import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The tests of the folder above in a Gradle project, like most apps are one, and against the artifacts
// instead of the modules. compileSdk and the Android plugin are the oldest ones that docs/platforms.md names.
// .github/scripts/stage.py runs it, with the oldest compilers too.
plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

fun given(name: String) = providers.gradleProperty(name).get()

repositories {
    // Nobody else may answer for our own.
    exclusiveContent {
        forRepository {
            maven(given("staged")) { isAllowInsecureProtocol = true }
        }
        filter { includeGroup("io.github.yuroyami") }
    }
    google()
    mavenCentral()
}

kotlin {
    jvm { compilerOptions { jvmTarget = JvmTarget.JVM_11 } }
    js { nodejs() }
    android {
        namespace = "io.github.yuroyami.kitetorrent.consumer"
        compileSdk = given("compileSdk").toInt()
        minSdk = 21
        withHostTest {}
    }
    val apple = listOf(iosArm64(), iosSimulatorArm64(), iosX64())
    val tests = file(given("tests"))
    sourceSets {
        commonTest {
            kotlin.srcDir(tests.resolve("test"))
            dependencies {
                implementation(kotlin("test"))
                implementation("io.github.yuroyami:kitetorrent:${given("libraryVersion")}")
            }
        }
        val withEngine by creating {
            dependsOn(commonTest.get())
            kotlin.srcDir(tests.resolve("test@withEngine"))
            dependencies { implementation("io.github.yuroyami:kitetorrent-session:${given("libraryVersion")}") }
        }
        jvmTest { dependsOn(withEngine) }
        getByName("androidHostTest").dependsOn(withEngine)
        for (one in apple) one.compilations["test"].defaultSourceSet.dependsOn(withEngine)
    }
}
