package com.example.phone_locator

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * LocationReplyService — Android Foreground Service
 *
 * Triggered by SmsReceiver when an authorized SMS command arrives.
 * 1. Acquires a short partial WakeLock (35s max) so Doze mode does not interrupt GPS/SMS.
 * 2. Shows a transparent foreground notification (required by Android 13+).
 * 3. Requests GPS + Network location, preferring accurate GPS fixes (<= 35m) within 15s.
 * 4. Sends an SMS reply containing the Google Maps coordinates and waits for carrier ACK.
 * 5. Releases WakeLock and stops itself cleanly for maximum battery efficiency.
 */
class LocationReplyService : Service() {

    companion object {
        private const val TAG = "PhoneLocatorService"
        private const val CHANNEL_ID = "phone_locator_service_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "FlutterSharedPreferences"
        private const val ACTION_SMS_SENT = "com.example.phone_locator.ACTION_SMS_SENT"
        private const val LOCATION_TIMEOUT_MS = 15_000L
        private const val SMS_ACK_TIMEOUT_MS = 10_000L
        private const val WAKELOCK_TIMEOUT_MS = 35_000L
        private const val GOOD_ACCURACY_METERS = 35f

        const val EXTRA_RECIPIENT = "extra_recipient"
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var recipientPhone: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isLocationResolved = false
    private var bestCandidateLocation: Location? = null
    private var pendingSummary: String = ""
    private var isSmsReceiverRegistered = false

    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_SMS_SENT) return
            handler.removeCallbacks(smsAckTimeoutRunnable)

            val errorCode = intent.getIntExtra("errorCode", -1)
            when (resultCode) {
                Activity.RESULT_OK -> {
                    Log.d(TAG, "Carrier accepted SMS reply to $recipientPhone")
                    updateStatus("Replied to $recipientPhone: $pendingSummary")
                }
                SmsManager.RESULT_ERROR_NO_SERVICE -> {
                    Log.e(TAG, "SMS send failed: NO_SERVICE (errorCode=$errorCode)")
                    updateStatus("Failed: No cellular service for SMS reply")
                }
                SmsManager.RESULT_ERROR_RADIO_OFF -> {
                    Log.e(TAG, "SMS send failed: RADIO_OFF (errorCode=$errorCode)")
                    updateStatus("Failed: Cellular radio is off")
                }
                else -> {
                    Log.e(TAG, "SMS send failed: resultCode=$resultCode, errorCode=$errorCode")
                    updateStatus(
                        "Failed: Carrier rejected SMS (code=$resultCode/$errorCode). " +
                            "Check SIM SMS balance or VoLTE SMS."
                    )
                }
            }
            cleanupAndStop()
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (isLocationResolved) return

            val currentBest = bestCandidateLocation
            if (currentBest == null || location.accuracy < currentBest.accuracy) {
                bestCandidateLocation = location
            }

            val isAccurateEnough = location.hasAccuracy() && location.accuracy <= GOOD_ACCURACY_METERS
            if (location.provider == LocationManager.GPS_PROVIDER && isAccurateEnough) {
                handleLocationObtained(location)
            } else if (isAccurateEnough &&
                locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) != true
            ) {
                handleLocationObtained(location)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val locationTimeoutRunnable = Runnable {
        if (!isLocationResolved) {
            val candidate = bestCandidateLocation
            if (candidate != null) {
                Log.d(TAG, "Timeout reached; using best candidate fix (${candidate.accuracy}m).")
                handleLocationObtained(candidate)
            } else {
                Log.w(TAG, "GPS timeout reached without fresh fix. Trying last known location.")
                fallbackToLastKnownLocation()
            }
        }
    }

    private val smsAckTimeoutRunnable = Runnable {
        Log.w(TAG, "Timed out waiting for carrier SMS ACK.")
        updateStatus("SMS submitted to $recipientPhone (no carrier ACK within 10s)")
        cleanupAndStop()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        recipientPhone = intent?.getStringExtra(EXTRA_RECIPIENT)

        val notification = createNotification("Locating phone & sending SMS response...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (recipientPhone.isNullOrBlank()) {
            Log.e(TAG, "No recipient phone number provided. Stopping service.")
            cleanupAndStop()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        startLocationLookup()
        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "PhoneLocator::LocationWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire WakeLock: ${e.message}")
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    private fun startLocationLookup() {
        handler.removeCallbacks(locationTimeoutRunnable)
        handler.removeCallbacks(smsAckTimeoutRunnable)
        isLocationResolved = false
        bestCandidateLocation = null

        if (!hasLocationPermission()) {
            Log.e(TAG, "Location permission not granted.")
            pendingSummary = "Location permission missing"
            sendSmsAndWaitAck(
                recipientPhone!!,
                "Phone Locator: Location permission is missing on this device."
            )
            return
        }

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        try {
            removeLocationUpdates()
            var requested = false

            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    0L,
                    0f,
                    locationListener,
                    Looper.getMainLooper()
                )
                requested = true
            }

            if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    0L,
                    0f,
                    locationListener,
                    Looper.getMainLooper()
                )
                requested = true
            }

            if (!requested) {
                Log.w(TAG, "No location provider enabled. Attempting last known location.")
                fallbackToLastKnownLocation()
                return
            }

            handler.postDelayed(locationTimeoutRunnable, LOCATION_TIMEOUT_MS)
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException requesting location: ${e.message}", e)
            updateStatus("Failed: Location permission denied")
            cleanupAndStop()
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting location update: ${e.message}", e)
            fallbackToLastKnownLocation()
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackToLastKnownLocation() {
        if (isLocationResolved) return

        try {
            val gpsLoc = locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val netLoc = locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)

            val bestLoc = when {
                gpsLoc != null && netLoc != null -> if (gpsLoc.time > netLoc.time) gpsLoc else netLoc
                gpsLoc != null -> gpsLoc
                else -> netLoc
            }

            if (bestLoc != null) {
                handleLocationObtained(bestLoc)
            } else {
                pendingSummary = "GPS unavailable"
                sendSmsAndWaitAck(
                    recipientPhone!!,
                    "Phone Locator: Unable to acquire GPS lock. Please check if device GPS is enabled."
                )
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException getting last known location: ${e.message}", e)
            updateStatus("Failed: Location permission denied")
            cleanupAndStop()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get last known location: ${e.message}", e)
            cleanupAndStop()
        }
    }

    private fun getBatteryPercentage(): Int? {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level in 0..100) {
                level
            } else {
                val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (rawLevel >= 0 && scale > 0) (rawLevel * 100) / scale else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun handleLocationObtained(location: Location) {
        if (isLocationResolved) return
        isLocationResolved = true
        handler.removeCallbacks(locationTimeoutRunnable)
        removeLocationUpdates()

        val lat = String.format(Locale.US, "%.6f", location.latitude)
        val lon = String.format(Locale.US, "%.6f", location.longitude)
        val metaParts = mutableListOf<String>()
        if (location.hasAccuracy()) {
            metaParts.add("~${location.accuracy.toInt()}m")
        }
        getBatteryPercentage()?.let { battery ->
            metaParts.add("Battery $battery%")
        }
        val details = if (metaParts.isNotEmpty()) " (${metaParts.joinToString(", ")})" else ""
        val mapsUrl = "https://maps.google.com/?q=$lat,$lon"

        pendingSummary = "($lat, $lon)$details"
        val replyMessage = "My Phone Location$details: $mapsUrl"
        sendSmsAndWaitAck(recipientPhone!!, replyMessage)
    }

    private fun getDefaultSmsManager(): SmsManager {
        val baseManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applicationContext.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }

        val defaultSubId = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (defaultSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                baseManager.createForSubscriptionId(defaultSubId)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getSmsManagerForSubscriptionId(defaultSubId)
            }
        }
        return baseManager
    }

    private fun sendSmsAndWaitAck(to: String, message: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "SEND_SMS permission not granted.")
            updateStatus("Failed: SEND_SMS permission missing")
            cleanupAndStop()
            return
        }

        try {
            registerSmsSentReceiver()

            val sentIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_SMS_SENT).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val smsManager = getDefaultSmsManager()
            val parts = smsManager.divideMessage(message)

            if (parts.size <= 1) {
                smsManager.sendTextMessage(to, null, message, sentIntent, null)
            } else {
                val sentIntents = ArrayList<PendingIntent>(parts.size)
                sentIntents.add(sentIntent)
                smsManager.sendMultipartTextMessage(to, null, parts, sentIntents, null)
            }

            Log.d(TAG, "SMS submitted to $to, waiting for carrier ACK...")
            handler.postDelayed(smsAckTimeoutRunnable, SMS_ACK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to submit SMS reply to $to: ${e.message}", e)
            updateStatus("Failed to send SMS reply: ${e.message}")
            cleanupAndStop()
        }
    }

    private fun registerSmsSentReceiver() {
        if (isSmsReceiverRegistered) return
        val filter = IntentFilter(ACTION_SMS_SENT)
        ContextCompat.registerReceiver(
            this,
            smsSentReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isSmsReceiverRegistered = true
    }

    private fun unregisterSmsSentReceiver() {
        if (!isSmsReceiverRegistered) return
        try {
            unregisterReceiver(smsSentReceiver)
        } catch (_: Exception) {
        }
        isSmsReceiverRegistered = false
    }

    private fun updateStatus(status: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("flutter.last_sms_status", status)
            .putLong("flutter.last_sms_time", System.currentTimeMillis())
            .apply()
    }

    private fun removeLocationUpdates() {
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun cleanupAndStop() {
        handler.removeCallbacks(locationTimeoutRunnable)
        handler.removeCallbacks(smsAckTimeoutRunnable)
        removeLocationUpdates()
        unregisterSmsSentReceiver()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Phone Locator Active Request",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when an authorized SMS request is being processed"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(contentText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Personal Phone Locator")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(locationTimeoutRunnable)
        handler.removeCallbacks(smsAckTimeoutRunnable)
        removeLocationUpdates()
        unregisterSmsSentReceiver()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
