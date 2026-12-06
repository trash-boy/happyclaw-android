plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin { jvmToolchain(17) }

dependencies {
    api(libs.coroutines.core)
    api(libs.serialization.json)
    implementation(libs.markdown.parser)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    api(libs.okhttp)
    testImplementation(libs.mockwebserver)
}

tasks.withType<Test>().configureEach {
    val liveEnvironment = listOf(
        "HAPPYCLAW_E2E_URL",
        "HAPPYCLAW_E2E_USERNAME",
        "HAPPYCLAW_E2E_PASSWORD",
        "HAPPYCLAW_E2E_2FA",
        "HAPPYCLAW_E2E_ALLOW_WRITES",
    )
    liveEnvironment.forEach { name ->
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
    // Live results depend on server state; never reuse local or build-cache results.
    val liveEnabled = providers.environmentVariable("HAPPYCLAW_E2E_URL").isPresent
    if (liveEnabled) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Live HappyClaw server configured") { true }
    }
}
