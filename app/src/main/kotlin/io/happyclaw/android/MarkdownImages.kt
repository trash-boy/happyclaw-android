package io.happyclaw.android

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest

internal data class LoadedMarkdownImage(val bitmap: ImageBitmap, val bytes: ByteArray)
internal sealed interface MarkdownImageState {
    data object Loading : MarkdownImageState
    data object Failed : MarkdownImageState
    data class Loaded(val image: LoadedMarkdownImage) : MarkdownImageState
}
internal interface MarkdownImageLoader {
    fun cached(asset: MarkdownAsset): LoadedMarkdownImage? = null
    suspend fun load(asset: MarkdownAsset, retry: Boolean): LoadedMarkdownImage
    suspend fun bytes(asset: MarkdownAsset): ByteArray
}

/** Bounded private caches partitioned by server + session, never by a bare relative filename. */
internal class CachedMarkdownImageLoader internal constructor(
    cacheRoot: File?,
    namespace: String,
    private val onJoinInFlight: () -> Unit = {},
    private val fetch: suspend (MarkdownAsset) -> ByteArray,
) : MarkdownImageLoader {
    constructor(context: Context, namespace: String, fetch: suspend (MarkdownAsset) -> ByteArray) :
        this(context.cacheDir, namespace, fetch = fetch)

    private val directory = File(cacheRoot, "markdown-images/$namespace")
    private val mutex = Mutex()
    private val inFlight = mutableMapOf<MarkdownAsset, CompletableDeferred<Result<ByteArray>>>()
    private val memory by lazy {
        object : LruCache<MarkdownAsset, LoadedMarkdownImage>(24 * 1024 * 1024) {
            override fun sizeOf(key: MarkdownAsset, value: LoadedMarkdownImage) = value.bitmap.width * value.bitmap.height * 4 + value.bytes.size
        }
    }
    override fun cached(asset: MarkdownAsset) = memory.get(asset)
    private fun file(asset: MarkdownAsset) = File(directory, MessageDigest.getInstance("SHA-256")
        .digest(asset.toString().toByteArray()).joinToString("") { "%02x".format(it) })
    private fun readCachedLocked(asset: MarkdownAsset): ByteArray? {
        val file = file(asset)
        return if (file.exists() && System.currentTimeMillis() - file.lastModified() < 15 * 60 * 1000 && file.length() <= MarkdownAsset.MAX_BYTES) file.readBytes() else null
    }
    private fun writeCachedLocked(asset: MarkdownAsset, raw: ByteArray) {
        val file = file(asset)
        directory.mkdirs()
        val temporary = File.createTempFile("image", ".tmp", directory)
        try { temporary.writeBytes(raw); check(temporary.renameTo(file)) } finally { temporary.delete() }
        // The budget covers all accounts, including retired session partitions.
        val all = directory.parentFile?.walkTopDown()?.filter { it.isFile }?.toList().orEmpty().sortedBy { it.lastModified() }
        var total = all.sumOf { it.length() }
        all.forEach { if (total > 64L * 1024 * 1024) { total -= it.length(); it.delete() } }
    }
    override suspend fun bytes(asset: MarkdownAsset): ByteArray = withContext(Dispatchers.IO) {
        var resolved: ByteArray? = null
        while (resolved == null) {
            var created: CompletableDeferred<Result<ByteArray>>? = null
            var existing: CompletableDeferred<Result<ByteArray>>? = null
            val cached = mutex.withLock {
                readCachedLocked(asset)?.let { return@withLock it }
                existing = inFlight[asset]
                if (existing == null) {
                    created = CompletableDeferred<Result<ByteArray>>().also { inFlight[asset] = it }
                }
                null
            }
            val active = created
            resolved = when {
                cached != null -> cached
                active != null -> try {
                    val raw = fetch(asset)
                    require(raw.size <= MarkdownAsset.MAX_BYTES)
                    mutex.withLock {
                        writeCachedLocked(asset, raw)
                        if (inFlight[asset] === active) inFlight.remove(asset)
                    }
                    active.complete(Result.success(raw))
                    raw
                } catch (e: Throwable) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            if (inFlight[asset] === active) inFlight.remove(asset)
                        }
                    }
                    if (e is CancellationException && !isActive) {
                        active.cancel(e)
                    } else {
                        active.complete(Result.failure(e))
                    }
                    throw e
                }
                else -> {
                    onJoinInFlight()
                    val result: Result<ByteArray>? = try {
                        existing!!.await()
                    } catch (_: CancellationException) {
                        ensureActive()
                        null
                    }
                    result?.getOrThrow()
                }
            }
        }
        resolved
    }
    override suspend fun load(asset: MarkdownAsset, retry: Boolean): LoadedMarkdownImage {
        if (retry) withContext(Dispatchers.IO) { mutex.withLock { memory.remove(asset); file(asset).delete() } }
        cached(asset)?.let { return it }
        val raw = bytes(asset)
        val bitmap = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048 ||
                bounds.outWidth.toLong() / sample * (bounds.outHeight / sample) > 4_000_000) sample *= 2
            requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })).asImageBitmap()
        }
        return LoadedMarkdownImage(bitmap, raw).also { memory.put(asset, it) }
    }
}

internal data class MarkdownMediaScope(val jid: String?, val loader: MarkdownImageLoader)
internal val LocalMarkdownMedia = staticCompositionLocalOf<MarkdownMediaScope?> { null }

internal fun markdownMessageJid(jid: String?, state: AppState): String? {
    if (jid.isNullOrBlank()) return state.activeKey()
    val (workspace, session) = io.happyclaw.kit.SessionAddress.split(jid)
    return if (session == null && workspace == state.data.selectedWorkspaceJid && state.data.selectedSessionId != null)
        io.happyclaw.kit.SessionAddress.runtimeJid(workspace, state.data.selectedSessionId)
    else jid
}

@Composable
internal fun MarkdownMediaContext(jid: String?, state: AppState, store: WorkflowStore, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val loader = remember(state.identity, store, store.markdownCacheNamespace()) { store.markdownImageLoader(context) }
    CompositionLocalProvider(LocalMarkdownMedia provides MarkdownMediaScope(markdownMessageJid(jid, state), loader), content = content)
}

@Composable
internal fun MarkdownMediaHost(content: @Composable () -> Unit) {
    val media = LocalMarkdownMedia.current
    val browser = LocalUriHandler.current
    var selected by remember(media) { mutableStateOf<MarkdownAsset?>(null) }
    val handler = remember(media, browser) { object : UriHandler {
        override fun openUri(uri: String) {
            val target = MarkdownAsset.resolve(uri, media?.jid, link = true)
            when {
                target is MarkdownAsset.Workspace -> selected = target
                target is MarkdownAsset.Remote || uri.startsWith("mailto:") || uri.startsWith("tel:") ||
                    io.happyclaw.kit.HCPairingLink.parse(uri) != null -> browser.openUri(uri)
                // Unsupported/escaping paths must never be sent to another app.
            }
        }
    } }
    CompositionLocalProvider(LocalUriHandler provides handler, LocalOpenMarkdownImage provides { selected = it }) { content() }
    selected?.let { asset ->
        if (asset is MarkdownAsset.Workspace && !MarkdownAsset.isImage(asset.path)) WorkspaceFilePreview(asset, media?.loader) { selected = null }
        else MarkdownImageViewer(asset, media?.loader) { selected = null }
    }
}
private val LocalOpenMarkdownImage = staticCompositionLocalOf<(MarkdownAsset) -> Unit> { {} }

@Composable
internal fun MarkdownImage(source: String, alt: String) {
    val media = LocalMarkdownMedia.current
    val asset = remember(source, media?.jid) { MarkdownAsset.resolve(source, media?.jid) }
    val open = LocalOpenMarkdownImage.current
    val stateAndRetry = rememberMarkdownImage(asset, media?.loader)
    MarkdownImageContent(stateAndRetry.first, alt, stateAndRetry.second) { asset?.let(open) }
}

@Composable
private fun rememberMarkdownImage(asset: MarkdownAsset?, loader: MarkdownImageLoader?): Pair<MarkdownImageState, () -> Unit> {
    var attempt by remember(asset, loader) { mutableIntStateOf(0) }
    val request = attempt
    var state by remember(asset, loader, request) {
        val cached = if (request == 0 && asset != null) loader?.cached(asset) else null
        mutableStateOf<MarkdownImageState>(when {
            cached != null -> MarkdownImageState.Loaded(cached)
            asset == null || loader == null -> MarkdownImageState.Failed
            else -> MarkdownImageState.Loading
        })
    }
    if (state == MarkdownImageState.Loading && asset != null && loader != null) {
        LaunchedEffect(asset, loader, request) {
            state = try {
                MarkdownImageState.Loaded(loader.load(asset, retry = request > 0))
            } catch (e: CancellationException) { throw e } catch (_: Exception) { MarkdownImageState.Failed }
        }
    }
    return state to { attempt++ }
}

@Composable
internal fun MarkdownImageContent(state: MarkdownImageState, alt: String, retry: () -> Unit, open: () -> Unit) {
    when (state) {
        is MarkdownImageState.Loaded -> Image(state.image.bitmap, alt, Modifier.fillMaxWidth()
            .aspectRatio(state.image.bitmap.width.toFloat() / state.image.bitmap.height).clickable(onClick = open))
        MarkdownImageState.Loading -> Row(Modifier.fillMaxWidth().heightIn(min = 100.dp).background(MaterialTheme.colorScheme.surfaceContainer).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(24.dp)); Text(alt.ifEmpty { stringResource(R.string.markdown_image_loading) })
        }
        MarkdownImageState.Failed -> Row(Modifier.fillMaxWidth().heightIn(min = 100.dp).background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.BrokenImage, stringResource(R.string.markdown_image_failed))
            Text(alt.ifEmpty { stringResource(R.string.markdown_image_failed) }, Modifier.weight(1f))
            TextButton(onClick = retry) { Text(stringResource(R.string.markdown_image_retry)) }
        }
    }
}

@Composable
internal fun MarkdownImageViewer(asset: MarkdownAsset, loader: MarkdownImageLoader?, dismiss: () -> Unit) {
    val (state, retry) = rememberMarkdownImage(asset, loader)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val legacyPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scope.launch {
            result = try { withContext(Dispatchers.IO) { saveMarkdownImage(context, (state as MarkdownImageState.Loaded).image.bytes) }; R.string.markdown_image_saved }
            catch (e: CancellationException) { throw e } catch (_: Exception) { R.string.markdown_image_save_failed }
        } else result = R.string.markdown_image_save_failed
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ActionIcon(Icons.Rounded.Close, stringResource(R.string.dismiss), onClick = dismiss)
                Spacer(Modifier.weight(1f))
                val loaded = (state as? MarkdownImageState.Loaded)?.image
                TextButton(enabled = loaded != null && !busy, onClick = {
                    if (Build.VERSION.SDK_INT < 29 && androidx.core.content.ContextCompat.checkSelfPermission(context,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        legacyPermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    } else scope.launch {
                    busy = true
                    result = try { withContext(Dispatchers.IO) { saveMarkdownImage(context, loaded!!.bytes) }; R.string.markdown_image_saved }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { R.string.markdown_image_save_failed }
                    finally { busy = false }
                } }) { Text(stringResource(R.string.markdown_image_save)) }
                TextButton(enabled = loaded != null, onClick = { scope.launch {
                    try { val file = withContext(Dispatchers.IO) { exportFile(context, loaded!!.bytes, "image.png", imageMime(loaded.bytes)) }; shareFile(context, file, imageMime(loaded!!.bytes)) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { result = R.string.markdown_image_share_failed }
                } }) { Text(stringResource(R.string.markdown_image_share)) }
            }
            result?.let { Text(stringResource(it), Modifier.padding(12.dp)) }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
                if (state is MarkdownImageState.Loaded) {
                    key(asset, loader) { ZoomableMarkdownImage(state.image.bitmap) }
                } else MarkdownImageContent(state, stringResource(R.string.original_image), retry, {})
            }
        } }
    }
}

internal data class MarkdownImageTransform(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    fun toggleZoom() = if (scale > 1f) MarkdownImageTransform() else MarkdownImageTransform(scale = 2f)

    fun change(viewport: IntSize, image: IntSize, zoom: Float = 1f, pan: Offset = Offset.Zero): MarkdownImageTransform {
        val next = (scale * zoom).coerceIn(1f, 8f)
        if (next == 1f || viewport.width <= 0 || viewport.height <= 0 || image.width <= 0 || image.height <= 0) {
            return MarkdownImageTransform(next)
        }
        // Image uses ContentScale.Fit. Letterboxed axes stay centered until the bitmap overflows.
        val fit = minOf(viewport.width.toFloat() / image.width, viewport.height.toFloat() / image.height)
        fun clamp(value: Float, pixels: Int, available: Int): Float {
            val limit = (pixels * fit * next - available) / 2f
            return if (limit > 0f) value.coerceIn(-limit, limit) else 0f
        }
        val moved = offset + pan
        return MarkdownImageTransform(next, Offset(
            clamp(moved.x, image.width, viewport.width),
            clamp(moved.y, image.height, viewport.height),
        ))
    }
}

@Composable
internal fun ZoomableMarkdownImage(bitmap: ImageBitmap) {
    val image = IntSize(bitmap.width, bitmap.height)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var pose by remember(bitmap) { mutableStateOf(MarkdownImageTransform()) }
    val transform = rememberTransformableState { zoom, pan, _ -> pose = pose.change(viewport, image, zoom, pan) }
    val action = stringResource(if (pose.scale > 1f) R.string.markdown_image_reset else R.string.markdown_image_zoom)
    Image(bitmap, stringResource(R.string.original_image), Modifier.fillMaxSize()
        .testTag("markdown.image.viewer")
        .onSizeChanged { viewport = it; pose = pose.change(it, image) }
        .semantics { onClick(action) { pose = pose.toggleZoom(); true } }
        .pointerInput(bitmap) { detectTapGestures(onDoubleTap = { pose = pose.toggleZoom() }) }
        .transformable(transform)
        .graphicsLayer {
            scaleX = pose.scale
            scaleY = pose.scale
            translationX = pose.offset.x
            translationY = pose.offset.y
        })
}

/** Same authenticated preview used by Markdown links and the workspace file browser. */
@Composable
internal fun WorkspaceFilePreview(asset: MarkdownAsset.Workspace, loader: MarkdownImageLoader?, dismiss: () -> Unit) {
    var attempt by remember(asset, loader) { mutableIntStateOf(0) }
    InsetDialog(onDismissRequest = dismiss) {
        key(asset, loader, attempt) {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            var preview by remember { mutableStateOf<WorkspacePreview>(WorkspacePreview.Loading) }
            var opening by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { preview = loadWorkspacePreview(asset, loader) }
            WorkspacePreviewContent(asset.path.substringAfterLast('/'), preview, opening, dismiss, { attempt++ }) { file ->
                if (!opening) scope.launch {
                    opening = true
                    try {
                        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension)
                            ?: "application/octet-stream"
                        val exported = withContext(Dispatchers.IO) { exportFile(context, file.bytes, asset.path.substringAfterLast('/'), mime) }
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", exported)
                        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (e: CancellationException) { throw e } catch (_: Exception) {
                        preview = WorkspacePreview.Failed
                    } finally { opening = false }
                }
            }
        }
    }
}

@Composable
internal fun WorkspacePreviewContent(
    name: String, preview: WorkspacePreview, opening: Boolean, dismiss: () -> Unit, retry: () -> Unit,
    open: (WorkspacePreview.External) -> Unit,
) {
    Surface {
        Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(16.dp)) {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().testTag("workspace.preview")) {
                item { Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                when (preview) {
                    WorkspacePreview.Loading -> item { CircularProgressIndicator() }
                    WorkspacePreview.Failed -> item {
                        Text(stringResource(R.string.file_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = retry, modifier = Modifier.testTag("workspace.preview.retry")) {
                            Text(stringResource(R.string.markdown_image_retry))
                        }
                    }
                    is WorkspacePreview.Text -> {
                        if (preview.truncated) item {
                            Text(stringResource(R.string.markdown_file_truncated, WORKSPACE_PREVIEW_BYTES / 1024),
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (preview.blocks.isEmpty()) item { Text(stringResource(R.string.markdown_file_empty)) }
                        items(preview.blocks) { Text(it) }
                    }
                    is WorkspacePreview.External -> item {
                        TextButton(onClick = { open(preview) }, enabled = !opening, modifier = Modifier.testTag("workspace.preview.open")) {
                            Text(stringResource(R.string.markdown_file_open))
                        }
                    }
                }
            }
            TextButton(onClick = dismiss, modifier = Modifier.testTag("workspace.preview.dismiss")) { Text(stringResource(R.string.dismiss)) }
        }
    }
}

private fun imageMime(bytes: ByteArray): String = BitmapFactory.Options().apply {
    inJustDecodeBounds = true; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
}.outMimeType ?: "image/jpeg"

private fun exportFile(context: Context, bytes: ByteArray, name: String, mime: String): File {
    val directory = File(context.cacheDir, "shared-media").apply { mkdirs() }
    directory.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 60 * 60 * 1000 }?.forEach { it.delete() }
    val suffix = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: name.substringAfterLast('.', "bin")
    return File.createTempFile("happyclaw-", ".$suffix", directory).apply { writeBytes(bytes) }
}
private fun shareFile(context: Context, file: File, mime: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val chooser = Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime)
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
    if (context !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(chooser)
}
private fun saveMarkdownImage(context: Context, bytes: ByteArray) {
    val mime = imageMime(bytes)
    val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg"
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "HappyClaw-${System.currentTimeMillis()}.$extension")
        put(MediaStore.Images.Media.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HappyClaw")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val resolver = context.contentResolver
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
        if (Build.VERSION.SDK_INT >= 29) resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
}
