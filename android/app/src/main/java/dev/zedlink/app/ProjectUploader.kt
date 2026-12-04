package dev.zedlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

// Chunked uploads into `<workspace>/.zlink/uploads/…` (project.upload.begin/chunk/commit/abort,
// wave 2 contract). Shared by the composer and "Поделиться в ZLink".

/** A file ready for `project.upload.begin`: HEIC/HEIF already converted to JPEG. */
class PreparedUpload(val fileName: String, val mimeType: String, val data: ByteArray) {
    val isImage: Boolean get() = mimeType.startsWith("image/")
}

/** The result of `project.upload.commit`. `ref` goes into `thread.send` `upload_refs`. */
data class CommittedUpload(val ref: String, val displayName: String, val mimeType: String, val size: Int, val kind: String)

/** A chip above the composer: uploading (progress), uploaded (ref) or failed. */
data class ComposerUpload(
    val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val mimeType: String,
    val size: Int,
    val progress: Double = 0.0,
    val ref: String? = null,
    val failure: String? = null,
) {
    val isImage: Boolean get() = mimeType.startsWith("image/")
    val isUploading: Boolean get() = ref == null && failure == null
}

/** A phone file read for `project.upload.*` (any type, up to 25 MiB). */
class PhoneFile(val name: String, val mimeType: String, val data: ByteArray)

object ProjectUploader {
    const val MAX_BYTES = 25 * 1024 * 1024
    const val MAX_REFS_PER_MESSAGE = 10
    const val CAPABILITY = "project.upload.begin"
    private val abortScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** MIME type for a file name, `application/octet-stream` when unknown. */
    fun mimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull() ?: when (ext) {
            "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
            "heic" -> "image/heic"; "heif" -> "image/heif"; "pdf" -> "application/pdf"; "txt" -> "text/plain"
            "md" -> "text/markdown"; "json" -> "application/json"; "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    /** A bare file name: no separators or control characters, no leading dot, at most 120 bytes. */
    fun cleanFileName(raw: String): String {
        var name = raw.filter { it.code >= 32 && it.code != 127 && it != '/' && it != '\\' && it != ':' }.trim()
        name = name.trimStart('.')
        while (name.toByteArray(Charsets.UTF_8).size > 120) name = name.drop(1)
        return name.ifEmpty { "file" }
    }

    fun isHeic(fileName: String, mimeType: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return mimeType == "image/heic" || mimeType == "image/heif" || ext == "heic" || ext == "heif"
    }

    /**
     * Converts HEIC/HEIF photos to JPEG (most agents and tools cannot read HEIC) and cleans the
     * name. `toJpeg` is replaceable in tests (BitmapFactory is not available on the JVM).
     */
    fun prepare(fileName: String, mimeType: String?, data: ByteArray,
                toJpeg: (ByteArray) -> ByteArray? = ::jpegData): PreparedUpload {
        val name = cleanFileName(fileName)
        val mime = (mimeType?.takeIf(String::isNotEmpty) ?: mimeType(name)).lowercase()
        if (isHeic(name, mime)) {
            toJpeg(data)?.let { jpeg ->
                val base = name.substringBeforeLast('.', name).ifEmpty { "photo" }
                return PreparedUpload("$base.jpg", "image/jpeg", jpeg)
            }
        }
        return PreparedUpload(name, mime, data)
    }

    fun jpegData(data: ByteArray): ByteArray? = runCatching {
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return null
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }.getOrNull()

    /** Chunk size the bridge asked for, kept within 16 KiB…4 MiB (default 768 KiB). */
    fun chunkSize(started: JSONObject): Int = (ExtrasJson.int(started.opt("chunk_size")) ?: 786_432).coerceIn(16 * 1024, 4 * 1024 * 1024)

    /**
     * begin → chunk… → commit. `threadId` or `projectId` names the target workspace. Aborts the
     * pending upload (best effort) when a step fails or the coroutine is cancelled.
     */
    suspend fun upload(client: GatewayClient, instanceId: String, epoch: String, threadId: String?, projectId: String?,
                       file: PreparedUpload, progress: (Double) -> Unit): CommittedUpload {
        if (file.data.size > MAX_BYTES) throw GatewayException("Files can be up to 25 MiB (FILE_TOO_LARGE).", "FILE_TOO_LARGE")
        val begin = JSONObject().put("instance_id", instanceId).put("epoch", epoch).put("file_name", file.fileName)
            .put("mime_type", file.mimeType).put("size", file.data.size)
        if (threadId != null) begin.put("thread_id", threadId) else if (projectId != null) begin.put("project_id", projectId)
        val started = try { client.rpc("project.upload.begin", begin) } catch (error: GatewayException) {
            // A saved thread of a project closed in Zed is not loaded; the bridge accepts the
            // project itself and writes into it on disk (wave 3 §6.3).
            if (!GatewayErrors.isThreadNotLoaded(error) || threadId == null || projectId == null) throw error
            begin.remove("thread_id"); begin.put("project_id", projectId)
            client.rpc("project.upload.begin", begin)
        }
        val uploadId = (started.opt("upload_id") as? String)?.takeIf(String::isNotEmpty)
            ?: throw GatewayException("Gateway returned an invalid response.")
        val chunkSize = chunkSize(started)
        try {
            var offset = 0
            progress(0.0)
            while (offset < file.data.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(offset + chunkSize, file.data.size)
                val chunk = withContext(Dispatchers.Default) { Base64.encodeToString(file.data, offset, end - offset, Base64.NO_WRAP) }
                val result = client.rpc("project.upload.chunk", JSONObject().put("instance_id", instanceId).put("epoch", epoch)
                    .put("upload_id", uploadId).put("offset", offset).put("data", chunk))
                val received = ExtrasJson.int(result.opt("received")) ?: end
                if (received != end) throw GatewayException("Zed could not write the file into the project (UPLOAD_FAILED).", "UPLOAD_FAILED")
                offset = end
                progress(offset.toDouble() / maxOf(file.data.size, 1))
            }
            currentCoroutineContext().ensureActive()
            val committed = client.rpc("project.upload.commit", JSONObject().put("instance_id", instanceId).put("epoch", epoch).put("upload_id", uploadId))
            val ref = ((committed.opt("upload_ref") as? String) ?: (committed.opt("relative_path") as? String))?.takeIf(String::isNotEmpty)
                ?: throw GatewayException("Gateway returned an invalid response.")
            progress(1.0)
            return CommittedUpload(ref, committed.opt("display_name") as? String ?: file.fileName,
                committed.opt("mime_type") as? String ?: file.mimeType, ExtrasJson.int(committed.opt("size")) ?: file.data.size,
                committed.opt("kind") as? String ?: if (file.isImage) "image" else "file")
        } catch (error: Throwable) {
            // Outside the failed (possibly cancelled) coroutine, which would cancel this request too.
            abortScope.launch {
                runCatching { client.rpc("project.upload.abort", JSONObject().put("instance_id", instanceId).put("epoch", epoch).put("upload_id", uploadId)) }
            }
            throw error
        }
    }

    fun describe(error: Throwable): String {
        if (error is CancellationException) return "Upload cancelled."
        when ((error as? GatewayException)?.code) {
            "FILE_TOO_LARGE" -> return "Files can be up to 25 MiB (FILE_TOO_LARGE)."
            "UNKNOWN_UPLOAD" -> return "The upload expired on the desktop (UNKNOWN_UPLOAD). Attach the file again."
            "UPLOAD_FAILED" -> return "Zed could not write the file into the project (UPLOAD_FAILED)."
            "INVALID_REQUEST" -> return "Zed rejected the upload (INVALID_REQUEST)."
            "PROJECT_NOT_OPEN" -> return "Проект не открыт в Zed (PROJECT_NOT_OPEN). Откройте его в Zed и повторите."
        }
        return error.message ?: "Upload failed."
    }

    /** `photo-20261204-153000.jpg`, as iOS names camera-roll photos. */
    fun photoName(now: java.time.LocalDateTime = java.time.LocalDateTime.now()): String =
        "photo-" + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", java.util.Locale.US).format(now) + ".jpg"
}

/** Display name and size of a content URI (null size when the provider does not say). */
internal fun phoneFileInfo(context: Context, uri: Uri): Pair<String, Long?> {
    var name: String? = null
    var size: Long? = null
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { if (!cursor.isNull(it)) name = cursor.getString(it) }
                cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { if (!cursor.isNull(it)) size = cursor.getLong(it) }
            }
        }
    }
    return (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file") to size
}

/** Reads any phone file for `project.upload.*`; a message on failure. */
internal suspend fun readUploadFile(context: Context, uri: Uri): Result<PhoneFile> = withContext(Dispatchers.IO) {
    runCatching {
        val (name, size) = phoneFileInfo(context, uri)
        if (size != null && size > ProjectUploader.MAX_BYTES) throw IllegalArgumentException("Files can be up to 25 MiB.")
        val data = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > ProjectUploader.MAX_BYTES) throw IllegalArgumentException("Files can be up to 25 MiB.")
            }
            output.toByteArray()
        } ?: throw IllegalArgumentException("This file could not be read on the phone.")
        val mime = context.contentResolver.getType(uri)?.takeIf { it.isNotBlank() && it != "*/*" } ?: ProjectUploader.mimeType(name)
        PhoneFile(name, mime, data)
    }.recoverCatching { error ->
        if (error is IllegalArgumentException) throw error
        throw IllegalArgumentException("This file could not be read on the phone.")
    }
}

/**
 * Older bridges (no `project.upload.*`) accept PNG/JPEG/WebP images and UTF-8 text, JSON and XML
 * files up to 256 KiB as prompt attachments. Images go through annotation; text is returned here.
 */
internal sealed class PromptFileImport {
    class Image(val uri: Uri) : PromptFileImport()
    class Text(val name: String, val mimeType: String, val data: ByteArray) : PromptFileImport()
    class Failure(val message: String) : PromptFileImport()
}

internal suspend fun readPromptFile(context: Context, uri: Uri): PromptFileImport = withContext(Dispatchers.IO) {
    val (name, size) = phoneFileInfo(context, uri)
    val type = context.contentResolver.getType(uri) ?: ProjectUploader.mimeType(name)
    if (type.startsWith("image/")) return@withContext PromptFileImport.Image(uri)
    val unsupported = "Only images and UTF-8 text files up to 256 KiB can be attached from the phone. Attach other files from the project in desktop Zed."
    val limit = 256 * 1024
    if (size != null && size > limit) return@withContext PromptFileImport.Failure(unsupported)
    val data = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        ?: return@withContext PromptFileImport.Failure(unsupported)
    if (data.isEmpty() || data.size > limit || data.contains(0)) return@withContext PromptFileImport.Failure(unsupported)
    if (runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)) }.isFailure) return@withContext PromptFileImport.Failure(unsupported)
    val mime = when {
        type == "application/json" || name.endsWith(".json", true) -> "application/json"
        type.endsWith("/xml") || name.endsWith(".xml", true) -> "application/xml"
        type.startsWith("text/") && type.length <= 128 -> type
        else -> "text/plain"
    }
    PromptFileImport.Text(promptFileName(name), mime, data)
}
