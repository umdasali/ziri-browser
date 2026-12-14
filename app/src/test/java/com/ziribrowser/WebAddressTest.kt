package com.ziribrowser

import com.ziribrowser.browser.UrlUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebAddressTest {
    @Test fun acceptsAddresses() {
        assertEquals("https://example.com", UrlUtils.asWebAddress(" example.com "))
        assertEquals("https://example.com/start?x=1", UrlUtils.asWebAddress("https://example.com/start?x=1"))
        assertEquals("http://example.org", UrlUtils.asWebAddress("http://example.org"))
    }

    @Test fun rejectsEverythingElse() {
        assertNull(UrlUtils.asWebAddress(""))
        assertNull(UrlUtils.asWebAddress("two words"))
        assertNull(UrlUtils.asWebAddress("just text"))
        assertNull(UrlUtils.asWebAddress("javascript:alert(1)"))
        assertNull(UrlUtils.asWebAddress("file:///sdcard/x.html"))
        assertNull(UrlUtils.asWebAddress("https://"))
    }
}
