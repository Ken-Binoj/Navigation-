package com.esp32nav.companion

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot

internal data class PlaceAddressComponents(
    val subLocality: String?,
    val addressLine: String?,
    val locality: String?,
    val subAdminArea: String?,
    val adminArea: String?
)

class PlaceNameResolver(context: Context) {
    private val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
    private val lookupMutex = Mutex()
    private var lastGeocodedLocation: GeoPoint? = null
    private var lastLookupTimeMs = 0L
    private var cachedPlaceName: String? = null

    suspend fun resolveIfNeeded(location: GeoPoint): String? =
        lookupMutex.withLock {
            if (!location.latitude.isFinite() || !location.longitude.isFinite()) {
                return@withLock cachedPlaceName
            }

            val now = SystemClock.elapsedRealtime()
            val previousLocation = lastGeocodedLocation
            val movedEnough = previousLocation == null ||
                distanceMeters(previousLocation, location) >= MIN_MOVEMENT_METERS
            val waitedEnough = previousLocation == null ||
                now - lastLookupTimeMs >= MIN_LOOKUP_INTERVAL_MS
            if (!movedEnough && !waitedEnough) return@withLock cachedPlaceName

            lastGeocodedLocation = location
            lastLookupTimeMs = now
            val placeName = withContext(Dispatchers.IO) {
                reverseGeocode(location)
            }
            if (!placeName.isNullOrBlank()) cachedPlaceName = placeName
            cachedPlaceName
        }

    suspend fun reset() {
        lookupMutex.withLock {
            lastGeocodedLocation = null
            lastLookupTimeMs = 0L
            cachedPlaceName = null
        }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(location: GeoPoint): String? {
        if (!Geocoder.isPresent()) return null
        return try {
            val addresses = geocoder.getFromLocation(
                location.latitude,
                location.longitude,
                MAX_GEOCODER_RESULTS
            ).orEmpty().map { address ->
                PlaceAddressComponents(
                    subLocality = address.subLocality,
                    addressLine = address.getAddressLine(0),
                    locality = address.locality,
                    subAdminArea = address.subAdminArea,
                    adminArea = address.adminArea
                )
            }
            choosePlaceName(addresses)?.let(NavProjection::sanitizeLabel)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun distanceMeters(first: GeoPoint, second: GeoPoint): Double {
        val meanLatitude = Math.toRadians((first.latitude + second.latitude) / 2.0)
        val north = Math.toRadians(second.latitude - first.latitude) * EARTH_RADIUS_METERS
        val east = Math.toRadians(second.longitude - first.longitude) *
            EARTH_RADIUS_METERS * cos(meanLatitude)
        return hypot(east, north)
    }

    private companion object {
        const val EARTH_RADIUS_METERS = 6_371_000.0
        const val MIN_MOVEMENT_METERS = 250.0
        const val MIN_LOOKUP_INTERVAL_MS = 15_000L
        const val MAX_GEOCODER_RESULTS = 3
    }
}

internal fun choosePlaceName(addresses: List<PlaceAddressComponents>): String? =
    addresses.firstNotNullOfOrNull { it.subLocality?.takeIf(String::isNotBlank) }
        ?: addresses.firstNotNullOfOrNull(::localNameFromAddressLine)
        ?: addresses.firstNotNullOfOrNull { it.locality?.takeIf(String::isNotBlank) }
        ?: addresses.firstNotNullOfOrNull { it.subAdminArea?.takeIf(String::isNotBlank) }

private fun localNameFromAddressLine(address: PlaceAddressComponents): String? {
    val excludedNames = administrativeNames(address)
    return address.addressLine
        ?.split(',')
        ?.asReversed()
        ?.asSequence()
        ?.map(String::trim)
        ?.map { POSTAL_CODE.replace(it, "").trim(',', ' ', '-') }
        ?.firstOrNull { segment ->
            segment.isNotBlank() &&
                '+' !in segment &&
                !STREET_OR_ROAD.containsMatchIn(segment) &&
                segment.lowercase(Locale.ROOT) !in excludedNames &&
                !ADMINISTRATIVE_SUFFIX.containsMatchIn(segment)
        }
}

private fun administrativeNames(address: PlaceAddressComponents): Set<String> =
    (INDIAN_STATES_AND_TERRITORIES + KERALA_DISTRICTS + KERALA_TALUKS +
        listOf("India", address.adminArea, address.subAdminArea)
            .filterNotNull())
        .mapTo(mutableSetOf()) { it.trim().lowercase(Locale.ROOT) }

private val POSTAL_CODE = Regex("\\d{6}")
private val STREET_OR_ROAD = Regex(
    """(?i)\b(?:road|rd|street|st|lane|ln|highway|hwy|bypass|national highway|state highway|nh|sh|junction|jct)\b"""
)
private val ADMINISTRATIVE_SUFFIX = Regex("""(?i)\b(?:district|taluk|tehsil)\b""")

private val INDIAN_STATES_AND_TERRITORIES = setOf(
    "Andhra Pradesh",
    "Arunachal Pradesh",
    "Assam",
    "Bihar",
    "Chhattisgarh",
    "Goa",
    "Gujarat",
    "Haryana",
    "Himachal Pradesh",
    "Jharkhand",
    "Karnataka",
    "Kerala",
    "Madhya Pradesh",
    "Maharashtra",
    "Manipur",
    "Meghalaya",
    "Mizoram",
    "Nagaland",
    "Odisha",
    "Punjab",
    "Rajasthan",
    "Sikkim",
    "Tamil Nadu",
    "Telangana",
    "Tripura",
    "Uttar Pradesh",
    "Uttarakhand",
    "West Bengal",
    "Andaman and Nicobar Islands",
    "Chandigarh",
    "Dadra and Nagar Haveli and Daman and Diu",
    "Delhi",
    "Jammu and Kashmir",
    "Ladakh",
    "Lakshadweep",
    "Puducherry"
)

private val KERALA_DISTRICTS = setOf(
    "Alappuzha",
    "Ernakulam",
    "Idukki",
    "Kannur",
    "Kasaragod",
    "Kollam",
    "Kottayam",
    "Kozhikode",
    "Malappuram",
    "Palakkad",
    "Pathanamthitta",
    "Thiruvananthapuram",
    "Thrissur",
    "Wayanad"
)

private val KERALA_TALUKS = setOf(
    "Aluva",
    "Kanayannur",
    "Kochi",
    "Kothamangalam",
    "Kunnathunad",
    "Muvattupuzha",
    "Paravur"
)
