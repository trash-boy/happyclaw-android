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
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
    private var memoryEpoch = 0L
    @Synchronized fun clearMemory() {
        memoryEpoch++
        memory.evictAll()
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
        val epoch = synchronized(this) { memoryEpoch }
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
        return LoadedMarkdownImage(bitmap, raw).also { image ->
            synchronized(this) { if (epoch == memoryEpoch) memory.put(asset, image) }
        }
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
    val state by produceState<MarkdownImageState>(
        asset?.let { loader?.cached(it) }?.let { MarkdownImageState.Loaded(it) } ?: MarkdownImageState.Loading, asset, loader, attempt) {
        value = MarkdownImageState.Loading
        value = try {
            requireNotNull(asset); requireNotNull(loader)
            MarkdownImageState.Loaded(loader.load(asset, attempt > 0))
        } catch (e: CancellationException) { throw e } catch (_: Exception) { MarkdownImageState.Failed }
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
                    var scale by remember { mutableFloatStateOf(1f) }
                    var offset by remember { mutableStateOf(Offset.Zero) }
                    val transform = rememberTransformableState { zoom, pan, _ ->
                        scale = (scale * zoom).coerceIn(1f, 8f)
                        offset = if (scale == 1f) Offset.Zero else offset + pan
                    }
                    Image(state.image.bitmap, stringResource(R.string.original_image), Modifier.fillMaxSize()
                        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }.transformable(transform))
                } else MarkdownImageContent(state, stringResource(R.string.original_image), retry, {})
            }
        } }
    }
}

/** Same authenticated preview used by Markdown links and the workspace file browser. */
@Composable
internal fun WorkspaceFilePreview(asset: MarkdownAsset.Workspace, loader: MarkdownImageLoader?, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(asset) { mutableStateOf(false) }
    val bytes by produceState<ByteArray?>(null, asset, loader, attempt) {
        failed = false
        try { value = loader?.bytes(asset) ?: error("Offline") }
        catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
    }
    InsetDialog(onDismissRequest = dismiss) { Surface { Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(16.dp)) {
        Text(asset.path.substringAfterLast('/'), style = MaterialTheme.typography.titleMedium)
        if (failed) {
            Text(stringResource(R.string.file_failed), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.markdown_image_retry)) }
        }
        else if (bytes == null) CircularProgressIndicator()
        else {
            val extension = asset.path.substringAfterLast('.').lowercase()
            if (extension in setOf("txt", "md", "json", "csv", "kt", "ts", "js", "py", "log", "yaml", "yml", "xml", "html", "css")) {
                Box(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) { Text(bytes!!.decodeToString()) }
            } else TextButton(onClick = { scope.launch {
                try {
                    val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                    val file = withContext(Dispatchers.IO) { exportFile(context, bytes!!, asset.path.substringAfterLast('/'), mime) }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
            } }) { Text(stringResource(R.string.markdown_file_open)) }
        }
        TextButton(onClick = dismiss) { Text(stringResource(R.string.dismiss)) }
    } } }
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
