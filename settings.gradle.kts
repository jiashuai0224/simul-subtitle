pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral(); maven { url = uri("https://artifactory.appodeal.com/appodeal-public/") }; maven { url = uri("https://maven.aliyun.com/repository/public/") }; maven { url = uri("https://api.xposed.info/") } }
}
rootProject.name = "simul-subtitle"
include(":core", ":app", ":desktop", ":hook")
