// The local database: Trilium's synced rows, entity changes and sync state, in Room.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

android {
    namespace = "interloper.io.triliumgo.data"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        minSdk = 24
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // java.time (used by the sync code) needs Android 8 without this; minSdk is 24.
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        unitTests.all { test ->
            // Robolectric loads its native SQLite; allow it without the JDK's warning.
            test.jvmArgs("--enable-native-access=ALL-UNNAMED")
            // Real-server tests run only when scripts/trilium-it.sh passes a server address; the same
            // block is in core/sync/build.gradle.kts. -PtriliumItOnly runs just those tests.
            val url = providers.gradleProperty("triliumItUrl")
            url.orNull?.let { test.systemProperty("trilium.it.url", it) }
            providers.gradleProperty("triliumItPassword").orNull?.let { test.systemProperty("trilium.it.password", it) }
            test.inputs.property("triliumItUrl", url.orElse(""))
            if (providers.gradleProperty("triliumItOnly").isPresent) test.filter.includeTestsMatching("*ServerTest")
            test.testLogging {
                events("failed", "skipped")
                showStandardStreams = url.isPresent
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}

kotlin {
    explicitApi()
}

room {
    // Exported schemas are versioned in git so migrations can be tested.
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    api(project(":core:sync"))
    api(libs.androidx.room.runtime) // TriliumDatabase (a RoomDatabase) is public API
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation(testFixtures(project(":core:sync")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
