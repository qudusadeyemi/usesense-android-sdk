package com.usesense.sdk.address

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/** The switch prompt names the two checks so the person can tell them apart. */
class SwitchOfferTest {
    private val london = TimeZone.getTimeZone("Europe/London")
    private val dec16 = 1_797_379_200_000L // 2026-12-16T00:00Z
    private val dec24 = 1_798_070_400_000L // 2026-12-24T00:00Z

    @Test
    fun differentPlaces_areNamedByPlace() {
        val text = SwitchOffer("Yaba, Lagos", "Acme Bank", "Ikeja, Lagos", dec24, dec16).text(london, Locale.UK)
        assertEquals(
            "This link is for a different address check, for Yaba, Lagos, asked for by Acme Bank. " +
                "This phone is following the check for Ikeja, Lagos. Open the new one? The other check keeps running.",
            text,
        )
    }

    @Test
    fun samePlace_addsWhenEachEnds() {
        val text = SwitchOffer("Shoreditch, London", null, "Shoreditch, London", dec24, dec16).text(london, Locale.UK)
        assertEquals(
            "This link is for a different address check, for Shoreditch, London, ending 24 Dec. " +
                "This phone is following the check for Shoreditch, London, ending 16 Dec. Open the new one? The other check keeps running.",
            text,
        )
    }

    @Test
    fun nothingKnown_staysGeneric() {
        assertEquals(
            "This link is for a different address check. This phone is already following another address check. Open the new one? The other check keeps running.",
            SwitchOffer(null, null, null).text(london, Locale.UK),
        )
    }
}
