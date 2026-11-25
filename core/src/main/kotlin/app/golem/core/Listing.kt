package app.golem.core

/** One entry of an Apache autoindex page. [sizeBytes] is approximate ("2.0M" → 2 097 152). */
data class DirEntry(
    val name: String,
    val isDir: Boolean,
    val modified: String?,
    val sizeBytes: Long?,
) {
    val kind: FileKind get() = if (isDir) FileKind.DIRECTORY else FileKind.of(name, sizeBytes)
}

object Listing {
    // <a href="Bt.csv">Bt.csv</a></td><td align="right">2026-11-25 16:48  </td><td align="right">2.0M</td>
    private val ROW = Regex(
        """<a href="([^"?]+)">[^<]*</a>\s*</td>\s*<td[^>]*>([^<]*)</td>\s*<td[^>]*>([^<]*)</td>""",
    )

    /**
     * Parses an Apache "Index of" page. Returns null if [html] isn't one (e.g. a folder that
     * serves its own index.html). Skips the parent-directory link and sort links.
     */
    fun parse(html: String): List<DirEntry>? {
        if (!html.contains("<title>Index of ")) return null
        return ROW.findAll(html).mapNotNull { m ->
            val href = m.groupValues[1]
            if (href.startsWith("/") || href.startsWith("..") || href.contains("://")) return@mapNotNull null
            val isDir = href.endsWith("/")
            val name = decode(href.removeSuffix("/"))
            if (name.isEmpty()) return@mapNotNull null
            DirEntry(
                name = name,
                isDir = isDir,
                modified = m.groupValues[2].replace("&nbsp;", "").trim().ifEmpty { null },
                sizeBytes = if (isDir) null else sizeToBytes(m.groupValues[3]),
            )
        }.toList()
    }

    /** "5" → 5, "6.5K" → 6656, "2.0M" → 2097152, "-" → null. */
    fun sizeToBytes(text: String): Long? {
        val t = text.replace("&nbsp;", "").trim()
        if (t.isEmpty() || t == "-") return null
        val mult = when (t.last().uppercaseChar()) {
            'K' -> 1L shl 10
            'M' -> 1L shl 20
            'G' -> 1L shl 30
            'T' -> 1L shl 40
            else -> 1L
        }
        val num = if (mult == 1L) t else t.dropLast(1)
        return num.toDoubleOrNull()?.let { (it * mult).toLong() }
    }

    private fun decode(s: String): String = try {
        java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (e: IllegalArgumentException) {
        s
    }
}

/** How the app presents a file. */
enum class FileKind {
    DIRECTORY,
    /** A single value: an extension-less file of a few bytes, e.g. Results/Ip_max. */
    SCALAR,
    /** Time series / table. */
    CSV,
    LOG,
    TEXT,
    JSON,
    NOTEBOOK,
    HTML,
    IMAGE,
    PDF,
    VIDEO,
    BINARY;

    companion object {
        private const val SCALAR_MAX_BYTES = 64

        fun of(name: String, sizeBytes: Long? = null): FileKind {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "" -> if (sizeBytes != null && sizeBytes <= SCALAR_MAX_BYTES) SCALAR else TEXT
                "csv", "tsv" -> CSV
                "log" -> LOG
                "txt", "md", "sh", "py", "setup", "include", "yaml", "yml", "ini", "cfg", "conf", "tex" -> TEXT
                "json" -> JSON
                "ipynb" -> NOTEBOOK
                "html", "htm" -> HTML
                "png", "jpg", "jpeg", "gif", "svg", "bmp", "webp" -> IMAGE
                "pdf" -> PDF
                "mp4", "avi", "mkv", "webm", "mov" -> VIDEO
                else -> BINARY
            }
        }
    }

    /** Readable inline as plain text. */
    val isText: Boolean get() = this == SCALAR || this == LOG || this == TEXT || this == JSON || this == CSV
}

private val ANSI = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

/** Removes terminal colour codes (Jupyter tracebacks are full of them). */
fun stripAnsi(s: String): String = ANSI.replace(s, "")
