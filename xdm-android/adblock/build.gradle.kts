import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Ad-block filter engine: plain Kotlin with no Android types, so it is tested on the JVM.
plugins {
    alias(libs.plugins.kotlin.jvm)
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
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The list benchmark reads the bundled snapshot from the app's assets.
    systemProperty("xdm.adblock.lists", rootDir.resolve("app/src/main/assets/adblock").path)
    testLogging { showStandardStreams = true }
}
