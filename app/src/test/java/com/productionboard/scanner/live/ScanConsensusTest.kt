package com.productionboard.scanner.live

import org.junit.Assert.*
import org.junit.Test

class ScanConsensusTest {
    @Test fun threeConsecutiveReadingsRequired() {
        val c = ScanConsensus()
        assertNull(c.observe("12345", 90f, "AEP"))
        assertNull(c.observe("12345", 90f, "AEP"))
        assertEquals("12345", c.observe("12345", 90f, "AEP"))
    }
    @Test fun lowConfidenceAndInvalidFormatReset() {
        val c = ScanConsensus()
        c.observe("12345", 90f, "AEP")
        c.observe("12345", 90f, "AEP")
        assertNull(c.observe("12345", 40f, "AEP"))
        assertNull(c.observe("12345", 90f, "AEP"))
        assertNull(c.observe("1234", 95f, "AEP"))
        assertNull(c.observe("12345", 90f, "AEP"))
        assertNull(c.observe("12345", 90f, "AEP"))
        assertEquals("12345", c.observe("12345", 90f, "AEP"))
    }
    @Test fun customerAndNumberChangesResetConsensus() {
        val c = ScanConsensus()
        repeat(2) { assertNull(c.observe("12345", 90f, "AEP")) }
        assertNull(c.observe("12345", 90f, "ITC"))
        assertNull(c.observe("12346", 90f, "ITC"))
        assertNull(c.observe("12346", 90f, "ITC"))
        assertEquals("12346", c.observe("12346", 90f, "ITC"))
    }
    @Test fun rejectMultiLineNoise() {
        val c = ScanConsensus()
        repeat(5) { assertNull(c.observe("12\n345", 99f, "AEP")) }
        repeat(5) { assertNull(c.observe("25233\n7 1 3 1 1\n55432", 23f, "AEP")) }
        assertNull(c.observe("25233", 90f, "AEP"))
        assertNull(c.observe("25233", 90f, "AEP"))
        assertEquals("25233", c.observe("25233", 90f, "AEP"))
    }
    @Test fun consecutiveMagnetsDoNotRequireNewSession() {
        val c=ScanConsensus()
        val accepted=mutableListOf<String>()
        for(number in listOf("12345","23456","34567")) {
            repeat(3) { c.observe(number,90f,"AEP")?.let { accepted.add(it); c.reset() } }
        }
        assertEquals(listOf("12345","23456","34567"),accepted)
    }
    @Test fun exactFiveDigitsOnly() {
        assertTrue(validJobNumber("01234"))
        listOf("", "1234", "123456", "12A45", "1234 ").forEach { assertFalse(validJobNumber(it)) }
    }
}
