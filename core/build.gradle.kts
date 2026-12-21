plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
dependencies {
    implementation(libs.okhttp)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.coroutines.test)
}
tasks.withType<Test>().configureEach {
    maxHeapSize = "256m"
    // Local classes own their temp directories and loopback servers. Keep opt-in Go
    // fixtures serial: their account and control files may be shared across classes.
    val goFixture = listOf(
        "SPOFIFY_FIXTURE_", "SPOFIFY_V3_FIXTURE_", "SPOFIFY_FAST_START_FIXTURE", "CROSS_NATIVE_", "SPOFIFY_GO_",
    ).any { providers.environmentVariablesPrefixedBy(it).get().isNotEmpty() }
    maxParallelForks = if (goFixture) 1 else minOf(4, gradle.startParameter.maxWorkerCount)
    inputs.property("tokenFixture", providers.environmentVariable("SPOFIFY_FIXTURE_ORIGIN").orElse(""))
    System.getenv("TMPDIR")?.let { systemProperty("java.io.tmpdir", it) }
    System.getenv("HOME")?.let { systemProperty("user.home", it) }
}
