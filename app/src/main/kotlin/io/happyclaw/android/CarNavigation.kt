package io.happyclaw.android

import io.happyclaw.domain.CarDestination

internal fun launchCarNavigation(
    destination: CarDestination,
    launch: (String) -> Unit,
    copy: (String) -> Unit,
    showToast: (Int) -> Unit,
) {
    // Try the intent directly. Android package visibility can hide an installed receiver.
    try {
        launch(destination.geoUri)
        return
    } catch (_: RuntimeException) {
        // Includes ActivityNotFoundException, SecurityException and vendor launcher failures.
    }
    val message = try {
        copy(destination.query)
        R.string.car_navigation_copied
    } catch (_: RuntimeException) {
        R.string.car_navigation_copy_failed
    }
    try {
        showToast(message)
    } catch (_: RuntimeException) {
        // Some head units also restrict system notifications.
    }
}
