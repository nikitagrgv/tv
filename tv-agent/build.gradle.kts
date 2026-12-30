// Input helper that the phone app pushes to the TV and runs with app_process (it is not
// installed). Plain Java with no dependencies, so the APK stays a few KB.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.tvspam.agent"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.tvspam.agent"
        minSdk = 26
        targetSdk = 30
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
