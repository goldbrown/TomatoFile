package com.cctomato.tomatofile.data.thumb

import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.SourceType
import com.google.gson.Gson
import java.security.MessageDigest

/**
 * Protocol for pre-generated server-side thumbnails consumed by TomatoFile.
 *
 * Layout under the WebDAV root (all paths source-relative):
 *
 *   /.tomato-thumbs/<sha256(normalized directory path)>/index.json
 *   /.tomato-thumbs/<directory hash>/<thumb file name>
 *
 * `index.json` format:
 *
 *   {"version":1,"items":{"IMG_0001.jpg":{"size":4123456,"mtime":1710000000,
 *   "thumb":"<hash>.jpg","w":320,"h":240}}}
 *
 * The directory hashed is normalized with a leading slash and no trailing slash (root is "/"),
 * encoded as UTF-8. `mtime` is the original file's modification time in epoch seconds, matching
 * WebDAV `getlastmodified` precision. `thumb` must be a plain file name (no path separators), and
 * the thumbnail image should fit within [TARGET_PX] pixels on its longer edge.
 *
 * The folder is hidden from directory listings by the app; server-side scripts must keep the
 * manifest and thumbnail files in sync when originals are added, changed, or removed.
 */
object ThumbnailProtocol {
    const val ROOT_DIR = ".tomato-thumbs"
    const val MANIFEST_NAME = "index.json"
    const val TARGET_PX = 320
    private const val VERSION = 1

    private val gson = Gson()

    fun supports(type: SourceType): Boolean = type == SourceType.WEBDAV

    fun directoryKey(directory: String): String =
        sha256Hex(FsPaths.normalize(directory))

    fun manifestPath(directory: String): String =
        "/$ROOT_DIR/${directoryKey(directory)}/$MANIFEST_NAME"

    fun thumbnailPath(directory: String, thumbName: String): String? {
        if (!isSafeThumbName(thumbName)) return null
        return "/$ROOT_DIR/${directoryKey(directory)}/$thumbName"
    }

    fun isReservedPath(path: String): Boolean =
        FsPaths.segments(path).firstOrNull() == ROOT_DIR

    fun isSafeThumbName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            !name.contains('/') && !name.contains('\\') && !name.contains('\u0000')

    fun parseManifest(json: String): ThumbnailManifest? = runCatching {
        val raw = gson.fromJson(json, RawManifest::class.java) ?: return null
        if (raw.version != VERSION) return null
        val rawItems = raw.items ?: return null
        val items = LinkedHashMap<String, ThumbnailManifestItem>()
        for ((name, candidate) in rawItems) {
            if (name.isBlank() || candidate == null) continue
            val thumb = candidate.thumb?.trim().orEmpty()
            if (!isSafeThumbName(thumb)) continue
            if (candidate.size < 0L || candidate.mtime <= 0L) continue
            items[name] = ThumbnailManifestItem(
                size = candidate.size,
                mtime = candidate.mtime,
                thumb = thumb,
                w = candidate.w,
                h = candidate.h
            )
        }
        ThumbnailManifest(version = VERSION, items = items)
    }.getOrNull()

    private class RawManifest {
        var version: Int = 0
        var items: Map<String, RawItem?>? = null
    }

    private class RawItem {
        var size: Long = 0L
        var mtime: Long = 0L
        var thumb: String? = null
        var w: Int = 0
        var h: Int = 0
    }
}

data class ThumbnailManifest(
    val version: Int,
    val items: Map<String, ThumbnailManifestItem>
)

data class ThumbnailManifestItem(
    val size: Long = 0L,
    val mtime: Long = 0L,
    val thumb: String = "",
    val w: Int = 0,
    val h: Int = 0
) {
    /** `mtime` is stored in epoch seconds; FileEntry.lastModified is epoch milliseconds. */
    fun matches(entry: FileEntry): Boolean {
        if (thumb.isBlank()) return false
        if (entry.lastModified <= 0L || mtime <= 0L) return false
        if (entry.lastModified / 1000L != mtime) return false
        if (entry.size > 0L && size != entry.size) return false
        return true
    }
}

fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
