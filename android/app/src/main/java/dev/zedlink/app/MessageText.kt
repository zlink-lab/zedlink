package dev.zedlink.app

import java.util.Locale

/** The text of `thread.send` as desktop Zed accepts it. */
object MessageText {
    const val LONG_CAPABILITY = "thread.send.text_32k"
    const val ATTACHMENTS_ONLY_CAPABILITY = "thread.send.attachments_only"
    const val FILE_NAME = "message.md"

    /** Bytes, not characters: a Cyrillic letter takes two. */
    fun maxBytes(capabilities: Set<String>): Int = if (LONG_CAPABILITY in capabilities) 32 * 1024 else 3000

    fun fits(text: String, capabilities: Set<String>): Boolean =
        text.toByteArray(Charsets.UTF_8).size <= maxBytes(capabilities)

    fun tooLongMessage(text: String, capabilities: Set<String>): String {
        fun kib(bytes: Int) = String.format(Locale.ROOT, "%.1f", bytes / 1024.0)
        return "Текст длиннее, чем принимает Zed: ${kib(text.toByteArray(Charsets.UTF_8).size)} КБ из " +
            "${kib(maxBytes(capabilities))} КБ (кириллица — 2 байта на букву)."
    }

    /** Zed before zlink.16 refuses a message without text, so attachments alone go with their names. */
    fun text(text: String, attachmentNames: List<String>, capabilities: Set<String>): String =
        if (text.isEmpty() && attachmentNames.isNotEmpty() && ATTACHMENTS_ONLY_CAPABILITY !in capabilities)
            "Вложения: " + attachmentNames.joinToString(", ")
        else text

    /** Why Zed refused a `thread.send` for good: the same request would be refused again. */
    fun refusal(code: String?): String? = when (code) {
        "INVALID_REQUEST" -> "Zed не принял сообщение (INVALID_REQUEST): пустой текст или слишком длинный. Черновик сохранён."
        "FILE_TOO_LARGE" -> "Zed не принял вложение: файл слишком большой (FILE_TOO_LARGE). Черновик сохранён."
        "UNSUPPORTED_FILE" -> "Zed не принял вложение: такой тип файла не поддерживается (UNSUPPORTED_FILE). Черновик сохранён."
        "FILE_UNAVAILABLE" -> "Zed не нашёл приложенный файл (FILE_UNAVAILABLE). Черновик сохранён."
        "UNSUPPORTED_CAPABILITY" -> "Эта команда недоступна в Zed (UNSUPPORTED_CAPABILITY). Черновик сохранён."
        "TURN_EXPIRED" -> "Ход агента уже завершился. Сообщение не отправлено; черновик сохранён."
        else -> null
    }
}
