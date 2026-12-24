plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.coroutines.core)
    api(libs.serialization.json)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
}

tasks.test {
    maxHeapSize = "384m"
    // Set by CI and by hand to test against the real server; those tests are skipped otherwise.
    System.getenv("SF_TEST_SERVER_BINARY")?.let { inputs.file(it); environment("SF_TEST_SERVER_BINARY", it) }
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
