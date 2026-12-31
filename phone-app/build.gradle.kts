plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tvspam.phone"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.tvspam.phone"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Pure-JVM ADB client: lets the phone talk to the TV's adbd directly over Wi-Fi.
    implementation("dev.mobile:dadb:1.2.10")

    testImplementation("junit:junit:4.13.2")
}

// Ship the tv-agent helper inside the phone app: it is pushed to the TV on connect.
abstract class BundleAgent : DefaultTask() {
    @get:InputFile
    abstract val apk: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        apk.get().asFile.copyTo(outputDir.file("tv-agent.jar").get().asFile, overwrite = true)
    }
}

val bundleAgent = tasks.register<BundleAgent>("bundleAgent") {
    dependsOn(":tv-agent:assembleDebug")
    apk.set(project(":tv-agent").layout.buildDirectory.file("outputs/apk/debug/tv-agent-debug.apk"))
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleAgent, BundleAgent::outputDir)
}
