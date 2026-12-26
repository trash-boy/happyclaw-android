plugins {
    alias(libs.plugins.paparazzi)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Opt in with -Pjituo=true; keep the phone launcher and controls unchanged.
val jituo = providers.gradleProperty("jituo").orNull == "true"
val jituoUpdateUrl = if (jituo) providers.gradleProperty("jituoUpdateUrl").orNull?.trim().orEmpty() else ""
val jituoVersionCode = if (jituo) {
    providers.gradleProperty("jituoVersionCode").orNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { raw ->
            raw.toIntOrNull()?.takeIf { it > 0 }
                ?: throw GradleException("Invalid -PjituoVersionCode='$raw': must be a positive integer")
        }
} else {
    null
}
val jituoVersionName = if (jituo) {
    providers.gradleProperty("jituoVersionName").orNull?.trim()?.takeIf { it.isNotEmpty() }
} else {
    null
}

fun escapeBuildConfigString(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(ch)
        }
    }
}

android {
    namespace = "io.happyclaw.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.happyclaw.android"
        targetSdk = 35
        versionCode = if (jituo) (jituoVersionCode ?: 2) else 1
        versionName = if (jituo) (jituoVersionName ?: "0.1.1-jituo") else "0.1.0"
        manifestPlaceholders["launcherLabel"] = if (jituo) "@string/car_app_name" else "@string/app_name"
        buildConfigField("boolean", "JITUO", jituo.toString())
        buildConfigField("String", "JITUO_UPDATE_URL", "\"${escapeBuildConfigString(jituoUpdateUrl)}\"")
        minSdk = 28
    }
    if (jituo) {
        sourceSets {
            getByName("debug").manifest.srcFile("src/jituo/AndroidManifest.xml")
            getByName("release").manifest.srcFile("src/jituo/AndroidManifest.xml")
            getByName("debug").res.srcDir("src/jituo/res")
            getByName("release").res.srcDir("src/jituo/res")
        }
    }
    buildTypes {
        release {
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(project.layout.projectDirectory.file("compose_stability.conf"))
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core:domain"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)
    implementation(libs.markdown.m3)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)
    implementation(libs.zxing.core)
    implementation(libs.code.scanner)
    implementation(libs.compose.icons)
    implementation(project(":core:design"))
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    implementation(libs.datastore.preferences)
    implementation(libs.serialization.json)
}
