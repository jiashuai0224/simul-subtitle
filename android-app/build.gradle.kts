plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "io.github.korenkrita.simulsub"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.korenkrita.simulsub"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "2.0.0-rebuild"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(project(":domain"))
    implementation(project(":engine-gemini"))
    implementation(project(":subtitle-coordinator"))
    implementation(project(":media-session"))
    implementation(project(":storage-android"))
    implementation(project(":audio-capture-android"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    compileOnly("de.robv.android.xposed:api:82")
    testImplementation("junit:junit:4.13.2")
}
