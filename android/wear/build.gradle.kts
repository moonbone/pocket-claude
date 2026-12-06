plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// The server's public address is not in the code: it comes from -Ppocket.serverUrl, the
// POCKET_SERVER_URL environment variable, or POCKET_SERVER_URL in android/.env (git-ignored).
// Without it the build stops, rather than make an app that can't reach anything.
fun serverUrl(): String {
    providers.gradleProperty("pocket.serverUrl").orNull?.takeIf { it.isNotBlank() }?.let { return it }
    System.getenv("POCKET_SERVER_URL")?.takeIf { it.isNotBlank() }?.let { return it }
    val env = rootProject.file(".env")
    if (env.exists()) {
        env.readLines().map { it.trim() }.firstOrNull { it.startsWith("POCKET_SERVER_URL=") }
            ?.substringAfter('=')?.trim()?.trim('"')?.takeIf { it.isNotBlank() }?.let { return it }
    }
    throw GradleException("Set POCKET_SERVER_URL in android/.env (see android/.env.example), the environment, or -Ppocket.serverUrl")
}

val serverUrl = serverUrl()

android {
    namespace = "dev.moonbone.pocketclaude.wear"
    compileSdk = 35

    defaultConfig {
        // The Data Layer only connects apps with the same package and signing key,
        // which is how the phone hands the server URL and token to the watch.
        applicationId = "dev.moonbone.pocketclaude"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Library strings in other languages are most of resources.arsc.
        resourceConfigurations += listOf("en", "iw")
        buildConfigField("String", "API_PATH", "\"/pc/api\"")
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$serverUrl\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
        // Pairs with the phone's beta build: same suffix, same key, so the Data Layer joins them.
        create("beta") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta"
            buildConfigField("String", "API_PATH", "\"/pc/beta/api\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.navigation)
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.expression)
    implementation(libs.wear.protolayout.material3)
    implementation(libs.wear.complications.data.source)
    implementation(libs.wear.ongoing)
    implementation(libs.wear.input)
    implementation(libs.androidx.concurrent.futures)
    implementation(libs.play.services.wearable)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
}
