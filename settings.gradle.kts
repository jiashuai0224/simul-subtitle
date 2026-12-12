pluginManagement {
    repositories {
        google()
        maven { url = uri("https://maven.aliyun.com/repository/public/") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        maven { url = uri("https://maven.aliyun.com/repository/public/") }
        mavenCentral()
        maven { url = uri("https://api.xposed.info/") }
    }
}
rootProject.name = "LiveTrans"
include(":domain", ":subtitle-coordinator", ":engine-gemini", ":media-session", ":storage-android", ":audio-capture-android", ":android-app")
