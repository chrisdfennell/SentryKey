package com.example.sentrykey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for parseVaultString (VaultStorage.kt) — the parser for the watch
 * vault string "label:secret,label:secret" used by watch -> phone recovery.
 */
class VaultStringParseUnitTest {

    @Test
    fun parsesMultipleEntries() {
        val r = parseVaultString("Discord:JBSWY3DPEHPK3PXP,GitHub:KRSXG5CTMVRXEZLU")
        assertEquals(2, r.size)
        assertEquals("Discord", r[0].label)
        assertEquals("JBSWY3DPEHPK3PXP", r[0].secret)
        assertEquals("GitHub", r[1].label)
        assertEquals("KRSXG5CTMVRXEZLU", r[1].secret)
    }

    @Test
    fun splitsOnLastColon_soLabelsMayContainColons() {
        val r = parseVaultString("AWS:prod:root:JBSWY3DPEHPK3PXP")
        assertEquals(1, r.size)
        assertEquals("AWS:prod:root", r[0].label)
        assertEquals("JBSWY3DPEHPK3PXP", r[0].secret)
    }

    @Test
    fun blankOrWhitespace_returnsEmpty() {
        assertTrue(parseVaultString("").isEmpty())
        assertTrue(parseVaultString("   ").isEmpty())
    }

    @Test
    fun skipsMalformedEntries() {
        // no colon -> skip; empty label (":x") -> skip; trailing colon -> skip.
        val r = parseVaultString("noColonHere,Good:JBSWY3DP, :emptyLabel ,Trailing:")
        assertEquals(1, r.size)
        assertEquals("Good", r[0].label)
        assertEquals("JBSWY3DP", r[0].secret)
    }

    @Test
    fun defaultAccountsHaveNoParamsAndDefaultDigitsPeriod() {
        val r = parseVaultString("Discord:JBSWY3DPEHPK3PXP")
        assertEquals(6, r[0].digits)
        assertEquals(30, r[0].period)
        // Default accounts serialize WITHOUT params (backward compatible).
        assertEquals("Discord:JBSWY3DPEHPK3PXP", encodeVaultEntry(r[0]))
    }

    @Test
    fun parsesDigitsAndPeriodParams() {
        val r = parseVaultString("Bank:JBSWY3DP;d=8;p=60")
        assertEquals(1, r.size)
        assertEquals("Bank", r[0].label)
        assertEquals("JBSWY3DP", r[0].secret)
        assertEquals(8, r[0].digits)
        assertEquals(60, r[0].period)
    }

    @Test
    fun paramsSurviveEncodeParseRoundTrip() {
        val acc = TwoFactorAccount("AWS:prod:root", "JBSWY3DPEHPK3PXP", digits = 8, period = 60)
        val r = parseVaultString(encodeVaultEntry(acc))
        assertEquals(1, r.size)
        assertEquals("AWS:prod:root", r[0].label) // last-colon split still works with params
        assertEquals("JBSWY3DPEHPK3PXP", r[0].secret)
        assertEquals(8, r[0].digits)
        assertEquals(60, r[0].period)
    }

    @Test
    fun outOfRangeParamsAreClampedOrDefaulted() {
        val r = parseVaultString("X:JBSWY3DP;d=99;p=0")
        assertEquals(8, r[0].digits)  // 99 clamped into 6..8
        assertEquals(30, r[0].period) // 0 outside 1..300 -> default
    }
}
