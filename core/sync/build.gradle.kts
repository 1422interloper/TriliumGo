// Trilium sync protocol: wire format, hashing and the sync loop.
// Pure JVM (no Android APIs) so it is fast to unit test and could be reused by other clients.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    // Shared test code (reference store, store contract, real-server scenarios) for other modules.
    `java-test-fixtures`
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

    testFixturesApi(libs.junit)
    testFixturesApi(libs.kotlinx.coroutines.test)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

// Test fixtures are test code: no explicit-API rules there.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestFixturesKotlin") {
    compilerOptions.freeCompilerArgs.add("-Xexplicit-api=disable")
}

// Real-server tests run only when scripts/trilium-it.sh passes a server address; the same block is
// in core/data/build.gradle.kts. -PtriliumItOnly runs just those tests.
tasks.test {
    val url = providers.gradleProperty("triliumItUrl")
    url.orNull?.let { systemProperty("trilium.it.url", it) }
    providers.gradleProperty("triliumItPassword").orNull?.let { systemProperty("trilium.it.password", it) }
    inputs.property("triliumItUrl", url.orElse(""))
    if (providers.gradleProperty("triliumItOnly").isPresent) filter.includeTestsMatching("*ServerTest")
    testLogging {
        events("failed", "skipped")
        showStandardStreams = url.isPresent
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
