import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { alias(libs.plugins.android.library) }

// Ship exactly the native sources and build glue used for this APK.
val mobiSource = tasks.register<Zip>("packageMobiSource") {
    destinationDirectory.set(layout.buildDirectory.dir("mobiAssets/licenses"))
    archiveFileName.set("kana-mobi-source.zip")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(projectDir) {
        include("README.md", "build.gradle.kts", "consumer-rules.pro", "src/main/**")
    }
}

android {
    namespace = "com.artemis.ebookreader.formats"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") }
    }
    sourceSets.getByName("main").assets.directories.add(layout.buildDirectory.dir("mobiAssets").get().asFile.path)
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("build/mobi-fixtures"))
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild").configure { dependsOn(mobiSource) }

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    implementation("org.jsoup:jsoup:1.23.2")
}
