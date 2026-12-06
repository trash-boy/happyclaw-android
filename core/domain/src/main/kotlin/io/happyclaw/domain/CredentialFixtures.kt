package io.happyclaw.domain

import io.happyclaw.kit.*

val HappyClawFixtures.credentialApps get() = listOf(
    CredentialApp("demo-vault", "研发工具", "developer-tools", icon = "🔑", notes = "团队工具的访问凭据", updated_at = "2026-12-05T11:00:00Z", login_helper = CredentialLoginHelper(),
        expires_at = "2026-12-01T00:00:00Z", expired = true, expiring_soon = true,
        sources = listOf(CredentialSource("demo-source", "demo-vault", "credentials/linked-sources/platform-account/session-credentials.json", "json", last_synced_at = "2026-12-05T11:00:00Z", last_error = "SOURCE_PARSE_ERROR")), entries = listOf(
        CredentialEntry("demo-key", "API_KEY", true, "TOOLS_API_KEY", "2026-12-05T11:00:00Z", source_id = "demo-source", source_key = "API_KEY", expires_at = "2026-12-10T00:00:00Z", expiring_soon = true, expiry_alert = "auto", expiry_alert_effective = "auto"),
        CredentialEntry("demo-password", "PASSWORD", false, updated_at = "2026-12-05T10:00:00Z", source_id = "demo-source", source_missing = true, expires_at = "2026-12-01T00:00:00Z", expired = true, expiring_soon = true, expiry_alert = "auto", expiry_alert_effective = "auto"),
    )),
    CredentialApp("demo-library", "资料库", "library", updated_at = "2026-12-04T09:00:00Z"),
)

val HappyClawFixtures.loginQrEvents get() = listOf(
    CredentialLoginEvent("status", 1, message = "正在连接登录助手"),
    CredentialLoginEvent("status", 2, message = "等待扫码确认"),
    CredentialLoginEvent("qr", 3, data = "HAPPYCLAW_DEMO_LOGIN"),
)
val HappyClawFixtures.loginSmsEvents get() = listOf(
    CredentialLoginEvent("status", 1, message = "验证码已发送"),
    CredentialLoginEvent("prompt", 2, id = "sms_code", kind = "code", label = "请输入短信验证码"),
)
