import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Build-time tools for the ad blocker; never part of the APK. `fetchLists` refreshes the list
// snapshots in adblock/lists (a release step, run by hand); the app's build runs CompileAssets.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":adblock"))
    implementation(libs.kotlinx.serialization.json)
}

tasks.register<JavaExec>("fetchLists") {
    group = "adblock"
    description = "Downloads the built-in filter lists into adblock/lists (release step)."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("xdm.adblock.tools.FetchLists")
    args(rootDir.resolve("adblock/lists").path)
    // A list may be replaced even if it shrank a lot: ./gradlew :adblock-tools:fetchLists -Pforce
    if (project.hasProperty("force")) args("--force")
}
