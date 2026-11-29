package com.financier.app.ui.nearby

import android.location.Location
import com.google.gson.JsonParser
import okhttp3.ConnectionSpec
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

object NearbyPlacesRepository {
    private const val RADIUS_METERS = 5_000

    sealed class NearbySearchResult {
        data class Success(val places: List<NearbyPlace>) : NearbySearchResult()
        object Empty : NearbySearchResult()
        object ServiceUnavailable : NearbySearchResult()
    }

    internal val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.RESTRICTED_TLS, ConnectionSpec.MODERN_TLS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val OVERPASS_MIRRORS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
    )

    internal fun formatApproximateCoordinate(coordinate: Double): String =
        String.format(Locale.US, "%.3f", coordinate)

    internal fun buildOverpassQuery(latitude: Double, longitude: Double): String {
        val lat = formatApproximateCoordinate(latitude)
        val lon = formatApproximateCoordinate(longitude)
        return """
            [out:json][timeout:10];
            nwr(around:$RADIUS_METERS,$lat,$lon)["amenity"~"^(atm|bank)$"];
            out center tags;
        """.trimIndent()
    }

    fun findNearby(latitude: Double, longitude: Double): NearbySearchResult {
        if (!latitude.isFinite() || !longitude.isFinite() ||
            latitude !in -90.0..90.0 || longitude !in -180.0..180.0
        ) {
            return NearbySearchResult.ServiceUnavailable
        }

        val approxLat = formatApproximateCoordinate(latitude).toDouble()
        val approxLon = formatApproximateCoordinate(longitude).toDouble()
        val query = buildOverpassQuery(approxLat, approxLon)
        var anyMirrorSucceeded = false

        for (mirror in OVERPASS_MIRRORS) {
            try {
                val request = Request.Builder()
                    .url(mirror)
                    .header("User-Agent", "Financier/1.0.0 (Android nearby bank search)")
                    .post(FormBody.Builder().add("data", query).build())
                    .build()

                val response = client.newCall(request).execute()
                response.use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val parsed = parseElements(body, approxLat, approxLon)
                            if (parsed != null) {
                                anyMirrorSucceeded = true
                                if (parsed.isNotEmpty()) {
                                    return NearbySearchResult.Success(parsed)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Server unavailable/timed out -> try next Overpass mirror
            }
        }

        return if (anyMirrorSucceeded) {
            NearbySearchResult.Empty
        } else {
            NearbySearchResult.ServiceUnavailable
        }
    }

    internal fun parseElements(jsonBody: String, userLat: Double, userLon: Double): List<NearbyPlace>? {
        return try {
            val root = JsonParser.parseString(jsonBody).asJsonObject
            val elements = root.getAsJsonArray("elements") ?: return null

            elements.mapNotNull { element ->
                val item = element.asJsonObject
                val tags = item.getAsJsonObject("tags") ?: return@mapNotNull null
                val amenity = tags.get("amenity")?.asString ?: return@mapNotNull null
                val coordinates = item.getAsJsonObject("center")
                val itemLat = item.get("lat")?.asDouble ?: coordinates?.get("lat")?.asDouble
                    ?: return@mapNotNull null
                val itemLon = item.get("lon")?.asDouble ?: coordinates?.get("lon")?.asDouble
                    ?: return@mapNotNull null
                if (!itemLat.isFinite() || !itemLon.isFinite() ||
                    itemLat !in -90.0..90.0 || itemLon !in -180.0..180.0
                ) {
                    return@mapNotNull null
                }
                val name = tags.stringOrNull("name")
                    ?: tags.stringOrNull("brand")
                    ?: if (amenity == "atm") "ATM" else "Chi nhánh Ngân Hàng"
                val addressParts = listOfNotNull(
                    tags.stringOrNull("addr:street")?.let { street ->
                        val number = tags.stringOrNull("addr:housenumber")
                        if (number == null) street else "$street $number"
                    },
                    tags.stringOrNull("addr:suburb"),
                    tags.stringOrNull("addr:city")
                ).distinct()
                val distance = FloatArray(1)
                Location.distanceBetween(userLat, userLon, itemLat, itemLon, distance)

                NearbyPlace(
                    name = name,
                    address = addressParts.joinToString(", ").ifBlank { "Khu vực lân cận" },
                    kind = if (amenity == "atm") NearbyPlace.Kind.ATM else NearbyPlace.Kind.BANK,
                    latitude = itemLat,
                    longitude = itemLon,
                    distanceMeters = distance[0]
                )
            }
                .distinctBy { "${it.name.lowercase(Locale.ROOT)}:${it.latitude}:${it.longitude}" }
                .sortedBy { it.distanceMeters }
                .take(30)
        } catch (_: Exception) {
            null
        }
    }

    private fun com.google.gson.JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
}