package com.ziribrowser

import com.ziribrowser.tor.Bridges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgesTest {
    private val fp = "0123456789abcdef0123456789abcdef01234567"

    @Test fun acceptsPlainBridges() {
        assertEquals(listOf("203.0.113.5:443"), Bridges.parse("203.0.113.5:443"))
        assertEquals(listOf("203.0.113.5:443 ${fp.uppercase()}"), Bridges.parse("Bridge  203.0.113.5:443   $fp "))
        assertEquals(listOf("[2001:db8::1]:9001"), Bridges.parse("[2001:db8::1]:9001"))
    }

    @Test fun skipsBlankLinesAndDuplicates() {
        assertEquals(listOf("1.2.3.4:80"), Bridges.parse("\n1.2.3.4:80\n\n 1.2.3.4:80 \n"))
        assertEquals(emptyList<String>(), Bridges.parse("  \n "))
    }

    @Test fun rejectsEverythingElse() {
        assertNull(Bridges.parse("obfs4 1.2.3.4:443 $fp cert=abc iat-mode=0"))
        assertNull(Bridges.parse("1.2.3.4:99999"))
        assertNull(Bridges.parse("1.2.3.4:0"))
        assertNull(Bridges.parse("300.1.1.1:443"))
        assertNull(Bridges.parse("1.2.3.4"))
        assertNull(Bridges.parse("1.2.3.4:443 abc"))
        assertNull(Bridges.parse("1.2.3.4:443\nControlPort 9051"))
        assertNull(Bridges.parse("1.2.3.4:443 $fp extra=1"))
    }
}
