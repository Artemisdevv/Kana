pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "EBookReader"
include(":app", ":book-formats")
include(":reader-pdf")


if (providers.gradleProperty("readiumSnapshot").isPresent) {
    include(":readium-pagination")
    project(":readium-pagination").projectDir = file("tools/readium-pagination")
}
