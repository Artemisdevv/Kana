import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.artemis.ebookreader.pdf"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.recyclerview)
    implementation(libs.pdfiumandroid)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.uiautomator)
}

// Compile the probe only for the self-targeted instrumentation APK.
abstract class CompilePdfProbe : DefaultTask() {
    @get:InputFile abstract val source: RegularFileProperty
    @get:InputFile abstract val compiler: RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun compile() {
        for ((abi, target) in mapOf("arm64-v8a" to "aarch64", "armeabi-v7a" to "armv7a",
            "x86" to "i686", "x86_64" to "x86_64")) {
            val output = outputDirectory.get().file("$abi/libkana_probe.so").asFile
            output.parentFile.mkdirs()
            check(ProcessBuilder(compiler.get().asFile.path, "--target=$target-linux-android24",
                "-shared", "-fPIC", "-Wl,-z,max-page-size=16384", source.get().asFile.path, "-ldl", "-o", output.path)
                .inheritIO().start().waitFor() == 0)
        }
    }
}

val probeCompiler = androidComponents.sdkComponents.sdkDirectory.map {
    val host = when {
        System.getProperty("os.name").startsWith("Windows") -> "windows-x86_64"
        System.getProperty("os.name").startsWith("Mac") -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    it.file("ndk/28.2.13676358/toolchains/llvm/prebuilt/$host/bin/clang" +
        if (host.startsWith("windows")) ".exe" else "")
}
androidComponents.onVariants { variant ->
    variant.androidTest?.sources?.jniLibs?.addGeneratedSourceDirectory(
        tasks.register<CompilePdfProbe>("compilePdfProbe") {
            source.set(layout.projectDirectory.file("src/androidTest/cpp/pdf_probe.c"))
            compiler.set(probeCompiler)
        }, CompilePdfProbe::outputDirectory
    )
}
