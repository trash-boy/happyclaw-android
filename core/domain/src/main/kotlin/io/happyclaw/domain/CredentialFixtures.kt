package io.happyclaw.domain

import io.happyclaw.kit.*

val HappyClawFixtures.credentialApps get() = listOf(
    CredentialApp("demo-vault", "研发工具", "developer-tools", icon = "🔑", notes = "团队工具的访问凭据", updated_at = "2026-12-05T11:00:00Z", entries = listOf(
        CredentialEntry("demo-key", "API_KEY", true, "TOOLS_API_KEY", "2026-12-05T11:00:00Z"),
        CredentialEntry("demo-password", "PASSWORD", false, updated_at = "2026-12-05T10:00:00Z"),
    )),
    CredentialApp("demo-library", "资料库", "library", updated_at = "2026-12-04T09:00:00Z"),
)
