package io.happyclaw.domain

import kotlinx.serialization.Serializable

@Serializable
data class WebFeatureDescriptor(
    val id: String,
    val title: String,
    val subtitle: String,
    val systemImage: String,
    val category: FeatureCategory,
    val webRoute: String,
    val webPageFile: String,
    val apiPrefix: String,
    val primaryTab: AppTab? = null,
    val platformDestination: PlatformDestination? = null,
)
