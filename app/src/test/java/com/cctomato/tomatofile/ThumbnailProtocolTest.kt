package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.thumb.ThumbnailManifestItem
import com.cctomato.tomatofile.data.thumb.ThumbnailProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailProtocolTest {

    @Test
    fun pathsHashNormalizedDirectory() {
        assertEquals(
            ThumbnailProtocol.manifestPath("/相册/2024"),
            ThumbnailProtocol.manifestPath("/相册/2024/")
        )
        assertEquals(
            ThumbnailProtocol.manifestPath("/Photos"),
            ThumbnailProtocol.manifestPath("Photos")
        )

        val hash = ThumbnailProtocol.directoryKey("/Photos")
        // Locked so the future server-side generator hashes the exact same normalized path.
        assertEquals("00e474bd8bd7deaff27bf0cb49698785c33d963ac3708a975ad8e6db12b98259", hash)
        assertEquals(
            "8a5edab282632443219e051e4ade2d1d5bbc671c781051bf1437897cbdfea0f1",
            ThumbnailProtocol.directoryKey("/")
        )
        assertEquals("/.tomato-thumbs/$hash/index.json", ThumbnailProtocol.manifestPath("/Photos"))
        assertEquals(
            "/.tomato-thumbs/$hash/thumb.jpg",
            ThumbnailProtocol.thumbnailPath("/Photos", "thumb.jpg")
        )
        assertTrue(ThumbnailProtocol.manifestPath("/").startsWith("/.tomato-thumbs/"))
        assertTrue(ThumbnailProtocol.manifestPath("/").endsWith("/index.json"))
    }

    @Test
    fun thumbnailPathRejectsUnsafeNames() {
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", "../evil.jpg"))
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", "nested/evil.jpg"))
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", "nested\\evil.jpg"))
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", ".."))
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", "."))
        assertNull(ThumbnailProtocol.thumbnailPath("/Photos", "   "))
        assertNotNull(ThumbnailProtocol.thumbnailPath("/Photos", "abc123.jpg"))
    }

    @Test
    fun detectsReservedRootDirectory() {
        assertTrue(ThumbnailProtocol.isReservedPath("/.tomato-thumbs"))
        assertTrue(ThumbnailProtocol.isReservedPath("/.tomato-thumbs/abc/index.json"))
        assertFalse(ThumbnailProtocol.isReservedPath("/.tomato-thumbs-other"))
        assertFalse(ThumbnailProtocol.isReservedPath("/Photos/.tomato-thumbs"))
        assertFalse(ThumbnailProtocol.isReservedPath("/Photos/a.jpg"))
    }

    @Test
    fun serverThumbnailsAreEnabledForWebDavOnly() {
        assertTrue(ThumbnailProtocol.supports(SourceType.WEBDAV))
        assertFalse(ThumbnailProtocol.supports(SourceType.LOCAL))
        assertFalse(ThumbnailProtocol.supports(SourceType.SMB))
        assertFalse(ThumbnailProtocol.supports(SourceType.FTP))
    }

    @Test
    fun parsesManifestAndDropsUnsafeOrIncompleteItems() {
        val json = """
            {
              "version": 1,
              "items": {
                "a.jpg": {"size": 100, "mtime": 1700000000, "thumb": "a-hash.jpg", "w": 320, "h": 240},
                "unsafe.jpg": {"size": 100, "mtime": 1700000000, "thumb": "../evil.jpg"},
                "missing.jpg": {"size": 100, "thumb": "missing-hash.jpg"},
                "no-thumb.jpg": {"size": 100, "mtime": 1700000000}
              }
            }
        """.trimIndent()
        val manifest = ThumbnailProtocol.parseManifest(json)
        assertNotNull(manifest)
        assertEquals(1, manifest!!.items.size)
        val item = manifest.items.getValue("a.jpg")
        assertEquals(100L, item.size)
        assertEquals(1700000000L, item.mtime)
        assertEquals("a-hash.jpg", item.thumb)
        assertEquals(320, item.w)
        assertEquals(240, item.h)
    }

    @Test
    fun rejectsMalformedAndUnsupportedManifests() {
        assertNull(ThumbnailProtocol.parseManifest("not json"))
        assertNull(ThumbnailProtocol.parseManifest("{}"))
        assertNull(ThumbnailProtocol.parseManifest("""{"version":2,"items":{}}"""))
        assertNull(ThumbnailProtocol.parseManifest("""{"version":1,"items":null}"""))
        val empty = ThumbnailProtocol.parseManifest("""{"version":1,"items":{}}""")
        assertNotNull(empty)
        assertTrue(empty!!.items.isEmpty())
    }

    @Test
    fun itemMatchesEntryBySizeAndSecondPrecisionMtime() {
        val item = ThumbnailManifestItem(
            size = 100L,
            mtime = 1700000000L,
            thumb = "a.jpg",
            w = 320,
            h = 240
        )
        val entry = FileEntry(
            name = "a.jpg",
            path = "/a.jpg",
            isDirectory = false,
            size = 100L,
            lastModified = 1700000000999L
        )

        assertTrue(item.matches(entry))
        assertFalse(item.matches(entry.copy(size = 101L)))
        assertFalse(item.matches(entry.copy(lastModified = 1700000001000L)))
        assertFalse(item.matches(entry.copy(lastModified = 0L)))
        // Servers that omit getcontentlength report size 0; the mtime match is still enough.
        assertTrue(item.matches(entry.copy(size = 0L)))
    }
}
