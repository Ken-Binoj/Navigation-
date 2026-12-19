package com.esp32nav.companion

import android.content.Context
import android.location.Geocoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SharedDestination(
    val name: String,
    val lat: Double,
    val lon: Double,
    val waypoints: List<GeoPoint> = emptyList()
)

class DestinationResolutionException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

class GoogleMapsShareParser(
    private val context: Context,
    private val httpClient: OkHttpClient = NetworkClient.shared
) {

    suspend fun resolve(sharedText: String): SharedDestination =
        withContext(Dispatchers.IO) {
            resolveBlocking(sharedText)
        }

    private fun resolveBlocking(sharedText: String): SharedDestination {
        val text = sharedText.trim()
        if (text.isEmpty()) {
            throw DestinationResolutionException("Google Maps did not share any destination text.")
        }

        val sharedUrl = URL_PATTERN.find(text)
            ?.value
            ?.trimEnd('.', ',', ';', ')', ']', '}')
        var expandedUrl: String? = null
        var expandedHtml: String? = null
        var expansionError: IOException? = null
        if (sharedUrl != null) {
            val initialUrl = sharedUrl.toHttpUrlOrNull()
            if (initialUrl == null || !isGoogleMapsHost(initialUrl.host)) {
                throw DestinationResolutionException("The shared link is not a supported Google Maps URL.")
            }
            try {
                val expansion = expandGoogleMapsUrl(sharedUrl)
                expandedUrl = expansion.url
                expandedHtml = expansion.html
            } catch (error: IOException) {
                expansionError = error
            }
        }

        val candidateUrls = listOfNotNull(expandedUrl, sharedUrl).distinct()
        val name = candidateUrls.firstNotNullOfOrNull(::extractNameFromUrl)
            ?: extractSharedName(text)

        for (url in candidateUrls) {
            extractQueryCoordinates(url)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }

        for (url in candidateUrls) {
            extractDeepLinkCoordinates(url)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }

        extractDeepLinkCoordinates(expandedHtml.orEmpty())?.let { (lat, lon) ->
            return sharedDestination(candidateUrls, name, lat, lon)
        }

        val metadataUrls = extractOgImageUrls(expandedHtml.orEmpty())
        for (url in metadataUrls) {
            extractOgImageCoordinates(url)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }

        for (url in candidateUrls) {
            val pathDestination = extractDirectionsDestinationSegment(url)
            coordinatePair(pathDestination)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }

        for (url in candidateUrls) {
            extractViewportCoordinates(url)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }
        for (url in metadataUrls) {
            extractViewportCoordinates(url)?.let { (lat, lon) ->
                return sharedDestination(candidateUrls, name, lat, lon)
            }
        }

        if (name.isNullOrBlank()) {
            if (expansionError != null) {
                throw DestinationResolutionException(
                    "Failed to expand Maps link: ${describeFailure(expansionError)}",
                    expansionError
                )
            }
            throw DestinationResolutionException(
                "Could not find a destination name or coordinates in the shared Maps content."
            )
        }
        return geocode(name)
    }

    private fun sharedDestination(
        urls: List<String>,
        name: String?,
        latitude: Double,
        longitude: Double
    ): SharedDestination = SharedDestination(
        name = name ?: coordinateLabel(latitude, longitude),
        lat = latitude,
        lon = longitude,
        waypoints = extractWaypoints(urls, latitude, longitude)
    )

    private fun extractWaypoints(
        urls: List<String>,
        destinationLatitude: Double,
        destinationLongitude: Double
    ): List<GeoPoint> {
        val source = urls.firstOrNull { WAYPOINT_PATTERN.containsMatchIn(decodeMapTokens(it)) }
            ?: return emptyList()
        return extractWaypointsFromUrl(source, destinationLatitude, destinationLongitude)
    }

    private data class MapsExpansion(val url: String, val html: String)

    private fun expandGoogleMapsUrl(url: String): MapsExpansion {
        val initialUrl = url.toHttpUrlOrNull()
            ?: throw IOException("The shared Maps URL is malformed.")
        if (!initialUrl.isHttps || !isGoogleMapsHost(initialUrl.host)) {
            throw IOException("The shared URL is not a supported HTTPS Google Maps link.")
        }

        val request = Request.Builder()
            .url(initialUrl)
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        val retryClient = httpClient.newBuilder()
            .callTimeout(MAPS_EXPANSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        var lastError: IOException? = null
        repeat(MAPS_EXPANSION_ATTEMPTS) { attempt ->
            try {
                retryClient.newCall(request).execute().use { response ->
                    if (response.code !in 200..399) {
                        throw IOException("Google Maps returned HTTP ${response.code}.")
                    }
                    val finalUrl = response.request.url
                    if (!finalUrl.isHttps || !isGoogleMapsHost(finalUrl.host)) {
                        throw IOException(
                            "Google Maps redirected to an unsupported host: ${finalUrl.host}."
                        )
                    }
                    return MapsExpansion(
                        url = finalUrl.toString(),
                        html = response.body?.string().orEmpty()
                    )
                }
            } catch (error: IOException) {
                lastError = error
                if (attempt < MAPS_EXPANSION_ATTEMPTS - 1) {
                    try {
                        Thread.sleep(MAPS_EXPANSION_RETRY_DELAY_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted while retrying the shared Maps link.", interrupted)
                    }
                }
            }
        }
        throw lastError ?: IOException("Failed to expand Maps link.")
    }

    private fun extractQueryCoordinates(url: String): Pair<Double, Double>? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        for (parameter in listOf("destination", "daddr")) {
            coordinatePair(parsed.queryParameter(parameter))?.let { return it }
        }
        return null
    }

    private fun extractDeepLinkCoordinates(url: String): Pair<Double, Double>? {
        val decoded = url.replace("%21", "!", ignoreCase = true)
            .replace("%2e", ".", ignoreCase = true)
        val match = DEEP_LINK_COORDINATE_PATTERN.findAll(decoded).lastOrNull()
            ?: return null
        return validatedCoordinates(
            match.groupValues[1].toDoubleOrNull(),
            match.groupValues[2].toDoubleOrNull()
        )
    }

    private fun extractDirectionsDestinationSegment(url: String): String? {
        val segments = decodedPathSegments(url)
        val mapsIndex = segments.indices.firstOrNull { index ->
            segments[index].equals("maps", ignoreCase = true) &&
                segments.getOrNull(index + 1).equals("dir", ignoreCase = true)
        } ?: return null
        return segments.drop(mapsIndex + 2)
            .filter { it.isNotBlank() && !it.startsWith("@") && !it.contains("=") }
            .lastOrNull()
            ?.substringBefore("!3d")
            ?.takeIf(String::isNotBlank)
    }

    private fun extractViewportCoordinates(url: String): Pair<Double, Double>? {
        val decoded = url.replace("%2c", ",", ignoreCase = true)
        val match = VIEWPORT_COORDINATE_PATTERN.find(decoded) ?: return null
        return validatedCoordinates(
            match.groupValues[1].toDoubleOrNull(),
            match.groupValues[2].toDoubleOrNull()
        )
    }

    private fun extractOgImageCoordinates(url: String): Pair<Double, Double>? {
        extractDeepLinkCoordinates(url)?.let { return it }
        extractViewportCoordinates(url)?.let { return it }
        val parsed = url.toHttpUrlOrNull() ?: return coordinatePair(url)
        return coordinatePair(parsed.queryParameter("center"))
            ?: coordinatePair(parsed.queryParameter("markers"))
    }

    private fun extractNameFromUrl(url: String): String? {
        val segments = decodedPathSegments(url)
        val mapsIndex = segments.indices.firstOrNull { index ->
            segments[index].equals("maps", ignoreCase = true)
        } ?: return queryDestinationName(url)

        val subPath = segments.drop(mapsIndex + 1)
        val dirIndex = subPath.indexOfFirst { it.equals("dir", ignoreCase = true) }
        if (dirIndex >= 0) {
            val name = subPath.drop(dirIndex + 1)
                .filter { it.isNotBlank() && !it.startsWith("@") && !it.contains("=") }
                .lastOrNull()
                ?.substringBefore("!3d")
                ?.trim()
                ?.takeIf { it.isNotBlank() && coordinatePair(it) == null }
            if (name != null && !name.equals("Current Location", ignoreCase = true)) {
                return name
            }
        }

        val placeIndex = subPath.indexOfFirst { it.equals("place", ignoreCase = true) }
        if (placeIndex >= 0) {
            val name = subPath.drop(placeIndex + 1)
                .firstOrNull { it.isNotBlank() && !it.startsWith("@") && !it.contains("=") }
                ?.substringBefore("!3d")
                ?.trim()
            if (!name.isNullOrBlank() && coordinatePair(name) == null) return name
        }
        return queryDestinationName(url)
    }

    private fun queryDestinationName(url: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        return listOf("destination", "daddr", "q", "query")
            .asSequence()
            .mapNotNull(parsed::queryParameter)
            .firstOrNull {
                it.isNotBlank() &&
                    coordinatePair(it) == null &&
                    !it.startsWith("place_id:", ignoreCase = true)
            }
            ?.trim()
    }

    private fun extractSharedName(text: String): String? {
        val withoutUrls = URL_PATTERN.replace(text, " ").trim()
        if (withoutUrls.isBlank()) return null

        val directionsDestination = TO_DESTINATION_PATTERN.find(withoutUrls)
            ?.groupValues
            ?.getOrNull(1)
            ?.substringBefore('\n')
            ?.trim()
            ?.trimEnd('.', ',', ';')
        if (!directionsDestination.isNullOrBlank()) return directionsDestination

        return withoutUrls.lineSequence()
            .map { it.trim().trimEnd('.', ',', ';') }
            .firstOrNull { it.isNotBlank() }
            ?.removePrefix("Directions to ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private fun geocode(name: String): SharedDestination {
        androidGeocode(name)?.let { return it }
        return geocodeWithNominatim(name)
    }

    @Suppress("DEPRECATION")
    private fun androidGeocode(name: String): SharedDestination? {
        if (!Geocoder.isPresent()) return null
        return try {
            val address = Geocoder(context, Locale.getDefault())
                .getFromLocationName(name, 1)
                ?.firstOrNull()
                ?: return null
            val coordinates = validatedCoordinates(address.latitude, address.longitude)
                ?: return null
            SharedDestination(
                name = address.featureName?.takeIf(String::isNotBlank) ?: name,
                lat = coordinates.first,
                lon = coordinates.second
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun geocodeWithNominatim(name: String): SharedDestination {
        val url = "https://nominatim.openstreetmap.org/search".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("format", "json")
            ?.addQueryParameter("limit", "1")
            ?.addQueryParameter("q", name)
            ?.build()
            ?: throw DestinationResolutionException("Could not build the destination lookup request.")
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", NOMINATIM_USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Nominatim returned HTTP ${response.code}.")
                }
                val body = response.body?.string()
                    ?: throw IOException("Nominatim returned an empty response.")
                val results = JSONArray(body)
                if (results.length() == 0) {
                    throw DestinationResolutionException(
                        "Failed geocoding destination: no result for \"$name\"."
                    )
                }
                val result = results.getJSONObject(0)
                val latitude = result.optString("lat").toDoubleOrNull()
                val longitude = result.optString("lon").toDoubleOrNull()
                val coordinates = validatedCoordinates(latitude, longitude)
                    ?: throw DestinationResolutionException(
                        "Failed geocoding destination: geocoder returned invalid coordinates for \"$name\"."
                    )
                return SharedDestination(
                    name = result.optString("display_name").ifBlank { name },
                    lat = coordinates.first,
                    lon = coordinates.second
                )
            }
        } catch (error: IOException) {
            throw DestinationResolutionException(
                "Failed geocoding destination: ${describeFailure(error)}",
                error
            )
        } catch (error: JSONException) {
            throw DestinationResolutionException(
                "Failed geocoding destination: unreadable Nominatim response.",
                error
            )
        }
    }

    private fun describeFailure(error: IOException): String {
        val message = error.message.orEmpty()
        return error.javaClass.simpleName + if (message.isBlank()) "" else ": $message"
    }

    private fun extractOgImageUrls(html: String): List<String> =
        META_TAG_PATTERN.findAll(html).mapNotNull { tagMatch ->
            val attributes = ATTRIBUTE_PATTERN.findAll(tagMatch.value)
                .associate { attribute ->
                    val value = listOf(
                        attribute.groupValues[2],
                        attribute.groupValues[3],
                        attribute.groupValues[4]
                    ).firstOrNull(String::isNotEmpty).orEmpty()
                    attribute.groupValues[1].lowercase(Locale.ROOT) to value
                }
            if (attributes["property"].equals("og:image", ignoreCase = true)) {
                attributes["content"]?.let(::decodeHtmlEntities)
            } else {
                null
            }
        }.toList()

    private fun decodeHtmlEntities(value: String): String =
        value.replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)

    private fun decodedPathSegments(url: String): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return emptyList()
        return parsed.encodedPathSegments.map { segment ->
            URLDecoder.decode(segment, StandardCharsets.UTF_8.name())
        }
    }

    private fun coordinatePair(value: String?): Pair<Double, Double>? {
        if (value.isNullOrBlank()) return null
        val match = COORDINATE_PAIR_PATTERN.matchEntire(
            value.replace("%2c", ",", ignoreCase = true).trim()
        ) ?: return null
        return validatedCoordinates(
            match.groupValues[1].toDoubleOrNull(),
            match.groupValues[2].toDoubleOrNull()
        )
    }

    private fun validatedCoordinates(latitude: Double?, longitude: Double?): Pair<Double, Double>? {
        if (latitude == null || longitude == null) return null
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return latitude to longitude
    }

    private fun coordinateLabel(latitude: Double, longitude: Double): String =
        String.format(java.util.Locale.US, "%.5f, %.5f", latitude, longitude)

    private fun isGoogleMapsHost(host: String): Boolean =
        host == "google.com" ||
            host.endsWith(".google.com") ||
            GOOGLE_REGIONAL_HOST_PATTERN.matches(host) ||
            host == "maps.app.goo.gl" ||
            host == "goo.gl"

    companion object {
        internal fun extractWaypointsFromUrl(
            url: String,
            destinationLatitude: Double,
            destinationLongitude: Double
        ): List<GeoPoint> =
            WAYPOINT_PATTERN.findAll(decodeMapTokens(url))
                .mapNotNull { match ->
                    val longitude = match.groupValues[1].toDoubleOrNull()
                        ?: return@mapNotNull null
                    val latitude = match.groupValues[2].toDoubleOrNull()
                        ?: return@mapNotNull null
                    if (!latitude.isFinite() || !longitude.isFinite() ||
                        latitude !in -90.0..90.0 || longitude !in -180.0..180.0 ||
                        (kotlin.math.abs(latitude - destinationLatitude) < 0.000001 &&
                            kotlin.math.abs(longitude - destinationLongitude) < 0.000001)
                    ) {
                        return@mapNotNull null
                    }
                    GeoPoint(latitude, longitude)
                }
                .distinct()
                .toList()

        private fun decodeMapTokens(url: String): String =
            url.replace("%21", "!", ignoreCase = true)
                .replace("%2d", "-", ignoreCase = true)
                .replace("%2e", ".", ignoreCase = true)

        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
        private const val MAPS_EXPANSION_ATTEMPTS = 3
        private const val MAPS_EXPANSION_TIMEOUT_SECONDS = 10L
        private const val MAPS_EXPANSION_RETRY_DELAY_MILLIS = 600L
        private const val NOMINATIM_USER_AGENT = "ESP32NavCompanion/1.0"
        private val GOOGLE_REGIONAL_HOST_PATTERN =
            Regex("""(?:[a-z0-9-]+\.)?google\.(?:[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})""")
        private val URL_PATTERN = Regex("""https://[^\s<>"']+""", RegexOption.IGNORE_CASE)
        private val META_TAG_PATTERN = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val ATTRIBUTE_PATTERN =
            Regex("""([a-zA-Z_:][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
        private val COORDINATE_PAIR_PATTERN =
            Regex("""(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)""")
        private val DEEP_LINK_COORDINATE_PATTERN =
            Regex("""!3d(-?\d+(?:\.\d+)?)!4d(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val WAYPOINT_PATTERN =
            Regex("""!1d(-?\d+(?:\.\d+)?)!2d(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val VIEWPORT_COORDINATE_PATTERN =
            Regex("""/@(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?),""")
        private val TO_DESTINATION_PATTERN =
            Regex("""\bto\s+(.+)""", RegexOption.IGNORE_CASE)
    }
}
