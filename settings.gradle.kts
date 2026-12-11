pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral(); maven { url = uri("https://api.xposed.info/") }; maven { url = uri("https://maven.aliyun.com/repository/public/") } }
}
rootProject.name = "simul-subtitle"
include(":core", ":app", ":desktop", ":hook")
