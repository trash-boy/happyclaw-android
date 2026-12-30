package io.happyclaw.android

import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.MultiWindowModeChangedInfo
import androidx.core.util.Consumer
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.HappyClawColorTokens
import io.happyclaw.domain.HappyClawColorScheme
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val REST_ROUTE = "carRest"
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private class AndroidRestWindow(private val window: Window) : RestWindow {
    private val bars = WindowCompat.getInsetsController(window, window.decorView)
    private var behavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
    private var visibleBars = 0
    private var lastShownBars = 0
    override var brightness: Float
        get() = window.attributes.screenBrightness
        set(value) { window.attributes = window.attributes.apply { screenBrightness = value } }
    override var keepAwake: Boolean
        get() = window.attributes.flags and FLAG_KEEP_SCREEN_ON != 0
        set(value) { if (value) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON) }

    // Both the normalized setting and the framework integer overlay are optional on OEM builds.
    private inline fun <T> readSetting(read: () -> T): T? = try {
        read()
    } catch (error: RuntimeException) {
        error.rethrowIfCancellation()
        null
    }

    @Suppress("DiscouragedApi")
    private val maximum by lazy {
        val resources = window.context.resources
        readSetting {
            val id = resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            if (id == 0) null else resources.getInteger(id)
        }
    }

    override fun systemBrightness(): Float? {
        val resolver = window.context.contentResolver
        val normalized = readSetting { Settings.System.getFloat(resolver, "screen_brightness_float", Float.NaN) }
        val raw = readSetting { Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1) }
        return normalizedRestBrightness(normalized ?: Float.NaN, raw ?: -1, maximum)
    }

    override fun enterFullscreen() {
        behavior = bars.systemBarsBehavior.takeIf { it != 0 } ?: WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
        var detected = 0
        for (type in listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars())) {
            if (insets?.isVisible(type) != false) detected = detected or type
        }
        // Preserve bars requested by a synchronous leaveFullscreen() before async insets update.
        visibleBars = detected.takeIf { it != 0 } ?: lastShownBars
        lastShownBars = 0
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
    }

    override fun leaveFullscreen() {
        bars.systemBarsBehavior = behavior
        lastShownBars = visibleBars
        if (visibleBars != 0) bars.show(visibleBars)
    }
}

/**
 * Decouples the 1 Hz visual countdown from Android accessibility events so that
 * steady-state ticks never starve UIAutomator's 1000 ms waitForIdle() window while
 * preserving immediate updates for entry, presets, extensions, pause/resume, and completion.
 */
internal class RestStatusSemantics(
    private val minIntervalSeconds: Long = 3L,
) {
    private var lastPhase: RestPhase? = null
    private var lastEnteredAt: Long = Long.MIN_VALUE
    private var lastDeadline: Long = Long.MIN_VALUE
    private var lastSeconds: Long = Long.MIN_VALUE
    private var published: String = ""

    fun resolve(timer: RestTimer, seconds: Long, status: String): String {
        val changed = lastPhase != timer.phase ||
            lastEnteredAt != timer.enteredAt ||
            lastDeadline != timer.deadline
        val stepped = lastSeconds - seconds >= minIntervalSeconds || seconds > lastSeconds
        if (changed || timer.phase != RestPhase.Running || stepped) {
            lastPhase = timer.phase
            lastEnteredAt = timer.enteredAt
            lastDeadline = timer.deadline
            lastSeconds = seconds
            published = status
        }
        return published
    }
}

@Composable
internal fun CarRestScreen(activity: ComponentActivity, state: StateFlow<AppState>, identity: Long, exit: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val session = remember(activity, identity) {
        fun isCurrent() = state.value.let { it.identity == identity && it.connection == ConnectionState.connected }
        CarRestSession(scope, RestWindowLease(AndroidRestWindow(activity.window)), SystemClock::elapsedRealtime,
            System::currentTimeMillis, summarize = { start, end ->
                val snapshot = state.value
                check(snapshot.identity == identity && snapshot.connection == ConnectionState.connected)
                val items = withContext(Dispatchers.Default) { snapshot.restBriefing(start, end) }
                check(isCurrent())
                items
            }) { summary ->
            val focus = AndroidBriefingAudioFocus(context.getSystemService(AudioManager::class.java),
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            playRestWake(focus, { AndroidReplySpeechEngine(context, volume = 0.55f) },
                isCurrent = ::isCurrent) { context.restWakeLines(summary) }
        }
    }
    RestSessionEffects(session, activity)
    val close = { session.cancel(); exit() }
    BackHandler(onBack = close)
    val rest by session.state.collectAsState()
    val alpha by session.contentAlpha.collectAsState()
    CarRestContent(clockFormat.format(Instant.ofEpochMilli(rest.time).atZone(ZoneId.systemDefault())),
        rest.timer, rest.dim, rest.waking, rest.error, session::preset, session::extend,
        session::toggle, session::toggleBrightness, session::mute, close, rest.summary, rest.loadingSummary,
        session::replay, rest.shift, alpha)
}

@Composable
internal fun RestSessionEffects(session: CarRestSession, activity: ComponentActivity? = null) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val configuration = LocalConfiguration.current
    // Register and sample both signals before an already STARTED lifecycle may acquire the lease.
    DisposableEffect(session, activity, configuration) {
        val decor = activity?.window?.decorView
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            session.updateWindow(focused, activity?.isInMultiWindowMode == true)
        }
        val mode = Consumer<MultiWindowModeChangedInfo> {
            session.updateWindow(decor?.hasWindowFocus() == true, it.isInMultiWindowMode)
        }
        decor?.viewTreeObserver?.addOnWindowFocusChangeListener(focus)
        activity?.addOnMultiWindowModeChangedListener(mode)
        if (activity != null) session.updateWindow(activity.hasWindowFocus(), activity.isInMultiWindowMode)
        session.reacquireWindow()
        onDispose {
            decor?.viewTreeObserver?.removeOnWindowFocusChangeListener(focus)
            activity?.removeOnMultiWindowModeChangedListener(mode)
            session.releaseWindow()
        }
    }
    DisposableEffect(lifecycle, session) {
        lifecycle.addObserver(session)
        onDispose {
            lifecycle.removeObserver(session)
            session.detach()
        }
    }
}

@Composable
private fun RestSummaryCard(
    summary: RestSummary?, loading: Boolean, viewportHeight: Dp, label: TextStyle, colors: HappyClawColorTokens,
) {
    // Fit four highlights plus the overflow note at normal scale. With large type,
    // scroll inside the card and leave room for the wake controls below it.
    val gap = 6.dp
    val padding = 10.dp
    val largeText = LocalDensity.current.fontScale > 1.3f
    val maxHeight = viewportHeight * if (largeText) 0.24f else 0.30f
    Surface(Modifier.fillMaxWidth().heightIn(max = maxHeight.coerceAtLeast(96.dp)).testTag("rest.summary"),
        shape = MaterialTheme.shapes.large, color = colors.surface, contentColor = colors.textPrimary) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = padding).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(gap)) {
            when {
                loading -> Text(stringResource(R.string.rest_summary_loading), style = label)
                summary == null -> Text(stringResource(R.string.rest_summary_failed), style = label, color = colors.warning)
                summary.total == 0 -> Text(stringResource(R.string.rest_empty), style = label)
                else -> {
                    summary.highlights.forEachIndexed { index, item ->
                        Text(item.speech, Modifier.testTag("rest.summary.$index"), style = label)
                    }
                    if (summary.more > 0) Text(stringResource(R.string.rest_more, summary.more),
                        style = MaterialTheme.typography.bodyLarge, color = colors.textSecondary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CarRestContent(
    clock: String, timer: RestTimer, dim: Boolean, waking: Boolean, error: Int?,
    preset: (Int) -> Unit, extend: () -> Unit, toggle: () -> Unit, brightness: () -> Unit,
    mute: () -> Unit, exit: () -> Unit,
    summary: RestSummary? = null, loadingSummary: Boolean = false, replay: () -> Unit = {},
    shift: RestShift = RestShift.Center, contentAlpha: Float = 1f,
) {
    val colors = remember { HappyClawColorTokens.resolve(HappyClawColorScheme.orange, true) }
    val finished = timer.phase == RestPhase.Finished
    val seconds = (timer.remaining + 999) / 1000
    val countdown = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    val status = when (timer.phase) {
        RestPhase.Paused -> stringResource(R.string.rest_paused, countdown)
        RestPhase.Finished -> stringResource(R.string.rest_finished)
        else -> stringResource(R.string.rest_remaining, countdown)
    }
    val statusSemantics = remember(LocalConfiguration.current) { RestStatusSemantics() }
    val accessibleStatus = statusSemantics.resolve(timer, seconds, status)
    Surface(Modifier.fillMaxSize().testTag("rest.screen").pointerInput(waking, mute) {
        if (waking) awaitEachGesture {
            // A sleepy tap on a preset should only silence this wake-up.
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).consume()
            mute()
        }
    }, color = Color.Black, contentColor = colors.textSecondary) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(appSystemInsets).padding(16.dp),
            contentAlignment = Alignment.Center) {
            val density = LocalDensity.current
            val wide = maxWidth >= 720.dp
            val clockHeight = maxHeight * if (finished) 0.14f else 0.27f
            val clockSize = with(density) { minOf(maxWidth * 0.28f, clockHeight).coerceAtLeast(12.dp).toSp() }
            val statusSize = with(density) { minOf(maxWidth / 8, MaterialTheme.typography.displayMedium.fontSize.toDp()).coerceAtLeast(12.dp).toSp() }
            val label = if (wide) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium
            // Four rows with wrapped labels need the extra space when split-screen bars are visible.
            val compact = finished || (!wide && maxHeight < 640.dp)
            val gap = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)
            Column(Modifier.widthIn(max = 1040.dp).fillMaxWidth().offset(shift.x.dp, shift.y.dp)
                .alpha(contentAlpha).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = gap) {
                Text(clock, Modifier.testTag("rest.clock"), color = colors.textMuted,
                    style = MaterialTheme.typography.displayLarge.copy(fontSize = clockSize, lineHeight = clockSize * 1.15f,
                        fontWeight = FontWeight.Light, fontFamily = FontFamily.Monospace))
                Box(
                    Modifier.fillMaxWidth().testTag("rest.status").clearAndSetSemantics {
                        text = AnnotatedString(accessibleStatus)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(status, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.displayMedium.copy(fontSize = statusSize, lineHeight = statusSize * 1.25f))
                }
                if (finished) {
                    RestSummaryCard(summary, loadingSummary, this@BoxWithConstraints.maxHeight, label, colors)
                    Button(replay, Modifier.fillMaxWidth().heightIn(min = if (wide) 72.dp else 60.dp).testTag("rest.replay"),
                        enabled = !waking && summary != null && !loadingSummary,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.border, contentColor = colors.textPrimary,
                            disabledContainerColor = colors.surface, disabledContentColor = colors.textMuted)) {
                        Text(stringResource(R.string.rest_replay), style = label, textAlign = TextAlign.Center)
                    }
                }
                if (waking) TextButton(mute, Modifier.heightIn(min = 56.dp).testTag("rest.mute")) {
                    Text(stringResource(R.string.rest_mute), style = label, color = colors.textSecondary)
                }
                error?.let { Text(stringResource(it), color = colors.warning, style = label, textAlign = TextAlign.Center) }
                if (!compact) Spacer(Modifier.height(4.dp))
                @Composable fun RowScope.pill(id: String, text: Int, click: () -> Unit) {
                    // Accessibility and keyboard clicks bypass the pointer handler above.
                    Button(if (waking) mute else click,
                        Modifier.weight(1f).heightIn(min = if (wide) 72.dp else 60.dp).testTag("rest.$id"),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (id == "exit") colors.border else colors.surface,
                            contentColor = if (id == "exit") colors.textPrimary else colors.textSecondary,
                        )) { Text(stringResource(text), style = label, textAlign = TextAlign.Center) }
                }
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wide) 4 else 2,
                    horizontalArrangement = gap, verticalArrangement = gap) {
                    pill("charge", R.string.rest_charge) { preset(10) }
                    pill("nap", R.string.rest_nap) { preset(20) }
                    pill("lunch", R.string.rest_lunch) { preset(30) }
                    if (!finished) {
                        pill("extend", R.string.rest_extend, extend)
                        pill("pause", if (timer.phase == RestPhase.Paused) R.string.rest_resume else R.string.briefing_pause, toggle)
                        pill("brightness", if (dim) R.string.rest_restore else R.string.rest_dim, brightness)
                    }
                    pill("exit", R.string.rest_exit, exit)
                }
            }
        }
    }
}
