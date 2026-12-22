package social.tbone.media

/**
 * What kind of file a blob is, for the gallery's icon and type sorting.
 *
 * Pure Kotlin on purpose: the MEDIA tab's file-manager behaviour (icons, type
 * sorting, "is this an image I can thumbnail?") is unit-tested without Android.
 */
enum class FileCategory(
    /** Short mono-caps label shown under the glyph, e.g. "PDF". */
    val label: String,
) {
    IMAGE("IMG"),
    VIDEO("VID"),
    AUDIO("AUD"),
    PDF("PDF"),
    TEXT("TXT"),
    CODE("SRC"),
    ARCHIVE("ZIP"),
    DOCUMENT("DOC"),
    SPREADSHEET("SHEET"),
    PRESENTATION("SLIDES"),
    APK("APK"),
    FONT("FONT"),
    DATA("DATA"),
    GENERIC("FILE"),
}

object FileKinds {

    /** Fallback MIME for bytes we cannot identify — Blossom stores them fine. */
    const val OCTET_STREAM = "application/octet-stream"

    private val archives = setOf(
        "zip", "rar", "7z", "tar", "gz", "gzip", "bz2", "xz", "zst", "tgz", "tbz2", "iso",
    )
    private val documents = mapOf(
        "pdf" to FileCategory.PDF,
        "doc" to FileCategory.DOCUMENT,
        "docx" to FileCategory.DOCUMENT,
        "odt" to FileCategory.DOCUMENT,
        "rtf" to FileCategory.DOCUMENT,
        "pages" to FileCategory.DOCUMENT,
        "epub" to FileCategory.DOCUMENT,
        "xls" to FileCategory.SPREADSHEET,
        "xlsx" to FileCategory.SPREADSHEET,
        "ods" to FileCategory.SPREADSHEET,
        "csv" to FileCategory.SPREADSHEET,
        "numbers" to FileCategory.SPREADSHEET,
        "ppt" to FileCategory.PRESENTATION,
        "pptx" to FileCategory.PRESENTATION,
        "odp" to FileCategory.PRESENTATION,
        "key" to FileCategory.PRESENTATION,
    )
    private val code = setOf(
        "kt", "kts", "java", "js", "mjs", "ts", "tsx", "jsx", "py", "rb", "go", "rs", "c",
        "h", "cpp", "hpp", "cs", "swift", "sh", "bash", "zsh", "fish", "sql", "html", "htm",
        "css", "scss", "sass", "less", "xml", "yaml", "yml", "toml", "ini", "cfg", "gradle",
        "properties", "patch", "diff", "lua", "php", "pl", "r", "dart", "ex", "exs", "zig",
    )
    private val data = setOf("json", "jsonl", "ndjson", "sqlite", "db", "sqlite3", "parquet", "proto", "graphql")
    private val text = setOf("txt", "md", "markdown", "log", "nfo", "srt", "vtt", "text", "org")
    private val fonts = setOf("ttf", "otf", "woff", "woff2", "ttc")
    private val images = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "tif", "tiff",
        "svg", "ico", "jxl",
    )
    private val videos = setOf(
        "mp4", "webm", "mov", "m4v", "mkv", "avi", "3gp", "3g2", "ogv", "mpeg", "mpg", "ts",
        "flv", "wmv", "mxf",
    )
    private val audios = setOf(
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac", "weba", "amr", "wma", "aiff",
        "aif", "mid", "midi", "mka", "caf",
    )

    /** Bare, lower-case extension of [name] ("" when there is none). */
    fun extensionOf(name: String?): String {
        val base = name?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
        if (base.isEmpty() || !base.contains('.')) return ""
        return base.substringAfterLast('.').lowercase()
    }

    /**
     * Classifies a blob. [mime] decides when it is specific enough; otherwise the
     * extension in [name] is used, so a server that stored
     * `application/octet-stream` still sorts and renders as the right file type.
     */
    fun categoryOf(mime: String?, name: String?): FileCategory {
        val type = mime?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        val ext = extensionOf(name)

        when {
            type.startsWith("image/") -> return FileCategory.IMAGE
            type.startsWith("video/") -> return FileCategory.VIDEO
            type.startsWith("audio/") -> return FileCategory.AUDIO
            type.startsWith("font/") || type.contains("font") -> return FileCategory.FONT
            type == "application/pdf" -> return FileCategory.PDF
            type == "application/vnd.android.package-archive" -> return FileCategory.APK
            type == "application/zip" || type == "application/x-zip-compressed" ||
                type == "application/x-tar" || type == "application/gzip" ||
                type == "application/x-7z-compressed" || type == "application/x-rar-compressed" ||
                type == "application/x-bzip2" || type == "application/x-xz" ||
                type == "application/zstd" -> return FileCategory.ARCHIVE
            type.startsWith("text/") -> {
                // text/x-python, text/html, text/css… are source, not prose.
                return if (ext in code || type.startsWith("text/x-")) FileCategory.CODE else FileCategory.TEXT
            }
            type.contains("wordprocessingml") || type.contains("opendocument.text") ||
                type.contains("msword") || type == "application/rtf" ||
                type == "application/epub+zip" -> return FileCategory.DOCUMENT
            type.contains("spreadsheetml") || type.contains("opendocument.spreadsheet") ||
                type.contains("ms-excel") -> return FileCategory.SPREADSHEET
            type.contains("presentationml") || type.contains("opendocument.presentation") ||
                type.contains("ms-powerpoint") -> return FileCategory.PRESENTATION
            type == "application/json" || type == "application/ld+json" ||
                type == "application/xml" || type == "application/x-sqlite3" ||
                type == "application/vnd.sqlite3" -> return FileCategory.DATA
        }

        return when (ext) {
            in images -> FileCategory.IMAGE
            in videos -> FileCategory.VIDEO
            in audios -> FileCategory.AUDIO
            in archives -> FileCategory.ARCHIVE
            in code -> FileCategory.CODE
            in data -> FileCategory.DATA
            in text -> FileCategory.TEXT
            in fonts -> FileCategory.FONT
            "apk", "aab", "apks", "xapk" -> FileCategory.APK
            else -> documents[ext] ?: FileCategory.GENERIC
        }
    }

    /**
     * True when the gallery should try to render a thumbnail: only raster images
     * Coil can decode (SVG/ICO would need a different pipeline).
     */
    fun isThumbnailable(mime: String?, name: String?): Boolean {
        val type = mime?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        if (type.startsWith("image/")) {
            return type !in setOf("image/svg+xml", "image/x-icon", "image/vnd.microsoft.icon")
        }
        return extensionOf(name) in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    }

    /**
     * A usable MIME for [name] when the source could not tell us one. Blossom
     * servers validate `Content-Type`, so this never returns a blank string.
     */
    fun mimeFor(mime: String?, name: String?): String {
        val declared = mime?.trim().orEmpty()
        if (declared.isNotEmpty() && declared.contains('/')) return declared
        return when (extensionOf(name)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "svg" -> "image/svg+xml"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/x-rar-compressed"
            "tar" -> "application/x-tar"
            "txt", "md", "log" -> "text/plain"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "apk" -> "application/vnd.android.package-archive"
            "epub" -> "application/epub+zip"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> OCTET_STREAM
        }
    }
}
