package io.happyclaw.kit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Vendor-neutral, passive read-only vehicle/cockpit snapshot returned by optional
 * `GET /api/cockpit/snapshot`. Unknown or missing telemetry fields remain `null`
 * (`unknown != 0`, `missing != 正常`), and fetching this route must never wake a sleeping vehicle.
 */
@Serializable
enum class CockpitSnapshotStatus {
    @SerialName("fresh") Fresh,
    @SerialName("stale") Stale,
    @SerialName("sleeping") Sleeping,
    @SerialName("partial") Partial,
    @SerialName("unauthorized") Unauthorized,
    @SerialName("unsupported") Unsupported,
    @SerialName("error") Error,
}

@Serializable
data class CockpitSnapshot(
    val status: CockpitSnapshotStatus = CockpitSnapshotStatus.Unsupported,
    val capturedAt: String? = null,
    val socPercent: Int? = null,
    val rangeKm: Int? = null,
    val tripDistanceKm: Double? = null,
    val energyKwhPer100Km: Double? = null,
    val cabinTempCelsius: Double? = null,
    val message: String? = null,
) {
    val isRenderableTelemetry: Boolean
        get() = status != CockpitSnapshotStatus.Unsupported
}
