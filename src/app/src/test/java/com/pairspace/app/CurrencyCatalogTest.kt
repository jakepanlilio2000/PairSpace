// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.CurrencyCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Catalogue contract: every ISO code resolves, minor units are sane, unknown codes degrade. */
class CurrencyCatalogTest {

    @Test
    fun `catalogue is comprehensive`() {
        val codes = CurrencyCatalog.codes()
        assertTrue("expected the full ISO set, got ${codes.size}", codes.size >= 170)
        assertEquals("codes must be unique", codes.size, codes.toSet().size)
        assertTrue("all codes are three uppercase letters", codes.all { it.length == 3 && it.all { c -> c in 'A'..'Z' } })
        assertTrue("catalogue is sorted", codes == codes.sorted())
    }

    @Test
    fun `major currencies carry symbol and minor units`() {
        assertEquals("$", CurrencyCatalog.symbol("USD"))
        assertEquals("€", CurrencyCatalog.symbol("EUR"))
        assertEquals("£", CurrencyCatalog.symbol("GBP"))
        assertEquals("¥", CurrencyCatalog.symbol("JPY"))
        assertEquals("₹", CurrencyCatalog.symbol("INR"))
        assertEquals(2, CurrencyCatalog.minorDigits("USD"))
        assertEquals(0, CurrencyCatalog.minorDigits("JPY"))
        assertEquals(3, CurrencyCatalog.minorDigits("BHD"))
        assertEquals(4, CurrencyCatalog.minorDigits("CLF"))
    }

    @Test
    fun `every row has sane minor digits and a name`() {
        for (row in CurrencyCatalog.all()) {
            assertTrue("${row.code} minor digits out of range", row.minorDigits in 0..4)
            assertTrue("${row.code} name missing", row.name.isNotBlank())
            assertTrue("${row.code} label missing", row.label.contains(row.code))
        }
    }

    @Test
    fun `normalize is case and space insensitive`() {
        assertEquals("USD", CurrencyCatalog.normalize(" usd "))
        assertEquals("EUR", CurrencyCatalog.normalize("eur"))
        assertEquals(2, CurrencyCatalog.minorDigits(" usd "))
        assertEquals("$", CurrencyCatalog.symbol("usd"))
    }

    @Test
    fun `unknown codes fall back safely`() {
        assertNull(CurrencyCatalog.of("ZZZ"))
        assertFalse(CurrencyCatalog.contains("ZZZ"))
        assertEquals(2, CurrencyCatalog.minorDigits("ZZZ"))
        assertEquals("ZZZ ", CurrencyCatalog.symbol("ZZZ"))
        assertEquals("ZZZ", CurrencyCatalog.name("ZZZ"))
    }

    @Test
    fun `search matches by code and by name`() {
        assertTrue(CurrencyCatalog.search("jpy").any { it.code == "JPY" })
        assertTrue(CurrencyCatalog.search("yen").any { it.code == "JPY" })
        assertTrue(CurrencyCatalog.search("dinar").any { it.code == "BHD" })
        assertEquals(CurrencyCatalog.all().size, CurrencyCatalog.search("").size)
        assertTrue(CurrencyCatalog.search("no-such-currency").isEmpty())
    }

    @Test
    fun `common chips are a curated prefix`() {
        val ordered = CurrencyCatalog.commonFirst()
        assertEquals(CurrencyCatalog.codes().size, ordered.size)
        assertEquals(ordered.size, ordered.map { it.code }.toSet().size)
        assertEquals(CurrencyCatalog.COMMON, ordered.take(CurrencyCatalog.COMMON.size).map { it.code })
        assertTrue(CurrencyCatalog.COMMON.contains("USD"))
        assertTrue(CurrencyCatalog.COMMON.contains("CNY"))
        assertNotNull(CurrencyCatalog.commonFirst().firstOrNull())
    }

    @Test
    fun `label combines code symbol and name`() {
        val usd = CurrencyCatalog.of("USD")!!
        assertEquals("USD $ — United States dollar", usd.label)
        val xau = CurrencyCatalog.of("XAU")!!
        assertTrue("XAU label carries the code", xau.label.startsWith("XAU"))
    }
}
