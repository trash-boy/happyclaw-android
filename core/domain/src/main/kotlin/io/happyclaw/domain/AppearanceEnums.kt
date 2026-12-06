package io.happyclaw.domain

import kotlinx.serialization.*

@Serializable
enum class HappyClawColorScheme {
    @SerialName("orange") orange,
    @SerialName("teal") teal,
    @SerialName("neutral") neutral,
    @SerialName("paper") paper,
    @SerialName("midnight") midnight,
    @SerialName("ocean") ocean,
    @SerialName("iris") iris;

    val rawValue
        get() =
            when (this) {
                orange -> "orange"
                teal -> "teal"
                neutral -> "neutral"
                paper -> "paper"
                midnight -> "midnight"
                ocean -> "ocean"
                iris -> "iris"
            }

    val id
        get() = rawValue

    val displayName: String
        get() =
            when (this) {
                orange -> "Claude 暖陶土"
                teal -> "HappyClaw 翡翠青"
                neutral -> "极简石墨"
                paper -> "温润羊皮纸"
                midnight -> "午夜星蓝"
                ocean -> "深海青蓝"
                iris -> "暮光鸢尾"
            }

    val subtitle: String
        get() =
            when (this) {
                orange -> "官方默认 · 温润纸感与陶土暖橙"
                teal -> "经典清透 · 冰川灰底与翡翠青"
                neutral -> "专注无彩 · 纯粹黑白与中性灰"
                paper -> "护眼阅读 · 温暖米白与琥珀棕"
                midnight -> "极夜沉浸 · 深邃星蓝与亮靛"
                ocean -> "冷静专注 · 碧海青底与晴空蓝"
                iris -> "柔和灵感 · 淡紫纸面与鸢尾紫"
            }

    val recommendedFontFamily
        get() =
            when (this) {
                orange,
                paper -> HCFontFamily.serif
                iris -> HCFontFamily.rounded
                else -> HCFontFamily.system
            }

    val cardCornerRadius
        get() =
            when (this) {
                neutral -> 10.0
                orange,
                paper -> 14.0
                iris -> 18.0
                else -> 15.0
            }

    val bubbleCornerRadius
        get() =
            when (this) {
                neutral -> 13.0
                iris -> 20.0
                else -> 18.0
            }

    val borderOpacity
        get() =
            when (this) {
                neutral -> 1.0
                orange,
                paper -> 0.85
                teal,
                ocean -> 0.78
                else -> 0.72
            }
}

@Serializable
enum class HCBrandAccentPreset {
    @SerialName("themeDefault") themeDefault,
    @SerialName("amber") amber,
    @SerialName("cobalt") cobalt,
    @SerialName("violet") violet,
    @SerialName("coral") coral,
    @SerialName("emerald") emerald;

    val rawValue
        get() =
            when (this) {
                themeDefault -> "themeDefault"
                amber -> "amber"
                cobalt -> "cobalt"
                violet -> "violet"
                coral -> "coral"
                emerald -> "emerald"
            }

    val id
        get() = rawValue

    val displayName: String
        get() =
            when (this) {
                themeDefault -> "跟随主题"
                amber -> "暖琥珀"
                cobalt -> "星海蓝"
                violet -> "鸢尾紫"
                coral -> "珊瑚红"
                emerald -> "翡翠绿"
            }

    val hex: String?
        get() =
            when (this) {
                themeDefault -> null
                amber -> "#F59E0B"
                cobalt -> "#3B82F6"
                violet -> "#A855F7"
                coral -> "#EF4444"
                emerald -> "#10B981"
            }
}

@Serializable
enum class HCTextSizeScale {
    @SerialName("compact") compact,
    @SerialName("standard") standard,
    @SerialName("comfortable") comfortable,
    @SerialName("large") large,
    @SerialName("extraLarge") extraLarge;

    val rawValue
        get() =
            when (this) {
                compact -> "compact"
                standard -> "standard"
                comfortable -> "comfortable"
                large -> "large"
                extraLarge -> "extraLarge"
            }

    val id
        get() = rawValue

    val displayName: String
        get() =
            when (this) {
                compact -> "紧凑"
                standard -> "标准"
                comfortable -> "舒适"
                large -> "大字"
                extraLarge -> "特大"
            }

    val multiplier: Double
        get() =
            when (this) {
                compact -> 0.90
                standard -> 1.00
                comfortable -> 1.08
                large -> 1.18
                extraLarge -> 1.28
            }
}

@Serializable
enum class HappyClawAppearanceMode {
    @SerialName("system") system,
    @SerialName("light") light,
    @SerialName("dark") dark;

    val rawValue
        get() =
            when (this) {
                system -> "system"
                light -> "light"
                dark -> "dark"
            }

    val id
        get() = rawValue

    val displayName: String
        get() =
            when (this) {
                system -> "跟随系统"
                light -> "浅色"
                dark -> "深色"
            }
}

@Serializable
enum class HCFontFamily {
    @SerialName("system") system,
    @SerialName("rounded") rounded,
    @SerialName("serif") serif,
    @SerialName("mono") mono;

    val rawValue
        get() =
            when (this) {
                system -> "system"
                rounded -> "rounded"
                serif -> "serif"
                mono -> "mono"
            }

    val id
        get() = rawValue

    val displayName: String
        get() =
            when (this) {
                system -> "San Francisco（系统）"
                rounded -> "SF Rounded（圆润）"
                serif -> "Claude 衬线阅读"
                mono -> "SF Mono（等宽）"
            }
}

@Serializable
enum class AppTab {
    @SerialName("chat") chat,
    @SerialName("workspaces") workspaces,
    @SerialName("agents") agents,
    @SerialName("automations") automations,
    @SerialName("platform") platform;

    val rawValue
        get() =
            when (this) {
                chat -> "chat"
                workspaces -> "workspaces"
                agents -> "agents"
                automations -> "automations"
                platform -> "platform"
            }

    val id
        get() = rawValue

    val title: String
        get() =
            when (this) {
                chat -> "对话"
                workspaces -> "工作区"
                agents -> "智能体"
                automations -> "自动化"
                platform -> "平台"
            }

    val systemImage: String
        get() =
            when (this) {
                chat -> "bubble.left.and.text.bubble.right"
                workspaces -> "square.stack.3d.up"
                agents -> "sparkles"
                automations -> "bolt.badge.clock"
                platform -> "square.grid.2x2"
            }
}

@Serializable
enum class PlatformDestination {
    @SerialName("memory") memory,
    @SerialName("workItems") workItems,
    @SerialName("skills") skills,
    @SerialName("mcpServers") mcpServers,
    @SerialName("plugins") plugins,
    @SerialName("credentials") credentials,
    @SerialName("channels") channels,
    @SerialName("usage") usage,
    @SerialName("monitor") monitor,
    @SerialName("appearance") appearance,
    @SerialName("voiceInput") voiceInput,
    @SerialName("settings") settings,
    @SerialName("webParityRegistry") webParityRegistry;

    val rawValue
        get() =
            when (this) {
                memory -> "memory"
                workItems -> "workItems"
                skills -> "skills"
                mcpServers -> "mcpServers"
                plugins -> "plugins"
                credentials -> "credentials"
                channels -> "channels"
                usage -> "usage"
                monitor -> "monitor"
                appearance -> "appearance"
                voiceInput -> "voiceInput"
                settings -> "settings"
                webParityRegistry -> "webParityRegistry"
            }

    val id
        get() = rawValue
}

@Serializable
enum class FeatureCategory {
    @SerialName("核心工作流") coreWorkflow,
    @SerialName("记忆与工作项") knowledgeAndTasks,
    @SerialName("扩展能力中心") capabilities,
    @SerialName("用量与运维监控") observability,
    @SerialName("外观与系统设置") personalization;

    val rawValue
        get() =
            when (this) {
                coreWorkflow -> "核心工作流"
                knowledgeAndTasks -> "记忆与工作项"
                capabilities -> "扩展能力中心"
                observability -> "用量与运维监控"
                personalization -> "外观与系统设置"
            }

    val id
        get() = rawValue
}
