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
    namespace = "dev.moonbone.pocketclaude"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.moonbone.pocketclaude"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$serverUrl\"")
        buildConfigField("String", "API_PATH", "\"/pc/api\"")
        // Background work the stable app already does on the same phone; off by default in the beta.
        buildConfigField("boolean", "BACKGROUND_DEFAULT", "true")
    }

    buildTypes {
        // Shrunk so the APK is small enough to send to the phone; signed with
        // the debug key since it's only ever sideloaded.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
        // Installs next to the stable app and talks to the beta server (the agent), which the
        // stable server passes through at /pc/beta/api. Same key as release, so the beta watch
        // app (same suffix) still pairs with it over the Data Layer.
        create("beta") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta"
            buildConfigField("String", "API_PATH", "\"/pc/beta/api\"")
            buildConfigField("boolean", "BACKGROUND_DEFAULT", "false")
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
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.savedstate.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.androidx.work)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    implementation(libs.play.services.wearable)
    implementation(libs.play.services.location)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
}
