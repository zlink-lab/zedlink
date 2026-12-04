package dev.zedlink.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private sealed interface LinkedFileContent {
    val file: File
    val path: String
    data class Text(override val file: File, override val path: String, val text: String) : LinkedFileContent
    data class Picture(override val file: File, override val path: String, val bitmap: Bitmap) : LinkedFileContent
    data class Pdf(override val file: File, override val path: String, val pages: Int) : LinkedFileContent
    data class Other(override val file: File, override val path: String) : LinkedFileContent
}

/** Where file links of messages are written for viewing; shared through `FileProvider`. */
private fun linkedFolder(context: Context) = File(context.cacheDir, "linked")

/** A file named in a message (`LinkedFileSheet` in `FileLinks.swift`): text, picture, PDF or another app. */
@Composable
fun LinkedFileSheet(file: LinkedFile, model: ZedLinkViewModel, close: () -> Unit) {
    val context = LocalContext.current
    var content by remember(file.id) { mutableStateOf<LinkedFileContent?>(null) }
    var failure by remember(file.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(file.id) {
        for ((index, path) in file.candidates.withIndex()) {
            try {
                val data = model.fetchProjectFile(path)
                content = withContext(Dispatchers.IO) { prepare(context, path, data) }
                return@LaunchedEffect
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                // The next candidate is another reading of the same name.
                if (index == file.candidates.lastIndex) failure = FileLinks.failureText(error)
            }
        }
    }
    DisposableEffect(file.id) {
        onDispose { content?.file?.parentFile?.deleteRecursively() }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = close) { Text("Готово") }
                Text(file.name, modifier = Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 1)
                val loaded = content
                IconButton(onClick = { loaded?.let { share(context, it.file) } }, enabled = loaded != null) { Icon(Icons.Default.Share, "Поделиться") }
            }
            HorizontalDivider(color = Line)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val loaded = content) {
                    null -> if (failure == null) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Ink)
                        Text("Загружаю файл…", color = Muted, modifier = Modifier.padding(top = 12.dp))
                    } else Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Файл не открылся", color = Ink)
                        Text(failure + "\n\n" + file.candidates.lastOrNull().orEmpty(), color = Muted, fontSize = 13.sp,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
                    }
                    is LinkedFileContent.Text -> Column(Modifier.fillMaxSize()) {
                        Text(loaded.path, color = Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                        SelectionContainer(Modifier.weight(1f)) {
                            Text(loaded.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false,
                                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(16.dp))
                        }
                    }
                    is LinkedFileContent.Picture -> ZoomableImage(loaded.bitmap)
                    is LinkedFileContent.Pdf -> PdfPages(loaded.file, loaded.pages)
                    is LinkedFileContent.Other -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Этот файл не показывается в приложении.", color = Muted, textAlign = TextAlign.Center)
                        Button(onClick = { open(context, loaded.file) }, modifier = Modifier.padding(top = 12.dp)) { Text("Открыть в другом приложении") }
                    }
                }
            }
        }
    }
}

private fun prepare(context: Context, path: String, data: ByteArray): LinkedFileContent {
    val folder = File(linkedFolder(context), UUID.randomUUID().toString()).apply { mkdirs() }
    val file = File(folder, path.substringAfterLast('/').ifEmpty { "file" })
    file.writeBytes(data)
    if (FileLinks.isImage(path)) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 4096 || bounds.outHeight / sample > 4096) sample *= 2
        BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?.let { return LinkedFileContent.Picture(file, path, it) }
        return LinkedFileContent.Other(file, path)
    }
    if (FileLinks.isPdf(path)) {
        val pages = runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor -> PdfRenderer(descriptor).use { it.pageCount } }
        }.getOrNull()
        return if (pages != null) LinkedFileContent.Pdf(file, path, pages) else LinkedFileContent.Other(file, path)
    }
    if (!FileLinks.isDocument(path) && data.none { it == 0.toByte() }) {
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString() }.getOrNull()
        if (text != null) return LinkedFileContent.Text(file, path, text)
    }
    return LinkedFileContent.Other(file, path)
}

@Composable
private fun ZoomableImage(bitmap: Bitmap) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 8f)
        offset = if (scale == 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
    }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Image(image, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().transformable(transform)
        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
}

@Composable
private fun PdfPages(file: File, pages: Int) {
    val renderer = remember(file) { runCatching { PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }.getOrNull() }
    DisposableEffect(renderer) { onDispose { runCatching { renderer?.close() } } }
    if (renderer == null) { Text("Файл не открылся", color = Muted, modifier = Modifier.padding(24.dp)); return }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.coerceIn(320, 2048)
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pages) { index ->
                var page by remember(index) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(index, widthPx) {
                    page = withContext(Dispatchers.IO) {
                        synchronized(renderer) {
                            runCatching {
                                renderer.openPage(index).use { source ->
                                    val height = (widthPx.toFloat() * source.height / source.width).toInt().coerceAtLeast(1)
                                    Bitmap.createBitmap(widthPx, height, Bitmap.Config.ARGB_8888).also { target ->
                                        target.eraseColor(android.graphics.Color.WHITE)
                                        source.render(target, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    }
                                }
                            }.getOrNull()
                        }
                    }
                }
                val shown = page
                if (shown == null) Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Ink) }
                else Image(shown.asImageBitmap(), "Страница ${index + 1}", contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private fun uri(context: Context, file: File) = FileProvider.getUriForFile(context, context.packageName + ".linkedfiles", file)

private fun mimeType(file: File): String =
    android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

private fun share(context: Context, file: File) {
    runCatching {
        val intent = Intent(Intent.ACTION_SEND).setType(mimeType(file)).putExtra(Intent.EXTRA_STREAM, uri(context, file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, file.name))
    }
}

private fun open(context: Context, file: File) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri(context, file), mimeType(file)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, file.name))
    }
}
