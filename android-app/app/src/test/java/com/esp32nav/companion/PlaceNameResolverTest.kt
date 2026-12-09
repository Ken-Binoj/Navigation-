package com.esp32nav.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaceNameResolverTest {
    @Test
    fun addressLineSkipsTalukDistrictStatePostalCodeAndCountry() {
        val result = choosePlaceName(
            listOf(
                PlaceAddressComponents(
                    subLocality = null,
                    addressLine = "Nedumbassery, Aluva, Ernakulam, Kerala, 683572, India",
                    locality = "Aluva",
                    subAdminArea = "Aluva",
                    adminArea = "Kerala"
                )
            )
        )

        assertEquals("Nedumbassery", result)
    }

    @Test
    fun subLocalityHasPriorityAcrossAllGeocoderResults() {
        val result = choosePlaceName(
            listOf(
                PlaceAddressComponents(
                    subLocality = null,
                    addressLine = "Aluva, Ernakulam, Kerala, India",
                    locality = "Aluva",
                    subAdminArea = "Aluva",
                    adminArea = "Kerala"
                ),
                PlaceAddressComponents(
                    subLocality = "Athani",
                    addressLine = null,
                    locality = "Angamaly",
                    subAdminArea = "Aluva",
                    adminArea = "Kerala"
                )
            )
        )

        assertEquals("Athani", result)
    }

    @Test
    fun localityIsUsedWhenAddressLineHasOnlyAdministrativeSegments() {
        val result = choosePlaceName(
            listOf(
                PlaceAddressComponents(
                    subLocality = null,
                    addressLine = "Ernakulam, Kerala, 683572, India",
                    locality = "Angamaly",
                    subAdminArea = "Aluva",
                    adminArea = "Kerala"
                )
            )
        )

        assertEquals("Angamaly", result)
    }
}
