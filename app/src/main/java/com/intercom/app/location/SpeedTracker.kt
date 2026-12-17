package com.intercom.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.ArrayDeque

class SpeedTracker(
    private val context: Context,
    private val onSpeedUpdated: (speedKmh: Int, tripKm: Float, zone: Int, zoneName: String) -> Unit
) {
    companion object {
        const val ZONE_SLOW = 0
        const val ZONE_CITY = 1
        const val ZONE_HIGHWAY = 2
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val speedWindow = ArrayDeque<Float>()
    private var lastLocation: Location? = null
    private var totalMeters = 0f
    private var currentZone = ZONE_SLOW
    private var active = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val rawKmh = if (loc.hasSpeed()) (loc.speed * 3.6f).coerceIn(0f, 180f) else 0f
            speedWindow.addLast(rawKmh)
            while (speedWindow.size > 3) speedWindow.removeFirst()

            val avgKmh = (speedWindow.sum() / speedWindow.size).toInt()

            val prev = lastLocation
            if (prev != null && loc.accuracy <= 35f) {
                val dist = prev.distanceTo(loc)
                if (dist in 2f..250f) {
                    totalMeters += dist
                }
            }
            lastLocation = loc

            // Hysteresis prevents flickering around zone boundaries
            currentZone = when (currentZone) {
                ZONE_SLOW -> if (avgKmh >= 18) ZONE_CITY else ZONE_SLOW
                ZONE_CITY -> when {
                    avgKmh >= 58 -> ZONE_HIGHWAY
                    avgKmh <= 12 -> ZONE_SLOW
                    else -> ZONE_CITY
                }
                else -> if (avgKmh <= 48) ZONE_CITY else ZONE_HIGHWAY
            }

            val zoneName = when (currentZone) {
                ZONE_HIGHWAY -> "Highway Auto"
                ZONE_CITY -> "City Auto"
                else -> "Slow / Signal"
            }
            onSpeedUpdated(avgKmh, totalMeters / 1000f, currentZone, zoneName)
        }

        @Deprecated("Deprecated in API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (active) return
        val hasFine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine || locationManager == null) return

        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1200L,
                    0f,
                    listener,
                    Looper.getMainLooper()
                )
                active = true
            }
        } catch (_: Throwable) {
            active = false
        }
    }

    fun stop() {
        if (!active) return
        active = false
        try {
            locationManager?.removeUpdates(listener)
        } catch (_: Throwable) {
        }
        speedWindow.clear()
        lastLocation = null
    }
}
