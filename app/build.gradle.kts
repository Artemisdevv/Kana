import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
}

val releaseSigningProperties = Properties().apply {
    val properties = rootProject.file("keystore.properties")
    if (properties.isFile) properties.inputStream().use { load(it) }
}
val releaseKeyStore = releaseSigningProperties.getProperty("storeFile")
    ?.takeIf { it.isNotBlank() }?.let { file(it) }
val releaseSigningAvailable = releaseKeyStore?.isFile == true &&
    listOf("storePassword", "keyAlias", "keyPassword").all {
        !releaseSigningProperties.getProperty(it).isNullOrBlank()
    }

android {
    namespace = "com.artemis.ebookreader"
    compileSdk = 37

    // Let isolated parsers map DEX from the APK instead of inflating a private copy per document.
    packaging.dex.useLegacyPackaging = false

    signingConfigs {
        create("release") {
            if (releaseSigningAvailable) {
                storeFile = releaseKeyStore
                storePassword = releaseSigningProperties.getProperty("storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.artemis.ebookreader"
        minSdk = 24
        targetSdk = 36
        versionCode = 12
        versionName = "2.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets.getByName("androidTest").assets.srcDir("schemas")
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file(".gradle/pagination-validation-fixtures"))
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("build/mobi-fixtures"))

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        named("debug") {
            applicationIdSuffix = ".debug"
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
        create("performance") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".debug"
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks.add("release")
        }
    }

    sourceSets {
        val readiumVariant = if (project.hasProperty("readiumSnapshot")) "readiumSnapshot" else "readiumStock"
        named("main") {
            kotlin.srcDirs("src/$readiumVariant/kotlin")
        }
    }
}

// Keep large Debug DEX files directly mappable. Shrunk APKs benefit from compression.
androidComponents.onVariants { variant ->
    if (variant.buildType == "release" || variant.buildType == "performance") {
        variant.packaging.dex.useLegacyPackaging.set(true)
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
}

tasks.configureEach {
    if (name in setOf("validateSigningRelease", "packageRelease", "packageReleaseBundle", "signReleaseBundle")) {
        doFirst {
            check(releaseSigningAvailable) {
                "Configure the permanent Kana release keystore in local keystore.properties before packaging."
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", layout.projectDirectory.dir("schemas").asFile.absolutePath)
}

dependencies {
    implementation(project(":reader-pdf"))
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.adaptive)
    implementation(libs.androidx.compose.adaptive.layout)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.compose)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(project(":book-formats"))
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    if (project.hasProperty("readiumSnapshot")) {
        implementation(project(":readium-pagination"))
    } else {
        implementation(libs.readium.navigator)
    }
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    coreLibraryDesugaring(libs.desugar.jdk)
}
