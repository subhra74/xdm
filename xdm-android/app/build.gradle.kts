import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "xdm.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.xtremedownloadmanager.android"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    // The Play upload key, from ~/.gradle/gradle.properties (never in the repo):
    //   xdm.upload.storeFile, xdm.upload.storePassword, xdm.upload.keyAlias, xdm.upload.keyPassword
    // Without them the release build stays unsigned. Play re-signs with the app signing key it holds.
    val uploadStore = providers.gradleProperty("xdm.upload.storeFile").orNull
    val uploadKey = if (uploadStore == null) null else signingConfigs.create("upload") {
        storeFile = file(uploadStore)
        storePassword = providers.gradleProperty("xdm.upload.storePassword").get()
        keyAlias = providers.gradleProperty("xdm.upload.keyAlias").get()
        keyPassword = providers.gradleProperty("xdm.upload.keyPassword").get()
    }

    buildTypes {
        release {
            signingConfig = uploadKey
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }

    // The compiled filter lists are memory-mapped straight from the APK, so they must be stored
    // uncompressed (the Play download is compressed anyway).
    androidResources {
        noCompress += listOf("xab", "xsl")
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}


/**
 * Compiles the ad blocker's built-in filter lists (adblock/lists) and scriptlet libraries
 * (adblock/scriptlets) into assets/adblock (one .xab per list, scriptlets.xsl), so the phone never parses
 * list text. See private-docs/docs/android-adblock-compiled.md.
 */
abstract class CompileAdblockAssets : JavaExec() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val lists: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scriptlets: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
}

val adblockTools: Configuration by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

val compileAdblockAssets = tasks.register<CompileAdblockAssets>("compileAdblockAssets") {
    group = "adblock"
    description = "Compiles the built-in filter lists and scriptlet libraries into the APK's assets."
    classpath = adblockTools
    mainClass.set("xdm.adblock.tools.CompileAssets")
    lists.set(rootDir.resolve("adblock/lists"))
    scriptlets.set(rootDir.resolve("adblock/scriptlets"))
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(lists.get().asFile.path, scriptlets.get().asFile.path, outputDir.get().asFile.path)
        },
    )
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(compileAdblockAssets, CompileAdblockAssets::outputDir)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":capture"))
    implementation(project(":manager"))
    implementation(project(":adblock"))
    implementation(libs.androidx.webkit)
    adblockTools(project(":adblock-tools"))

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
