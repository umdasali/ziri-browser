package com.ziribrowser.download

import com.ziribrowser.R
import com.ziribrowser.ziriString
import java.util.Locale

enum class Category(@androidx.annotation.StringRes val labelRes: Int, val folder: String) {
    DOCUMENTS(R.string.documents, "Documents"),
    IMAGES(R.string.images, "Images"),
    VIDEOS(R.string.videos, "Videos"),
    AUDIO(R.string.audio, "Audio"),
    ARCHIVES(R.string.archives, "Archives"),
    APPS(R.string.applications, "Apps"),
    OTHERS(R.string.others, "Others");

    /** Translated name for display; the on-disk [folder] never changes with the language. */
    val label: String get() = ziriString(labelRes)
}

object FileUtils {
    private val byExt: Map<String, Category> = buildMap {
        listOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "epub", "rtf", "odt").forEach { put(it, Category.DOCUMENTS) }
        listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg").forEach { put(it, Category.IMAGES) }
        listOf("mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "3g2", "ts", "m2ts", "mts", "flv", "f4v", "wmv", "asf", "mpg", "mpeg", "mpe", "ogv", "vob", "divx", "rm", "rmvb").forEach { put(it, Category.VIDEOS) }
        listOf("mp3", "wav", "m4a", "ogg", "oga", "opus", "flac", "aac", "wma", "mka", "amr", "aiff", "aif", "mid", "midi", "ac3", "weba").forEach { put(it, Category.AUDIO) }
        listOf("zip", "rar", "7z", "gz", "tar", "bz2").forEach { put(it, Category.ARCHIVES) }
        put("apk", Category.APPS)
    }

    /** File types that must never be opened without an explicit warning. */
    private val dangerous = setOf("apk", "exe", "bat", "cmd", "sh", "msi", "jar", "js", "vbs", "scr", "com", "dex", "xapk", "apks", "apkm", "ps1", "lnk", "pkg", "dmg", "app", "hta", "reg", "so")

    /** The name offered for a file the page built itself (no address to take a name from). */
    fun localName(contentDisposition: String?, mime: String?, title: String?): String {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        var name = sanitizeFilename(android.webkit.URLUtil.guessFileName("https://localhost/download", contentDisposition, m.ifEmpty { null }))
        if (!title.isNullOrBlank()) {
            val ext = extOf(name).ifEmpty { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m).orEmpty() }
            name = takeBytes(sanitizeFilename(title, "download", urlEncoded = false), 120) + if (ext.isNotEmpty()) ".$ext" else ""
        }
        return name
    }

    /** True when a type says nothing useful about the file. */
    fun isVagueMime(m: String?): Boolean {
        val t = m?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return t.isEmpty() || t == "application/octet-stream" || t == "binary/octet-stream" || t == "application/force-download" || t == "*/*"
    }

    /** Recognises common file types from their first bytes; null when unsure. */
    fun sniffMime(b: ByteArray): String? {
        fun at(i: Int, s: String) = b.size >= i + s.length && s.indices.all { b[i + it].toInt() and 0xFF == s[it].code }
        fun u(i: Int) = if (b.size > i) b[i].toInt() and 0xFF else -1
        return when {
            u(0) == 0x89 && at(1, "PNG") -> "image/png"
            u(0) == 0xFF && u(1) == 0xD8 && u(2) == 0xFF -> "image/jpeg"
            at(0, "GIF8") -> "image/gif"
            at(0, "RIFF") && at(8, "WEBP") -> "image/webp"
            at(0, "RIFF") && at(8, "AVI ") -> "video/x-msvideo"
            at(0, "RIFF") && at(8, "WAVE") -> "audio/wav"
            at(0, "BM") && b.size > 14 -> "image/bmp"
            at(4, "ftyp") -> when {
                at(8, "heic") || at(8, "heix") || at(8, "mif1") -> "image/heic"
                at(8, "avif") -> "image/avif"
                at(8, "M4A ") -> "audio/mp4"
                at(8, "qt  ") -> "video/quicktime"
                at(8, "3gp") -> "video/3gpp"
                else -> "video/mp4"
            }
            u(0) == 0x1A && u(1) == 0x45 && u(2) == 0xDF && u(3) == 0xA3 -> "video/webm"
            at(0, "%PDF") -> "application/pdf"
            at(0, "ID3") || (u(0) == 0xFF && (u(1) and 0xE0) == 0xE0) -> "audio/mpeg"
            at(0, "OggS") -> "audio/ogg"
            at(0, "fLaC") -> "audio/flac"
            at(0, "PK") && u(2) == 3 && u(3) == 4 -> "application/zip"
            else -> null
        }
    }

    fun extOf(name: String): String {
        val i = name.lastIndexOf('.')
        return if (i > 0 && i < name.length - 1) name.substring(i + 1).lowercase(Locale.ROOT) else ""
    }

    /** True for videos, audio, pictures and PDFs, which Ziri opens in its own viewer. */
    fun isViewableInApp(category: String, mime: String, name: String): Boolean =
        category == Category.VIDEOS.name || category == Category.AUDIO.name || category == Category.IMAGES.name ||
            mime == "application/pdf" || extOf(name) == "pdf"

    fun isDangerous(name: String, mime: String = "") =
        extOf(name) in dangerous || mime.lowercase(Locale.ROOT).let {
            it == "application/vnd.android.package-archive" || it == "application/x-msdownload" || it == "application/x-sh" || it == "application/java-archive"
        }

    /**
     * The type to hand to a player or another app. Servers often label videos "application/octet-stream" (or nothing), and other apps
     * then refuse them ("unable to play application/octet-stream"); for those the file name's extension gives the real type.
     */
    fun effectiveMime(name: String, mime: String): String {
        val m = mime.lowercase(Locale.ROOT)
        if (m.isNotEmpty() && m != "application/octet-stream" && m != "binary/octet-stream" && m != "application/force-download" && m != "application/x-download") return mime
        val ext = extOf(name)
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return when (byExt[ext]) {
            Category.VIDEOS -> "video/*"
            Category.AUDIO -> "audio/*"
            Category.IMAGES -> "image/*"
            else -> mime.ifEmpty { "application/octet-stream" }
        }
    }

    fun categoryOf(name: String, mime: String): Category {
        // ".ts" is a transport-stream video far more often than TypeScript, but the type the server gave still decides when it says "text".
        if (extOf(name) == "ts") return mime.lowercase(Locale.ROOT).let { if (it.startsWith("text/") || it.contains("typescript")) Category.DOCUMENTS else Category.VIDEOS }
        byExt[extOf(name)]?.let { return it }
        val m = mime.lowercase(Locale.ROOT)
        return when {
            m.startsWith("image/") -> Category.IMAGES
            m.startsWith("video/") -> Category.VIDEOS
            m.startsWith("audio/") -> Category.AUDIO
            m == "application/pdf" || m.startsWith("text/") -> Category.DOCUMENTS
            m.contains("zip") || m.contains("compressed") -> Category.ARCHIVES
            m == "application/vnd.android.package-archive" -> Category.APPS
            else -> Category.OTHERS
        }
    }

    /** Makes a server- or user-supplied name safe as a single path segment (no traversal, no control chars). */
    fun sanitizeFilename(raw: String, fallback: String = "download", urlEncoded: Boolean = true): String {
        // A name taken from an address may be percent-encoded; a name the person typed (or a page title) is taken as it is ("50%20off" stays).
        var n = if (urlEncoded) runCatching { java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw) else raw
        n = n.replace(Regex("[\\u0000-\\u001f\\u007f]"), "")
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\.{2,}"), ".")
            .trim().trimStart('.').trimEnd('.', ' ')
        if (n.isEmpty()) return fallback
        // File systems allow 255 *bytes*, and one CJK / Arabic / emoji character is 2-4 of them; keep well under, and never split a character.
        if (n.toByteArray(Charsets.UTF_8).size > 120) {
            val e = extOf(n).take(12)
            val room = 120 - if (e.isEmpty()) 0 else e.toByteArray(Charsets.UTF_8).size + 1
            n = takeBytes(n.substringBeforeLast('.', n), room) + if (e.isEmpty()) "" else ".$e"
        }
        // Bidi controls could make "invoice.exe" display as "invoice.txt"-style spoofs.
        n = n.replace(Regex("[\\u202a-\\u202e\\u2066-\\u2069]"), "")
        return n.ifEmpty { fallback }
    }

    /** The longest start of [s] that fits in [max] UTF-8 bytes without cutting a character (or a surrogate pair) in half. */
    fun takeBytes(s: String, max: Int): String {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val size = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (bytes + size > max) break
            bytes += size
            i += Character.charCount(cp)
        }
        return s.substring(0, i)
    }

    /** A short, readable file type for a list row: "MP4", "PDF", "DAT" (the extension), else the part of the type after the slash; never "application/octet-stream". */
    fun typeLabel(name: String, mime: String): String {
        val ext = extOf(name)
        if (ext.isNotEmpty() && ext.length <= 5) return ext.uppercase(Locale.ROOT)
        val sub = mime.substringAfter('/', "").substringBefore(';').removePrefix("x-")
        return if (sub.isEmpty() || sub == "octet-stream") "" else sub.uppercase(Locale.ROOT)
    }

    fun formatBytes(n: Long): String {
        if (n < 0) return "—"
        if (n < 1024) return "$n B"
        val units = listOf("KB", "MB", "GB", "TB")
        var v = n / 1024.0
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i])
    }

    fun formatSpeed(bps: Long) = if (bps > 0) "${formatBytes(bps)}/s" else ""

    fun formatEta(seconds: Long): String = when {
        seconds <= 0 -> ""
        seconds < 60 -> "${seconds}s left"
        seconds < 3600 -> "${(seconds + 59) / 60}m left"
        else -> "${seconds / 3600}h ${(seconds % 3600 + 59) / 60}m left"
    }
}
