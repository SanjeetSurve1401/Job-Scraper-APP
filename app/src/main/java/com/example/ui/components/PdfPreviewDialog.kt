package com.example.ui.components

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.example.R
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

object ShareUtils {
    fun shareFile(context: Context, file: File, mimeType: String): Boolean {
        if (!file.exists()) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Share ${file.name}"))
        }.isSuccess
    }

    /**
     * Saves a PDF directly into the device's Downloads/JobPulse folder using MediaStore
     * (zero storage permissions required on Android 10+). Falls back to app-scoped
     * external Downloads on API 24-28.
     */
    suspend fun savePdfToDownloads(context: Context, sourceFile: File): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(sourceFile.exists()) { "PDF file not found on device." }
                val baseName = sourceFile.name.ifBlank { "JobPulse_Document.pdf" }
                val displayName = if (baseName.endsWith(".pdf", ignoreCase = true)) {
                    baseName
                } else {
                    "$baseName.pdf"
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/JobPulse"
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                        put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("Unable to create file in Downloads/JobPulse")

                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            sourceFile.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        } ?: error("Unable to open output stream for download")

                        val completeValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        resolver.update(uri, completeValues, null, null)
                    } catch (t: Throwable) {
                        resolver.delete(uri, null, null)
                        throw t
                    }
                    "Downloads/JobPulse/$displayName"
                } else {
                    val dir = File(
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                        "JobPulse"
                    ).apply { mkdirs() }
                    val stem = displayName.removeSuffix(".pdf")
                    var dest = File(dir, displayName)
                    var counter = 1
                    while (dest.exists()) {
                        dest = File(dir, "${stem}_$counter.pdf")
                        counter++
                    }
                    sourceFile.copyTo(dest, overwrite = false)
                    "Downloads/JobPulse/${dest.name}"
                }
            }
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfPreviewDialog(
    file: File,
    onDownloaded: (String) -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var pages by remember(file) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var errorMsg by remember(file) { mutableStateOf<String?>(null) }
    var loading by remember(file) { mutableStateOf(true) }
    var isDownloading by remember(file) { mutableStateOf(false) }

    // Pinch-to-zoom & pan state
    var scale by remember(file) { mutableFloatStateOf(1f) }
    var offset by remember(file) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    fun clampOffset(rawOffset: Offset, targetScale: Float): Offset {
        if (targetScale <= 1.01f || viewportSize == IntSize.Zero) return Offset.Zero
        val maxX = (viewportSize.width * (targetScale - 1f)) / 2f
        val maxY = (viewportSize.height * (targetScale - 1f)) / 2f
        return Offset(
            x = rawOffset.x.coerceIn(-maxX, maxX),
            y = rawOffset.y.coerceIn(-maxY, maxY)
        )
    }

    fun updateZoom(newScale: Float, panDelta: Offset = Offset.Zero) {
        val clampedScale = newScale.coerceIn(1f, 4f)
        scale = clampedScale
        offset = if (clampedScale <= 1.01f) {
            Offset.Zero
        } else {
            clampOffset(offset + panDelta, clampedScale)
        }
    }

    LaunchedEffect(file) {
        loading = true
        errorMsg = null
        val rendered = withContext(Dispatchers.IO) {
            runCatching {
                val list = mutableListOf<Bitmap>()
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        for (i in 0 until renderer.pageCount) {
                            renderer.openPage(i).use { page ->
                                // High-DPI render capped safely so pinched zoom remains crisp
                                val maxWidthPx = 2200
                                val rawScale = 3f
                                val effectiveScale = if (page.width * rawScale > maxWidthPx) {
                                    maxWidthPx.toFloat() / page.width.coerceAtLeast(1)
                                } else {
                                    rawScale
                                }
                                val bmpWidth = (page.width * effectiveScale).toInt().coerceAtLeast(1)
                                val bmpHeight = (page.height * effectiveScale).toInt().coerceAtLeast(1)
                                val bmp = Bitmap.createBitmap(
                                    bmpWidth,
                                    bmpHeight,
                                    Bitmap.Config.ARGB_8888
                                )
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                list.add(bmp)
                            }
                        }
                    }
                }
                list
            }
        }
        loading = false
        rendered.onSuccess { pages = it }.onFailure { errorMsg = it.message }
    }

    DisposableEffect(pages) {
        val currentPages = pages
        onDispose {
            currentPages.forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.content_desc_close))
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { ShareUtils.shareFile(context, file, "application/pdf") },
                            modifier = Modifier.testTag("pdf_share_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.content_desc_share))
                        }
                        IconButton(
                            onClick = {
                                if (isDownloading) return@IconButton
                                isDownloading = true
                                scope.launch {
                                    val result = ShareUtils.savePdfToDownloads(context, file)
                                    isDownloading = false
                                    result.onSuccess { savedPath ->
                                        onDownloaded(savedPath)
                                        snackbarHostState.showSnackbar("Saved to $savedPath")
                                    }.onFailure { err ->
                                        snackbarHostState.showSnackbar("Download failed: ${err.message}")
                                    }
                                }
                            },
                            enabled = !isDownloading,
                            modifier = Modifier.testTag("pdf_download_button")
                        ) {
                            if (isDownloading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(
                                    Icons.Default.Download,
                                    contentDescription = stringResource(R.string.content_desc_download)
                                )
                            }
                        }
                    }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clipToBounds()
                    .onSizeChanged { viewportSize = it },
                contentAlignment = Alignment.Center
            ) {
                when {
                    loading -> CircularProgressIndicator()
                    errorMsg != null -> Text(
                        "Unable to render PDF: $errorMsg",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(24.dp)
                    )
                    pages.isEmpty() -> Text("PDF has no pages.")
                    else -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(file) {
                                    detectTapGestures(
                                        onDoubleTap = { tapOffset ->
                                            if (scale > 1.05f) {
                                                scale = 1f
                                                offset = Offset.Zero
                                            } else {
                                                val targetScale = 2.2f
                                                val center = Offset(
                                                    viewportSize.width / 2f,
                                                    viewportSize.height / 2f
                                                )
                                                val focusShift = (center - tapOffset) * (targetScale - 1f)
                                                scale = targetScale
                                                offset = clampOffset(focusShift, targetScale)
                                            }
                                        }
                                    )
                                }
                                .pointerInput(file) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        do {
                                            val event = awaitPointerEvent()
                                            val pressedCount = event.changes.count { it.pressed }
                                            if (pressedCount >= 2) {
                                                val zoomChange = event.calculateZoom()
                                                val panChange = event.calculatePan()
                                                val centroidSize = event.calculateCentroidSize(useCurrent = false)
                                                if (centroidSize > 0f && (abs(zoomChange - 1f) > 0.002f || panChange != Offset.Zero)) {
                                                    updateZoom(scale * zoomChange, panChange)
                                                    event.changes.forEach { change ->
                                                        if (change.positionChanged()) change.consume()
                                                    }
                                                }
                                            } else if (scale > 1.02f && pressedCount == 1) {
                                                val panChange = event.calculatePan()
                                                if (panChange != Offset.Zero) {
                                                    offset = clampOffset(offset + panChange, scale)
                                                    event.changes.forEach { change ->
                                                        if (change.positionChanged()) change.consume()
                                                    }
                                                }
                                            }
                                        } while (event.changes.any { it.pressed })
                                    }
                                }
                        ) {
                            LazyColumn(
                                userScrollEnabled = scale <= 1.02f,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = offset.x
                                        translationY = offset.y
                                    },
                                contentPadding = PaddingValues(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                itemsIndexed(pages) { index, bitmap ->
                                    Card(
                                        shape = RoundedCornerShape(12.dp),
                                        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column {
                                            Image(
                                                bitmap = bitmap.asImageBitmap(),
                                                contentDescription = "PDF page ${index + 1}",
                                                contentScale = ContentScale.FillWidth,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .aspectRatio(bitmap.width.toFloat() / bitmap.height.toFloat())
                                            )
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .background(MaterialTheme.colorScheme.surface)
                                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    "Pinch or double-tap to zoom",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Text(
                                                    "Page ${index + 1} of ${pages.size}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Floating zoom control pill when zoomed in
                            AnimatedVisibility(
                                visible = scale > 1.05f,
                                enter = fadeIn(),
                                exit = fadeOut(),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 18.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                                    tonalElevation = 6.dp,
                                    shadowElevation = 6.dp,
                                    modifier = Modifier.testTag("pdf_zoom_pill")
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        IconButton(
                                            onClick = { updateZoom(scale - 0.5f) },
                                            modifier = Modifier.testTag("pdf_zoom_out_button")
                                        ) {
                                            Icon(
                                                Icons.Default.Remove,
                                                contentDescription = stringResource(R.string.content_desc_zoom_out)
                                            )
                                        }
                                        Text(
                                            text = String.format(Locale.US, "%.1fx", scale),
                                            fontFamily = JetBrainsMonoFontFamily,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 6.dp)
                                        )
                                        IconButton(
                                            onClick = { updateZoom(scale + 0.5f) },
                                            modifier = Modifier.testTag("pdf_zoom_in_button")
                                        ) {
                                            Icon(
                                                Icons.Default.Add,
                                                contentDescription = stringResource(R.string.content_desc_zoom_in)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                scale = 1f
                                                offset = Offset.Zero
                                            },
                                            modifier = Modifier.testTag("pdf_zoom_reset_button")
                                        ) {
                                            Icon(
                                                Icons.Default.RestartAlt,
                                                contentDescription = stringResource(R.string.content_desc_zoom_reset)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodeTextPreviewDialog(
    title: String,
    content: String,
    file: File? = null,
    mimeType: String = "text/plain",
    onCopied: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(title, style = MaterialTheme.typography.titleMedium) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.content_desc_close))
                        }
                    },
                    actions = {
                        IconButton(onClick = {
                            clipboard.setText(AnnotatedString(content))
                            onCopied()
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = stringResource(R.string.content_desc_copy))
                        }
                        if (file != null) {
                            Spacer(Modifier.width(4.dp))
                            IconButton(onClick = { ShareUtils.shareFile(context, file, mimeType) }) {
                                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.content_desc_share))
                            }
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                Text(
                    text = content,
                    fontFamily = JetBrainsMonoFontFamily,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
