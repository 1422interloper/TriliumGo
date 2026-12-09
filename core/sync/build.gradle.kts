// Trilium sync protocol: wire format, hashing and the sync loop.
// Pure JVM (no Android APIs) so it is fast to unit test and could be reused by other clients.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(platform(libs.okhttp.bom))
    api(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

// The real-server integration test runs only when scripts/trilium-it.sh passes a server address.
tasks.test {
    providers.gradleProperty("triliumItUrl").orNull?.let { systemProperty("trilium.it.url", it) }
    providers.gradleProperty("triliumItPassword").orNull?.let { systemProperty("trilium.it.password", it) }
    inputs.property("triliumItUrl", providers.gradleProperty("triliumItUrl").orElse(""))
    testLogging { events("failed", "skipped"); showStandardStreams = providers.gradleProperty("triliumItUrl").isPresent; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
