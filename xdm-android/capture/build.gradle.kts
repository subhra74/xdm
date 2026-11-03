import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// xdm-capture (media detection), compiled from the Maven module's sources like :core.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

val captureDir = rootDir.resolve("../xdm-capture")

sourceSets {
    main {
        kotlin.setSrcDirs(listOf(captureDir.resolve("src/main/java")))
        java.setSrcDirs(emptyList<File>())
        resources.setSrcDirs(emptyList<File>())
    }
    test {
        kotlin.setSrcDirs(listOf(captureDir.resolve("src/test/java")))
        java.setSrcDirs(emptyList<File>())
        resources.setSrcDirs(emptyList<File>())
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
    api(project(":core"))

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
