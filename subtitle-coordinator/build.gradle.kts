plugins {
    id("org.jetbrains.kotlin.jvm")
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":domain"))
    implementation(project(":engine-gemini"))
    testImplementation("junit:junit:4.13.2")
}
