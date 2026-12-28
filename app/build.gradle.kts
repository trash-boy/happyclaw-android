plugins {
    alias(libs.plugins.paparazzi)
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Opt in with -Pjituo=true; keep the phone launcher and controls unchanged.
val jituo = providers.gradleProperty("jituo").orNull == "true"

android {
    namespace = "io.happyclaw.android"
    compileSdk = 35
    // Android paints the starting window before Compose can read the saved appearance.
    if (jituo) sourceSets.getByName("main").res.srcDir("src/jituo/res")
    defaultConfig {
        applicationId = "io.happyclaw.android"
        targetSdk = 35
        versionCode = if (jituo) 2 else 1
        versionName = if (jituo) "0.1.1-jituo" else "0.1.0"
        manifestPlaceholders["launcherLabel"] = if (jituo) "@string/car_app_name" else "@string/app_name"
        buildConfigField("boolean", "JITUO", jituo.toString())
        minSdk = 28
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

if (jituo) {
    val jituoSnapshotsDir = layout.projectDirectory.dir("src/test/snapshots-jituo").asFile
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
