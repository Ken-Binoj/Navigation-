package com.esp32nav.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class GoogleMapsShareParserTest {
    @Test
    fun extractsOrderedIntermediateStopsAndExcludesDestination() {
        val waypoints = GoogleMapsShareParser.extractWaypointsFromUrl(
            "https://www.google.com/maps/dir/data=!1m5!1d-73.0!2d40.0" +
                "!1m5!1d-72.9!2d40.1!1m5!1d-72.8!2d40.2",
            destinationLatitude = 40.2,
            destinationLongitude = -72.8
        )

        assertEquals(
            listOf(
                GeoPoint(40.0, -73.0),
                GeoPoint(40.1, -72.9)
            ),
            waypoints
        )
    }

    @Test
    fun supportsEncodedGoogleTokensAndRejectsInvalidCoordinates() {
        val waypoints = GoogleMapsShareParser.extractWaypointsFromUrl(
            "https://www.google.com/maps/dir/data=%211d-73.0%212d40.0" +
                "!1d181!2d40.1",
            destinationLatitude = 41.0,
            destinationLongitude = -72.0
        )

        assertEquals(listOf(GeoPoint(40.0, -73.0)), waypoints)
    }
}
