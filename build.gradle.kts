plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

group = "fr.berliat.googledrivebackup"

kotlin {
    applyDefaultHierarchyTemplate()

    android {
        namespace = "fr.berliat.googledrivebackup"
        compileSdk = 36
        minSdk = 26

        compilerOptions {
            jvmTarget.set(
                org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
            )
        }

        packaging {
            resources {
                excludes += "/META-INF/INDEX.LIST"
                excludes += "/META-INF/DEPENDENCIES"
            }
        }
    }
    
    iosX64()
    iosArm64()
    iosSimulatorArm64()

    // SwiftPM dependencies are only declared on macOS, where the swiftPMImport cinterop can be
    // produced. On Linux (NixOS) the block below is never evaluated, so no cinterop is registered
    // and the "Cross Compilation with Cinterop Not Supported" warning does not fire. Opt out
    // explicitly with -PskipSwiftDependencies even on macOS.
    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX && !project.hasProperty("skipSwiftDependencies")) {
        swiftPMDependencies {
            swiftPackage(
                url = url("https://github.com/google/GoogleSignIn-iOS.git"),
                version = from("9.2.0"),
                products = listOf(product("GoogleSignIn"))
            )
            swiftPackage(
                url = url("https://github.com/google/google-api-objectivec-client-for-rest.git"),
                version = from("5.4.0"),
                products = listOf(product("GoogleAPIClientForREST_Drive"))
            )
        }
    }

    sourceSets {
        getByName("commonMain") {
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.7.1-0.6.x-compat")
                implementation("io.github.vinceglb:filekit-core:0.13.0")
            }
        }
        getByName("androidMain") {
            dependencies {
                implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
                implementation("com.google.android.gms:play-services-auth:21.5.1")
                implementation("com.google.apis:google-api-services-drive:v3-rev20250829-2.0.0")
            }
        }
    }
}
