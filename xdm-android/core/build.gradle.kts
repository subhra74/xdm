import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// xdm-core, compiled from the Maven module's sources so both builds share one tree.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

val coreDir = rootDir.resolve("../xdm-core")

sourceSets {
    main {
        kotlin.setSrcDirs(listOf(coreDir.resolve("src/main/java")))
        java.setSrcDirs(emptyList<File>())
        resources.setSrcDirs(emptyList<File>())
    }
    test {
        kotlin.setSrcDirs(listOf(coreDir.resolve("src/test/java")))
        java.setSrcDirs(emptyList<File>())
        resources.setSrcDirs(listOf(coreDir.resolve("src/test/resources")))
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.conscrypt.openjdk.uber)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// Same setup as xdm-core's Surefire config: Test* classes, a fresh JVM per class (the download
// tests leak threads and sockets on purpose), and the NTLM export for TestNtlmAuth.
tasks.test {
    useJUnitPlatform()
    filter { includeTestsMatching("*.Test*") }
    forkEvery = 1
    jvmArgs("--add-exports", "java.base/com.sun.security.ntlm=ALL-UNNAMED")
}
