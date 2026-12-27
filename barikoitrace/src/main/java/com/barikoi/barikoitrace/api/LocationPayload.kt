package com.barikoi.barikoitrace.api

import android.location.Location
import com.barikoi.barikoitrace.model.TraceUser
import com.google.gson.JsonObject

internal fun locationPayload(
    location: Location,
    user: TraceUser?,
    tripId: String?,
    tripStatus: String = "active"
) = JsonObject().apply {
    addProperty("latitude", location.latitude)
    addProperty("longitude", location.longitude)
    addProperty("gpx_time", location.time)
    addProperty("speed", location.speed)
    addProperty("bearing", location.bearing)
    addProperty("altitude", location.altitude)
    addProperty("accuracy", location.accuracy)
    user?.let {
        addProperty("user_id", it.userId)
        addProperty("company_id", it.companyId.orEmpty())
        it.name?.takeIf(String::isNotBlank)?.let { name -> addProperty("user_name", name) }
    }
    tripId?.let {
        addProperty("trip_id", it)
        addProperty("trip_status", tripStatus)
    }
}
