package io.happyclaw.android

import androidx.compose.ui.graphics.toArgb
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.domain.AppearancePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class StartupThemeTest {
    private val main = listOf(File("src/main"), File("app/src/main"))
        .first { it.resolve("AndroidManifest.xml").isFile }

    private fun element(path: String, tag: String, nameAttribute: String, name: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(main.resolve(path))
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .single { it.getAttribute(nameAttribute) == name }
    }

    @Test
    fun mainActivityUsesTheStartupTheme() {
        val activity = element("AndroidManifest.xml", "activity", "android:name", ".MainActivity")
        val application = activity.parentNode as Element
        val theme = activity.getAttribute("android:theme").ifEmpty { application.getAttribute("android:theme") }
        assertEquals("@style/Theme.HappyClaw", theme)
    }

    @Test
    fun dayStartupMatchesDefaultLightCanvasWithoutPureWhite() {
        val background = checkTheme("values", "android:style/Theme.Material.Light.NoActionBar", dark = false)
        assertNotEquals("#FFFFFFFF", background)
    }

    @Test
    fun nightStartupMatchesDefaultDarkCanvasWithoutFallingBackToDay() {
        val background = checkTheme("values-night", "android:style/Theme.Material.NoActionBar", dark = true)
        assertNotEquals(canvasHex(dark = false), background)
    }

    private fun checkTheme(directory: String, parent: String, dark: Boolean): String {
        val style = element("res/$directory/styles.xml", "style", "name", "Theme.HappyClaw")
        assertEquals(parent, style.getAttribute("parent"))
        val items = style.getElementsByTagName("item")
        val byName = (0 until items.length).map { items.item(it) as Element }
            .associateBy { it.getAttribute("name") }
        val tools = "http://schemas.android.com/tools"
        assertEquals("31", byName.getValue("android:windowSplashScreenBackground").getAttributeNS(tools, "targetApi"))
        assertEquals("", byName.getValue("android:windowBackground").getAttributeNS(tools, "targetApi"))
        val values = byName.mapValues { (_, item) -> item.textContent.trim() }
        assertEquals("sans", values["android:fontFamily"])
        assertEquals((!dark).toString(), values["android:windowLightStatusBar"])
        // Android 12+ can read the starting window background by resource ID. Inline colors have none.
        val colorName = "startup_window_background"
        assertEquals("@color/$colorName", values["android:windowBackground"])
        assertEquals("@color/$colorName", values["android:windowSplashScreenBackground"])
        val background = element("res/$directory/colors.xml", "color", "name", colorName)
            .textContent.trim().uppercase()
        assertEquals(canvasHex(dark), background)
        return background
    }

    private fun canvasHex(dark: Boolean): String {
        val scheme = AppearancePreferences().resolvedScheme(dark)
        return "#%08X".format(HappyClawColorTokens.resolve(scheme, dark).canvas.toArgb())
    }
}
