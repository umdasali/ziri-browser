package com.ziribrowser

import com.ziribrowser.download.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SniffMimeTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun s(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    @Test fun recognisesCommonTypes() {
        assertEquals("image/png", FileUtils.sniffMime(b(0x89) + s("PNG\r\n")))
        assertEquals("image/jpeg", FileUtils.sniffMime(b(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("image/gif", FileUtils.sniffMime(s("GIF89a")))
        assertEquals("image/webp", FileUtils.sniffMime(s("RIFF") + b(0, 0, 0, 0) + s("WEBP")))
        assertEquals("video/mp4", FileUtils.sniffMime(b(0, 0, 0, 0x18) + s("ftypmp42")))
        assertEquals("image/heic", FileUtils.sniffMime(b(0, 0, 0, 0x18) + s("ftypheic")))
        assertEquals("video/webm", FileUtils.sniffMime(b(0x1A, 0x45, 0xDF, 0xA3)))
        assertEquals("application/pdf", FileUtils.sniffMime(s("%PDF-1.7")))
    }

    @Test fun unknownIsNull() {
        assertNull(FileUtils.sniffMime(s("hello world")))
        assertNull(FileUtils.sniffMime(ByteArray(0)))
    }

    @Test fun vagueTypes() {
        assertTrue(FileUtils.isVagueMime(null))
        assertTrue(FileUtils.isVagueMime(""))
        assertTrue(FileUtils.isVagueMime("application/octet-stream; charset=x"))
        assertFalse(FileUtils.isVagueMime("image/png"))
    }
}
