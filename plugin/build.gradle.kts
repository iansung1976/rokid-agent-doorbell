plugins {
    id("com.android.application")
}

// Release signing comes from the NEXUS_RELEASE_* environment variables (never from files in the repo).
apply(from = rootProject.file("gradle/plugin-release-signing.gradle"))

android {
    namespace = "com.dasong.rokidbus.plugin.xiaomi"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dasong.rokidbus.plugin.xiaomi"
        minSdk = 30
        targetSdk = 36
        versionCode = 8
        versionName = "0.2.6"
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Pinned to the published Rokid Nexus SDK 0.28.0 contract.
val nexusSdkVersion = "sdk-v0.28.0"

dependencies {
    implementation("com.github.Anezium.Rokid-Nexus:bus-client:$nexusSdkVersion")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
