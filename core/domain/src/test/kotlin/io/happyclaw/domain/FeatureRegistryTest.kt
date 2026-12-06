package io.happyclaw.domain

import io.happyclaw.kit.HappyClawJson
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class FeatureRegistryTest {
    @Test
    fun allWorkflowTabsRegistered() {
        AppTab.entries
            .filter { it != AppTab.platform }
            .forEach { assertNotNull(FeatureRegistry.descriptor(it)) }
    }

    @Test
    fun allDestinationsUnique() {
        PlatformDestination.entries.forEach { d ->
            assertEquals(1, FeatureRegistry.allFeatures.count { it.platformDestination == d })
        }
        assertEquals(
            FeatureRegistry.allFeatures.size,
            FeatureRegistry.allFeatures.map { it.id }.toSet().size,
        )
    }

    @Test
    fun appearanceMatchesWebDefault() {
        val p = AppearancePreferences()
        assertEquals(HappyClawColorScheme.orange, p.colorScheme)
        assertEquals(HappyClawAppearanceMode.system, p.appearanceMode)
        assertFalse(p.useAnthropicSerif)
    }

    @Test
    fun fixturesCoverEveryDomain() {
        val domains =
            listOf(
                HappyClawFixtures.workspaces,
                HappyClawFixtures.sessions,
                HappyClawFixtures.initialMessages,
                HappyClawFixtures.agentProfiles,
                HappyClawFixtures.automations,
                HappyClawFixtures.workItems,
                HappyClawFixtures.memories,
                HappyClawFixtures.skills,
                HappyClawFixtures.mcpServers,
                HappyClawFixtures.plugins,
                HappyClawFixtures.channels,
                HappyClawFixtures.files,
                HappyClawFixtures.modelOptions,
            )
        domains.forEach { assertTrue(it.isNotEmpty()) }
        assertEquals(3, HappyClawFixtures.workspaces.size)
        assertEquals(2, HappyClawFixtures.initialMessages.count { it.sourceKind == "automation_prompt" })
        assertEquals(2, conversationRows(HappyClawFixtures.initialMessages).count { it.automation && it.replies.isNotEmpty() })
        assertEquals("Claude Opus 4.6", HappyClawFixtures.demoModelSelectionState.triggerLabel)
    }

    @Test
    fun separateThemesAndBackwardsCompatibility() {
        val p =
            AppearancePreferences(
                separateLightDarkThemes = true,
                lightColorScheme = HappyClawColorScheme.paper,
                darkColorScheme = HappyClawColorScheme.midnight,
                wrapsCodeLines = true,
                codeFontSize = 15.0,
                brandAccentPreset = HCBrandAccentPreset.cobalt,
            )
        assertEquals(HappyClawColorScheme.paper, p.resolvedScheme(false))
        assertEquals(HappyClawColorScheme.midnight, p.resolvedScheme(true))
        p.separateLightDarkThemes = false
        assertEquals(HappyClawColorScheme.orange, p.resolvedScheme(true))
        val legacy =
            HappyClawJson.decodeFromString<AppearancePreferences>(
                """{"colorScheme":"teal","appearanceMode":"dark","useAnthropicSerif":true}"""
            )
        assertEquals(HappyClawColorScheme.teal, legacy.lightColorScheme)
        assertEquals(HappyClawColorScheme.teal, legacy.darkColorScheme)
        assertEquals(HCFontFamily.serif, legacy.fontFamily)
        assertEquals(13.0, legacy.codeFontSize, 0.0)
        assertEquals(HCBrandAccentPreset.themeDefault, legacy.brandAccentPreset)
        assertEquals(
            p,
            HappyClawJson.decodeFromString<AppearancePreferences>(HappyClawJson.encodeToString(p)),
        )
    }

    @Test
    fun codeFontSizeClampsOnConstructionAndDecoding() {
        assertEquals(10.0, AppearancePreferences(codeFontSize = 1.0).codeFontSize, 0.0)
        assertEquals(
            24.0,
            HappyClawJson.decodeFromString<AppearancePreferences>("""{"codeFontSize":99}""")
                .codeFontSize,
            0.0,
        )
    }

    @Test
    fun userBubbleFoldPolicy() {
        assertFalse(HCUserBubbleFoldPolicy.shouldFold("帮我看看这个报错"))
        assertTrue(HCUserBubbleFoldPolicy.shouldFold("a".repeat(321)))
        assertTrue(HCUserBubbleFoldPolicy.shouldFold((1..9).joinToString("\n") { "line $it" }))
        assertFalse(HCUserBubbleFoldPolicy.shouldFold((1..6).joinToString("\n") { "line $it" }))
        assertFalse(HCUserBubbleFoldPolicy.shouldFold("\n   "))
    }

    @Test
    fun themesAndAccentsComplete() {
        assertEquals(7, HappyClawColorScheme.entries.size)
        assertEquals(6, HCBrandAccentPreset.entries.size)
        assertEquals("#3B82F6", HCBrandAccentPreset.cobalt.hex)
        assertNull(HCBrandAccentPreset.themeDefault.hex)
    }
}
