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

rootProject.name = "CherryGateway"
include(":app")

// Use the vendored Glasmio composite build. Native packaging adaptations are
// documented in THIRD_PARTY_NOTICES.md.
includeBuild("third_party/glasmio")
