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

// Glasmio is vendored unchanged under third_party/glasmio and consumed as a
// composite build. No other Android UI component library is used by the app.
includeBuild("third_party/glasmio")
