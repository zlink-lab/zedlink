package dev.zedlink.app

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import java.io.ByteArrayOutputStream

/** A project file named in a message. `candidates` are tried in order. */
data class LinkedFile(val candidates: List<String>) {
    val id: String get() = candidates.joinToString("\n")
    val name: String get() = candidates.lastOrNull()?.substringAfterLast('/')?.ifEmpty { null } ?: "File"
}

/** Opens a file named in a message; provided by the conversation (null elsewhere: links stay plain). */
val LocalFileLinkOpener = staticCompositionLocalOf<((LinkedFile) -> Unit)?> { null }

/** File paths in message text (`FileLinks.swift`). */
object FileLinks {
    const val SCHEME = "zlink-file"
    /** The annotation tag `inlineMarkdown` uses for links. */
    const val TAG = "URL"

    private const val EXTENSIONS = "png|jpe?g|gif|webp|heic|svg|pdf|md|markdown|txt|log|json|ya?ml|toml|xml|csv|html|css|rs|swift|kts?|java|go|py|rb|php|sh|sql|tsx?|jsx?|cpp|hpp|c|h|lock|mp4|mov|mp3|wav|docx|xlsx|pptx|zip|apk|ipa|tar|t?gz|7z|dmg|m4a|webm|ini|conf|diff|patch|tsv|ipynb"
    /** A path or file name with a known extension that is not part of a longer word or web address. */
    private val expression = Regex(
        "(?<![\\p{L}\\p{N}_./@+:~-])/?(?:[\\p{L}\\p{N}_.@+-]+/)*[\\p{L}\\p{N}_.@+-]*[\\p{L}\\p{N}_@+-]\\.(?:$EXTENSIONS)(?![\\p{L}\\p{N}_/-]|\\.[\\p{L}\\p{N}])")
    private val schemePattern = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
    private val lineSuffix = Regex(":[0-9]+(?:[-:][0-9]+)?$")
    private val documents = setOf("png", "jpg", "jpeg", "gif", "webp", "heic", "pdf", "mp4", "mov", "mp3", "wav", "docx", "xlsx", "pptx", "zip")
    private val images = setOf("png", "jpg", "jpeg", "gif", "webp", "heic")

    fun paths(text: String): List<Pair<String, IntRange>> = expression.findAll(text).map { it.value to it.range }.toList()

    /** File-path link ranges in `text` that do not overlap the `taken` ranges (existing links). */
    fun linkRanges(text: String, taken: List<IntRange> = emptyList()): List<Pair<IntRange, String>> =
        paths(text).filter { (_, range) -> taken.none { it.first <= range.last && range.first <= it.last } }
            .mapNotNull { (path, range) -> url(path)?.let { range to it } }

    /** Turns file paths in rendered text into links; existing links stay as they are. */
    fun linked(text: AnnotatedString): AnnotatedString {
        val taken = text.getStringAnnotations(TAG, 0, text.length).map { it.start until it.end }
        val ranges = linkRanges(text.text, taken)
        if (ranges.isEmpty()) return text
        return AnnotatedString.Builder(text).apply {
            ranges.forEach { (range, url) ->
                addStringAnnotation(TAG, url, range.first, range.last + 1)
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), range.first, range.last + 1)
            }
        }.toAnnotatedString()
    }

    private const val PATH_ALLOWED = "-._~!$&'()*+,;=@/"

    fun url(path: String): String? {
        val out = StringBuilder("$SCHEME:")
        for (byte in path.toByteArray(Charsets.UTF_8)) {
            val char = (byte.toInt() and 0xff).toChar()
            if (byte >= 0 && (char.isLetterOrDigit() && char.code < 128 || char in PATH_ALLOWED)) out.append(char)
            else out.append('%').append(String.format("%02X", byte.toInt() and 0xff))
        }
        return out.toString()
    }

    /** The file a tapped link points to, or null for web and app links. */
    fun path(url: String): String? {
        var value = url
        val scheme = schemePattern.find(url)?.groupValues?.get(1)
        when {
            scheme == SCHEME -> value = value.drop(SCHEME.length + 1)
            // ChatGPT models name files they made as `sandbox:/mnt/data/a.pdf`.
            scheme.equals("file", ignoreCase = true) || scheme.equals("sandbox", ignoreCase = true) -> {
                var rest = value.substringAfter(':')
                if (rest.startsWith("//")) { rest = rest.drop(2); rest = rest.substring(rest.indexOf('/').takeIf { it >= 0 } ?: rest.length) }
                value = rest
            }
            // `main.rs:12` parses as a URL whose scheme is the file name.
            scheme != null && '.' !in scheme -> return null
        }
        value = value.substringBefore('#')
        value = value.replace(lineSuffix, "")
        val decoded = percentDecoded(value)?.takeIf { it.isNotEmpty() } ?: return null
        if (scheme == null && '/' !in decoded && paths(decoded).isEmpty()) return null
        return if (decoded.startsWith("./")) decoded.drop(2) else decoded
    }

    /** "…/media/a.png, and next to it b.png": a relative name may belong to the folder of an absolute path. */
    fun file(path: String, message: String): LinkedFile {
        if (path.startsWith("/") || path.startsWith("~/")) return LinkedFile(listOf(path))
        val neighbour = paths(message).firstOrNull { it.first.startsWith("/") }?.first ?: return LinkedFile(listOf(path))
        val sibling = neighbour.substringBeforeLast('/') + "/" + path
        return LinkedFile(if ('/' in path) listOf(path, sibling) else listOf(sibling, path))
    }

    private fun extension(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

    /** Files shown as pictures or documents rather than as source text. */
    fun isDocument(path: String) = extension(path) in documents
    fun isImage(path: String) = extension(path) in images
    fun isPdf(path: String) = extension(path) == "pdf"

    fun failureText(error: Throwable): String {
        val code = (error as? GatewayException)?.code ?: return error.message ?: "Файл не открылся."
        return when (code) {
            "FILE_UNAVAILABLE" -> "Файла нет на компьютере с проектом, либо у Zed нет прав на его чтение."
            "FILE_TOO_LARGE" -> "Файл больше 25 МБ."
            "UNSUPPORTED_FILE", "UNSUPPORTED_CAPABILITY", "INVALID_REQUEST" ->
                "Zed не отдал этот файл ($code). Проверьте, что на компьютере обновлена сборка ZLink и открыт доступ к файлам проекта."
            "PROJECT_NOT_OPEN" -> "Проект не открыт в Zed."
            else -> error.message ?: code
        }
    }

    private fun percentDecoded(value: String): String? {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%') {
                val hex = value.substring(index + 1, minOf(index + 3, value.length))
                if (hex.length != 2) return null
                out.write(hex.toIntOrNull(16) ?: return null)
                index += 3
            } else {
                out.write(char.toString().toByteArray(Charsets.UTF_8))
                index++
            }
        }
        val bytes = out.toByteArray()
        val decoder = Charsets.UTF_8.newDecoder()
        return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
    }
}
