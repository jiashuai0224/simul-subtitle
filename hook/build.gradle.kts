plugins { id("com.android.application") }

android {
    namespace = "io.github.korenkrita.simulsub.hook"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.korenkrita.simulsub.hook"
        minSdk = 26
        targetSdk = 32
        versionCode = 1
        versionName = "1.0.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Supplied by LSPosed at runtime; do not package the framework API.
    compileOnly("de.robv.android.xposed:api:82")
}
