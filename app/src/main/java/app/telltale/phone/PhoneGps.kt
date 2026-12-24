package app.telltale.phone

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
import app.telltale.data.CarDataRepository
import app.telltale.model.FieldReading
import app.telltale.model.FieldStatus
import app.telltale.model.Fields
import java.util.Locale

/** Phone GPS speed/location, for comparing against the car. Reference-counted by users ("car", "ui"). */
class PhoneGps(private val context: Context, private val repo: CarDataRepository) {
    private val lm = context.getSystemService(LocationManager::class.java)
    private val users = mutableSetOf<String>()
    private var running = false

    // Not a lambda: before Android 11 the system also calls the other methods, which then must exist.
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = publish(location)
        override fun onProviderDisabled(provider: String) = repo.putStatus(KEYS, FieldStatus.UNAVAILABLE)
        override fun onProviderEnabled(provider: String) = repo.putStatus(KEYS, FieldStatus.WAITING)
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private fun publish(loc: Location) {
        val t = System.currentTimeMillis()
        if (loc.hasSpeed()) repo.put(FieldReading(Fields.PHONE_SPEED, FieldStatus.AVAILABLE, "%.2f m/s".format(loc.speed), loc.speed.toDouble(), timestampMillis = t))
        else repo.put(FieldReading(Fields.PHONE_SPEED, FieldStatus.UNAVAILABLE, timestampMillis = t))
        repo.put(FieldReading(Fields.PHONE_LOCATION, FieldStatus.AVAILABLE, "%.5f, %.5f".format(Locale.US, loc.latitude, loc.longitude),
            loc.accuracy.toDouble(), listOf(loc.latitude.toFloat(), loc.longitude.toFloat()), t))
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 1f) // bearing is noise when standing still
            repo.put(FieldReading(Fields.PHONE_HEADING, FieldStatus.AVAILABLE, "%.0f°".format(loc.bearing), loc.bearing.toDouble(), timestampMillis = t))
    }

    @Synchronized fun acquire(user: String) { users += user; update() }
    @Synchronized fun release(user: String) { users -= user; update() }

    @SuppressLint("MissingPermission")
    @Synchronized fun update() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val want = users.isNotEmpty()
        if (want && !granted) {
            repo.putStatus(KEYS, FieldStatus.NO_PERMISSION); return
        }
        if (want && !running) {
            // The last fix may be from another drive: wait for a new one instead of showing it as current.
            repo.putStatus(KEYS, FieldStatus.WAITING)
            val ok = runCatching {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, listener, Looper.getMainLooper())
            }.isSuccess
            running = ok
            if (!ok) repo.putStatus(KEYS, FieldStatus.UNAVAILABLE)
        } else if (!want && running) {
            lm.removeUpdates(listener); running = false
        }
    }

    private companion object { val KEYS = listOf(Fields.PHONE_SPEED, Fields.PHONE_LOCATION) }
}
