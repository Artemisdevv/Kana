plugins {
    alias(libs.plugins.android.library)
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.20"
}

val navigator = rootProject.file(".gradle/readium-pagination-source/readium/navigator")

android {
    namespace = "org.readium.r2.navigator"
    compileSdk = 37
    defaultConfig { minSdk = 24 }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    sourceSets.getByName("main").apply {
        manifest.srcFile(navigator.resolve("src/main/AndroidManifest.xml"))
        java.srcDir(navigator.resolve("src/main/java"))
        kotlin.directories.add(navigator.resolve("src/main/java").absolutePath)
        res.srcDir(navigator.resolve("src/main/res"))
        assets.srcDir(navigator.resolve("src/main/assets"))
    }
}

dependencies {
    api(libs.readium.shared)
    implementation(files(navigator.resolve("libs/PhotoView-2.3.0.jar")))
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.fragment:fragment-ktx:1.9.0")
    implementation("androidx.legacy:legacy-support-core-ui:1.0.0")
    implementation("androidx.lifecycle:lifecycle-common-java8:2.11.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.media3:media3-session:1.11.0")
    implementation("androidx.media3:media3-common-ktx:1.11.0")
    implementation("androidx.media3:media3-exoplayer:1.11.0")
    implementation(libs.androidx.webkit)
    implementation("com.jakewharton.timber:timber:5.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(libs.kotlinx.serialization.json)
    implementation("org.jsoup:jsoup:1.23.2")
}
