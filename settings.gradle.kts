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
        // spake2-java (Kadb pairing dependency) is published on JitPack
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "S10Watchdog"
include(":app")
