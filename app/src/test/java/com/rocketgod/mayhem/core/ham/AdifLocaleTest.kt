package com.rocketgod.mayhem.core.ham

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AdifLocaleTest {
    private val saved = Locale.getDefault()
    @After fun restore() { Locale.setDefault(saved) }

    private val qso = Qso("1735907696000-DL1AB", "DL1AB", 1_735_907_696_000L, 14_074_123, "FT8", "-10", "-12", "Hans", "Berlin", "JO62")

    private fun roundTrip(locale: Locale) {
        Locale.setDefault(locale)
        val adif = toAdif(listOf(qso), "N0CALL", "FN31")
        assertTrue(adif, adif.contains("<QSO_DATE:8>20250103"))
        assertTrue(adif, adif.contains("<TIME_ON:4>1234"))
        assertTrue(adif, adif.contains("<FREQ:9>14.074123"))
        val back = fromAdif(adif).single()
        assertEquals(qso.freq, back.freq)
        assertEquals(qso.ts / 60_000 * 60_000, back.ts)
        assertEquals("FT8", back.mode)
    }

    @Test fun germanDecimalComma() = roundTrip(Locale.GERMANY)
    @Test fun arabicIndicDigits() = roundTrip(Locale.forLanguageTag("ar-EG"))
    @Test fun persianDigits() = roundTrip(Locale.forLanguageTag("fa-IR"))

    @Test fun csvFrequencyUsesADot() {
        Locale.setDefault(Locale.GERMANY)
        Logbook.load(kotlin.io.path.createTempFile("logbook", ".json").toFile().apply { delete(); deleteOnExit() })
        Logbook.import(toAdif(listOf(qso), "N0CALL", "FN31"))
        assertTrue(Logbook.csv(), Logbook.csv().contains("\"14.074123\""))
    }
}
