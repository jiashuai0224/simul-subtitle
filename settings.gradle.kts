pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}
rootProject.name = "simul-subtitle"
include(":core", ":app", ":desktop", ":domain", ":subtitle-coordinator", ":engine-gemini", ":media-session", ":storage-android", ":audio-capture-android", ":android-app")
