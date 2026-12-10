plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "interloper.io.triliumgo"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "interloper.io.triliumgo"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // java.time (used by the sync code) needs Android 8 without this; minSdk is 24.
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        unitTests {
            // Robolectric (Compose UI tests, the real-server test) needs the merged resources.
            isIncludeAndroidResources = true
            all { test ->
                test.jvmArgs("--enable-native-access=ALL-UNNAMED")
                // Real-server tests run only when scripts/trilium-it.sh passes a server address; the
                // same block is in the core modules. -PtriliumItOnly runs just those tests.
                val url = providers.gradleProperty("triliumItUrl")
                url.orNull?.let { test.systemProperty("trilium.it.url", it) }
                providers.gradleProperty("triliumItPassword").orNull?.let { test.systemProperty("trilium.it.password", it) }
                test.inputs.property("triliumItUrl", url.orElse(""))
                if (providers.gradleProperty("triliumItOnly").isPresent) test.filter.includeTestsMatching("*ServerTest")
                test.testLogging {
                    events("failed", "skipped")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                }
            }
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}


dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Trilium sync protocol (pure JVM module) and the local database
    implementation(project(":core:sync"))
    implementation(project(":core:data"))

    // AndroidX core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)

    // Lifecycle / ViewModel
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.richeditor.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    // Hilt's bundled kotlin-metadata-jvm lags behind Kotlin releases; align it with our Kotlin version.
    ksp(libs.kotlin.metadata.jvm)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)

    // Persistence (the Trilium database itself lives in :core:data) and background work
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    // Kotlin
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Networking
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.kotlinx.serialization)
    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging.interceptor)

    // Unit tests
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.okhttp.bom))
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(testFixtures(project(":core:sync")))
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    // Instrumented tests
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.hilt.android.testing)
    kspAndroidTest(libs.hilt.compiler)
    kspAndroidTest(libs.kotlin.metadata.jvm)
}
