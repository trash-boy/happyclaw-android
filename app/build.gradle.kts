import groovy.json.JsonOutput
import java.net.URI
import java.net.URISyntaxException

plugins {
    alias(libs.plugins.paparazzi)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Opt in with -Pjituo=true; keep the phone launcher and controls unchanged.
val jituo = providers.gradleProperty("jituo").orNull == "true"

// Opt-in release preflight. Local car builds can still run without an update service.
tasks.register("validateJituoRelease") {
    group = "verification"
    description = "Check the Jituo update manifest URL and release version code."
    val enabledCarBuild = jituo
    val manifestUrl = providers.gradleProperty("jituoUpdateUrl")
    val code = providers.gradleProperty("jituoVersionCode")
    doLast {
        check(enabledCarBuild) { "Set -Pjituo=true for a Jituo release." }
        val uri = try { URI(manifestUrl.getOrElse("")) } catch (_: URISyntaxException) { null }
        check(uri?.host != null && uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port in 1..65535)) {
            "Set -PjituoUpdateUrl to an HTTPS manifest URL without credentials."
        }
        check((code.orNull?.toIntOrNull() ?: 0) > 2) {
            "Set -PjituoVersionCode above the development default (2) and the last published version."
        }
    }
}

android {
    namespace = "io.happyclaw.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.happyclaw.android"
        targetSdk = 35
        versionCode = if (jituo) {
            providers.gradleProperty("jituoVersionCode").orNull?.takeIf { it.isNotBlank() }?.toInt() ?: 2
        } else 1
        versionName = if (jituo) {
            providers.gradleProperty("jituoVersionName").orNull?.takeIf { it.isNotBlank() } ?: "0.1.1-jituo"
        } else "0.1.0"
        val updateUrl = if (jituo) providers.gradleProperty("jituoUpdateUrl").getOrElse("") else ""
        buildConfigField("String", "JITUO_UPDATE_URL", JsonOutput.toJson(updateUrl))
        manifestPlaceholders["launcherLabel"] = if (jituo) "@string/car_app_name" else "@string/app_name"
        buildConfigField("boolean", "JITUO", jituo.toString())
        minSdk = 28
    }
    if (jituo) {
        // Keep package-install permission and the APK FileProvider path out of phone builds.
        listOf("debug", "release").forEach { variant ->
            sourceSets.getByName(variant) {
                manifest.srcFile("src/jituo/AndroidManifest.xml")
                res.srcDir("src/jituo/res")
            }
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

val jituoSnapshotsDir = layout.projectDirectory.dir("src/test/snapshots-jituo").asFile
if (jituo) {
    // Isolate Jituo car-variant Paparazzi goldens from phone goldens (`src/test/snapshots`).
    // Register `doFirst` during script evaluation so PaparazziPlugin's later `onVariants` `doFirst`
    // is prepended ahead of ours (LIFO), letting ours override `paparazzi.snapshot.dir` right
    // before test execution.
    tasks.withType<Test>().configureEach {
        inputs.files(fileTree(jituoSnapshotsDir)).withPathSensitivity(PathSensitivity.RELATIVE)
        doFirst {
            jituoSnapshotsDir.mkdirs()
            systemProperties["paparazzi.snapshot.dir"] = jituoSnapshotsDir.absolutePath
        }
    }
} else {
    // This suite forces car mode in both builds. Changes to its car goldens must also
    // invalidate the standard variant's cached test result.
    tasks.withType<Test>().configureEach {
        inputs.files(fileTree(jituoSnapshotsDir) {
            include("images/*_JituoViewportSnapshotTest_*.png", "images/*_CockpitViewportSnapshotTest_*.png")
        }).withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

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
