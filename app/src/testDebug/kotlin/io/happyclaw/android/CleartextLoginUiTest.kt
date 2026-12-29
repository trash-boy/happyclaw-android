package io.happyclaw.android

import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.domain.AppearancePreferences
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CleartextLoginUiTest {
    @get:Rule val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(
            screenWidth = 393, screenHeight = 873,
            orientation = ScreenOrientation.PORTRAIT,
            density = Density.MEDIUM, xdpi = 160, ydpi = 160, softButtons = false, locale = "zh",
        ),
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    private class Screen(view: ComposeView) {
        private val root = (view.getChildAt(0) as ViewRootForTest).semanticsOwner.rootSemanticsNode
        val nodes = descendants(root)
        private fun descendants(node: SemanticsNode): List<SemanticsNode> =
            listOf(node) + node.children.flatMap(::descendants)

        fun fields(): List<SemanticsNode> =
            nodes.filter { it.config.contains(SemanticsProperties.EditableText) }.sortedBy { it.positionInRoot.y }

        fun setText(field: SemanticsNode, value: String) {
            assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
        }

        fun button(label: String): SemanticsNode {
            val textNode = nodes.single { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
            }
            return generateSequence(textNode) { it.parent }.first { it.config.contains(SemanticsActions.OnClick) }
        }

        fun click(node: SemanticsNode) {
            assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
        }

        fun texts(): List<String> =
            nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { s -> s.text } }
    }

    @Test fun cancellingCleartextLoginPreservesCredentialsAndNormalizesServer() {
        val state = mutableStateOf(AppState())
        val submissions = mutableListOf<Triple<String, String, String>>()
        render(
            content = {
                val current = state.value
                AppSessionHost(
                    connected = current.connection == ConnectionState.connected,
                    identity = current.identity,
                    connectedContent = { Text("connected") },
                    disconnectedContent = {
                        LoginContent(
                            state = current,
                            scan = {},
                            openAppearance = {},
                            signIn = { server, user, pass ->
                                submissions += Triple(server, user, pass)
                                // Simulate AppStore.retire() incrementing identity and approvedServer() normalizing URL.
                                state.value = current.copy(
                                    identity = current.identity + 1,
                                    serverURL = "http://192.168.1.10:3000",
                                    connection = ConnectionState.signedOut,
                                )
                            },
                            verify = {},
                            cancelTwoFactor = {},
                            enterDemo = {},
                        )
                    },
                )
            },
            steps = arrayOf(
                {
                    val fields = fields()
                    assertEquals(3, fields.size)
                    setText(fields[0], "192.168.1.10:3000")
                    setText(fields[1], "alice")
                    setText(fields[2], "secret123")
                },
                {
                    val login = button("连接并登录")
                    assertFalse(login.config.contains(SemanticsProperties.Disabled))
                    click(login)
                },
                {
                    assertEquals(listOf(Triple("192.168.1.10:3000", "alice", "secret123")), submissions)
                    val fields = fields()
                    assertEquals("http://192.168.1.10:3000", fields[0].config[SemanticsProperties.EditableText].text)
                    assertEquals("alice", fields[1].config[SemanticsProperties.EditableText].text)
                    val login = button("连接并登录")
                    assertFalse("Submit must stay enabled after declining cleartext prompt", login.config.contains(SemanticsProperties.Disabled))
                    click(login)
                },
                {
                    assertEquals(2, submissions.size)
                    assertEquals(Triple("http://192.168.1.10:3000", "alice", "secret123"), submissions[1])
                },
            ),
        )
    }

    @Test fun signingInAndOutClearsLoginFormAndAccountSwitchRecreatesShell() {
        val state = mutableStateOf(AppState(serverURL = "https://a.example"))
        var shellGenerations = 0
        render(
            content = {
                val current = state.value
                AppSessionHost(
                    connected = current.connection == ConnectionState.connected,
                    identity = current.identity,
                    connectedContent = {
                        val generation = remember { ++shellGenerations }
                        Text("shell:$generation:${current.identity}")
                    },
                    disconnectedContent = {
                        LoginContent(current, {}, {}, { _, _, _ -> }, {}, {}, {})
                    },
                )
            },
            steps = arrayOf(
                {
                    val fields = fields()
                    setText(fields[1], "alice")
                    setText(fields[2], "secret123")
                },
                {
                    assertFalse(button("连接并登录").config.contains(SemanticsProperties.Disabled))
                    state.value = state.value.copy(identity = 1, connection = ConnectionState.connected)
                },
                {
                    assertTrue("shell:1:1" in texts())
                    // Account switch keeps connected=true while incrementing identity.
                    state.value = state.value.copy(identity = 2, connection = ConnectionState.connected)
                },
                {
                    assertTrue("shell:2:2" in texts())
                    state.value = state.value.copy(identity = 3, connection = ConnectionState.signedOut)
                },
                {
                    val fields = fields()
                    assertEquals("https://a.example", fields[0].config[SemanticsProperties.EditableText].text)
                    assertEquals("", fields[1].config[SemanticsProperties.EditableText].text)
                    assertTrue(button("连接并登录").config.contains(SemanticsProperties.Disabled))
                },
            ),
        )
    }

    private fun render(content: @Composable () -> Unit, vararg steps: Screen.() -> Unit) {
        val view = ComposeView(paparazzi.context).apply {
            setContent {
                HappyClawTheme(AppearancePreferences()) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        content()
                    }
                }
            }
        }
        var completed = 0
        val root = object : FrameLayout(paparazzi.context) {
            var frame = 0
            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                if (++frame % 5 == 0 && completed < steps.size) {
                    steps[completed].invoke(Screen(view))
                    Snapshot.sendApplyNotifications()
                    completed++
                }
                invalidate()
            }
        }
        root.addView(view)
        paparazzi.gif(root, end = steps.size * 500L, fps = 10)
        assertEquals("All interaction steps must run", steps.size, completed)
    }
}
