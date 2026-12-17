package com.example.phone_locator;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LocationReplyService — Android Foreground Service
 *
 * Triggered by SmsReceiver when an authorized SMS command arrives.
 * 1. Guards against overlapping requests and acquires a short WakeLock (35s max).
 * 2. Fast-path: if a fresh (<= 30s) accurate (<= 35m) fix is already cached, replies immediately
 *    without powering on the GPS radio.
 * 3. Otherwise requests GPS + Network location for up to 15s, with best-candidate / cached fallback.
 * 4. Sends a single-segment SMS with Google Maps coordinates, accuracy, battery %, and fix age.
 * 5. Releases WakeLock and stops itself cleanly after carrier ACK or timeout.
 */
public class LocationReplyService extends Service {

    private static final String TAG = "PhoneLocatorService";
    private static final String CHANNEL_ID = "phone_locator_service_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final String PREFS_NAME = "FlutterSharedPreferences";
    private static final String ACTION_SMS_SENT = "com.example.phone_locator.ACTION_SMS_SENT";
    private static final long LOCATION_TIMEOUT_MS = 15_000L;
    private static final long SMS_ACK_TIMEOUT_MS = 10_000L;
    private static final long WAKELOCK_TIMEOUT_MS = 35_000L;
    private static final long FRESH_FIX_MAX_AGE_MS = 30_000L;
    private static final long STALE_FIX_NOTE_MIN_AGE_MS = 60_000L;
    private static final float GOOD_ACCURACY_METERS = 35f;

    public static final String EXTRA_RECIPIENT = "extra_recipient";

    private LocationManager locationManager;
    private PowerManager.WakeLock wakeLock;
    private String recipientPhone;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean isHandlingRequest = false;
    private boolean isLocationResolved = false;
    private Location bestCandidateLocation;
    private String pendingSummary = "";
    private boolean isSmsReceiverRegistered = false;

    private final Runnable smsAckTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            Log.w(TAG, "Timed out waiting for carrier SMS ACK.");
            updateStatus("SMS submitted to " + recipientPhone + " (no carrier ACK within 10s)");
            cleanupAndStop();
        }
    };

    private final BroadcastReceiver smsSentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_SMS_SENT.equals(intent.getAction())) {
                return;
            }
            handler.removeCallbacks(smsAckTimeoutRunnable);

            int resultCode = getResultCode();
            int errorCode = intent.getIntExtra("errorCode", -1);
            switch (resultCode) {
                case Activity.RESULT_OK:
                    Log.d(TAG, "Carrier accepted SMS reply to " + recipientPhone);
                    updateStatus("Replied to " + recipientPhone + ": " + pendingSummary);
                    break;
                case SmsManager.RESULT_ERROR_NO_SERVICE:
                    Log.e(TAG, "SMS send failed: NO_SERVICE (errorCode=" + errorCode + ")");
                    updateStatus("Failed: No cellular service for SMS reply");
                    break;
                case SmsManager.RESULT_ERROR_RADIO_OFF:
                    Log.e(TAG, "SMS send failed: RADIO_OFF (errorCode=" + errorCode + ")");
                    updateStatus("Failed: Cellular radio is off");
                    break;
                default:
                    Log.e(TAG, "SMS send failed: resultCode=" + resultCode + ", errorCode=" + errorCode);
                    updateStatus(
                        "Failed: Carrier rejected SMS (code=" + resultCode + "/" + errorCode + "). "
                            + "Check SIM SMS balance or VoLTE SMS."
                    );
                    break;
            }
            cleanupAndStop();
        }
    };

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(@NonNull Location location) {
            if (isLocationResolved) {
                return;
            }

            if (bestCandidateLocation == null || location.getAccuracy() < bestCandidateLocation.getAccuracy()) {
                bestCandidateLocation = location;
            }

            boolean isAccurateEnough = location.hasAccuracy() && location.getAccuracy() <= GOOD_ACCURACY_METERS;
            if (LocationManager.GPS_PROVIDER.equals(location.getProvider()) && isAccurateEnough) {
                handleLocationObtained(location, false);
            } else if (isAccurateEnough
                && (locationManager == null || !locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER))) {
                handleLocationObtained(location, false);
            }
        }

        @Deprecated
        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}

        @Override
        public void onProviderEnabled(@NonNull String provider) {}

        @Override
        public void onProviderDisabled(@NonNull String provider) {}
    };

    private final Runnable locationTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isLocationResolved) {
                if (bestCandidateLocation != null) {
                    Log.d(TAG, "Timeout reached; using best candidate fix (" + bestCandidateLocation.getAccuracy() + "m).");
                    handleLocationObtained(bestCandidateLocation, false);
                } else {
                    Log.w(TAG, "GPS timeout reached without fresh fix. Trying last known location.");
                    fallbackToLastKnownLocation();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String incomingRecipient = intent != null ? intent.getStringExtra(EXTRA_RECIPIENT) : null;

        Notification notification = createNotification("Locating phone & sending SMS response...");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (incomingRecipient == null || incomingRecipient.trim().isEmpty()) {
            Log.e(TAG, "No recipient phone number provided. Stopping service.");
            cleanupAndStop();
            return START_NOT_STICKY;
        }

        if (isHandlingRequest) {
            Log.d(TAG, "Location request already in progress; ignoring overlapping trigger.");
            return START_NOT_STICKY;
        }

        isHandlingRequest = true;
        recipientPhone = incomingRecipient;
        acquireWakeLock();
        startLocationLookup();
        return START_NOT_STICKY;
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                return;
            }
            PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (powerManager != null) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "PhoneLocator::LocationWakeLock"
                );
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not acquire WakeLock: " + e.getMessage());
        }
    }

    private boolean hasLocationPermission() {
        boolean fine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED;
        return fine || coarse;
    }

    @SuppressLint("MissingPermission")
    @Nullable
    private Location getBestCachedLocation() {
        if (locationManager == null) {
            return null;
        }
        Location gpsLoc = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
        Location netLoc = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
        if (gpsLoc != null && netLoc != null) {
            return gpsLoc.getTime() >= netLoc.getTime() ? gpsLoc : netLoc;
        }
        return gpsLoc != null ? gpsLoc : netLoc;
    }

    @SuppressLint("MissingPermission")
    private void startLocationLookup() {
        handler.removeCallbacks(locationTimeoutRunnable);
        handler.removeCallbacks(smsAckTimeoutRunnable);
        isLocationResolved = false;
        bestCandidateLocation = null;

        if (!hasLocationPermission()) {
            Log.e(TAG, "Location permission not granted.");
            pendingSummary = "Location permission missing";
            sendSmsAndWaitAck(
                recipientPhone,
                "Phone Locator: Location permission is missing on this device."
            );
            return;
        }

        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);

        try {
            // Battery fast-path: reuse a fresh, accurate cached fix (<= 30s, <= 35m)
            Location cached = getBestCachedLocation();
            if (cached != null) {
                long ageMs = System.currentTimeMillis() - cached.getTime();
                if (ageMs >= 0 && ageMs <= FRESH_FIX_MAX_AGE_MS
                    && cached.hasAccuracy() && cached.getAccuracy() <= GOOD_ACCURACY_METERS) {
                    Log.d(TAG, "Using fresh cached fix (" + cached.getAccuracy() + "m, " + (ageMs / 1000) + "s old).");
                    handleLocationObtained(cached, false);
                    return;
                }
            }

            removeLocationUpdates();
            boolean requested = false;

            if (locationManager != null && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    0L,
                    0f,
                    locationListener,
                    Looper.getMainLooper()
                );
                requested = true;
            }

            if (locationManager != null && locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    0L,
                    0f,
                    locationListener,
                    Looper.getMainLooper()
                );
                requested = true;
            }

            if (!requested) {
                Log.w(TAG, "No location provider enabled. Attempting last known location.");
                fallbackToLastKnownLocation();
                return;
            }

            handler.postDelayed(locationTimeoutRunnable, LOCATION_TIMEOUT_MS);
        } catch (SecurityException e) {
            Log.e(TAG, "SecurityException requesting location: " + e.getMessage(), e);
            updateStatus("Failed: Location permission denied");
            cleanupAndStop();
        } catch (Exception e) {
            Log.e(TAG, "Error requesting location update: " + e.getMessage(), e);
            fallbackToLastKnownLocation();
        }
    }

    @SuppressLint("MissingPermission")
    private void fallbackToLastKnownLocation() {
        if (isLocationResolved) {
            return;
        }

        try {
            Location bestLoc = getBestCachedLocation();
            if (bestLoc != null) {
                handleLocationObtained(bestLoc, true);
            } else {
                pendingSummary = "GPS unavailable";
                sendSmsAndWaitAck(
                    recipientPhone,
                    "Phone Locator: Unable to acquire GPS lock. Please check if device GPS is enabled."
                );
            }
        } catch (SecurityException e) {
            Log.e(TAG, "SecurityException getting last known location: " + e.getMessage(), e);
            updateStatus("Failed: Location permission denied");
            cleanupAndStop();
        } catch (Exception e) {
            Log.e(TAG, "Failed to get last known location: " + e.getMessage(), e);
            cleanupAndStop();
        }
    }

    @Nullable
    private Integer getBatteryPercentage() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                int level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (level >= 0 && level <= 100) {
                    return level;
                }
            }
            Intent batteryIntent = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batteryIntent != null) {
                int rawLevel = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (rawLevel >= 0 && scale > 0) {
                    return (rawLevel * 100) / scale;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Nullable
    private static String formatAgeIfStale(long fixTimeMs) {
        long ageMs = System.currentTimeMillis() - fixTimeMs;
        if (ageMs < STALE_FIX_NOTE_MIN_AGE_MS) {
            return null;
        }
        long minutes = ageMs / 60_000L;
        if (minutes < 60) {
            return minutes + "m old";
        }
        long hours = minutes / 60;
        return hours + "h old";
    }

    private void handleLocationObtained(Location location, boolean isCachedFallback) {
        if (isLocationResolved) {
            return;
        }
        isLocationResolved = true;
        handler.removeCallbacks(locationTimeoutRunnable);
        removeLocationUpdates();

        String lat = String.format(Locale.US, "%.6f", location.getLatitude());
        String lon = String.format(Locale.US, "%.6f", location.getLongitude());

        List<String> metaParts = new ArrayList<>();
        if (location.hasAccuracy()) {
            metaParts.add("~" + Math.round(location.getAccuracy()) + "m");
        }
        Integer battery = getBatteryPercentage();
        if (battery != null) {
            metaParts.add("Battery " + battery + "%");
        }
        if (isCachedFallback) {
            String ageLabel = formatAgeIfStale(location.getTime());
            if (ageLabel != null) {
                metaParts.add(ageLabel);
            }
        }

        String details = metaParts.isEmpty() ? "" : " (" + String.join(", ", metaParts) + ")";
        String mapsUrl = "https://maps.google.com/?q=" + lat + "," + lon;

        pendingSummary = "(" + lat + ", " + lon + ")" + details;
        String replyMessage = "My Phone Location" + details + ": " + mapsUrl;
        sendSmsAndWaitAck(recipientPhone, replyMessage);
    }

    @SuppressWarnings("deprecation")
    private SmsManager getDefaultSmsManager() {
        SmsManager baseManager;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            baseManager = getApplicationContext().getSystemService(SmsManager.class);
        } else {
            baseManager = SmsManager.getDefault();
        }

        int defaultSubId = SubscriptionManager.getDefaultSmsSubscriptionId();
        if (defaultSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && baseManager != null) {
                return baseManager.createForSubscriptionId(defaultSubId);
            } else {
                return SmsManager.getSmsManagerForSubscriptionId(defaultSubId);
            }
        }
        return baseManager;
    }

    private void sendSmsAndWaitAck(String to, String message) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "SEND_SMS permission not granted.");
            updateStatus("Failed: SEND_SMS permission missing");
            cleanupAndStop();
            return;
        }

        try {
            registerSmsSentReceiver();

            PendingIntent sentIntent = PendingIntent.getBroadcast(
                this,
                0,
                new Intent(ACTION_SMS_SENT).setPackage(getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            SmsManager smsManager = getDefaultSmsManager();
            if (smsManager == null) {
                updateStatus("Failed: SmsManager unavailable");
                cleanupAndStop();
                return;
            }

            ArrayList<String> parts = smsManager.divideMessage(message);
            if (parts.size() <= 1) {
                smsManager.sendTextMessage(to, null, message, sentIntent, null);
            } else {
                ArrayList<PendingIntent> sentIntents = new ArrayList<>(parts.size());
                sentIntents.add(sentIntent);
                smsManager.sendMultipartTextMessage(to, null, parts, sentIntents, null);
            }

            Log.d(TAG, "SMS submitted to " + to + ", waiting for carrier ACK...");
            handler.postDelayed(smsAckTimeoutRunnable, SMS_ACK_TIMEOUT_MS);
        } catch (Exception e) {
            Log.e(TAG, "Failed to submit SMS reply to " + to + ": " + e.getMessage(), e);
            updateStatus("Failed to send SMS reply: " + e.getMessage());
            cleanupAndStop();
        }
    }

    private void registerSmsSentReceiver() {
        if (isSmsReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(ACTION_SMS_SENT);
        ContextCompat.registerReceiver(
            this,
            smsSentReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        );
        isSmsReceiverRegistered = true;
    }

    private void unregisterSmsSentReceiver() {
        if (!isSmsReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(smsSentReceiver);
        } catch (Exception ignored) {
        }
        isSmsReceiverRegistered = false;
    }

    private void updateStatus(String status) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
            .putString("flutter.last_sms_status", status)
            .putLong("flutter.last_sms_time", System.currentTimeMillis())
            .apply();
    }

    private void removeLocationUpdates() {
        try {
            if (locationManager != null) {
                locationManager.removeUpdates(locationListener);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void cleanupAndStop() {
        isHandlingRequest = false;
        handler.removeCallbacks(locationTimeoutRunnable);
        handler.removeCallbacks(smsAckTimeoutRunnable);
        removeLocationUpdates();
        unregisterSmsSentReceiver();
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Phone Locator Active Request",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Shows when an authorized SMS request is being processed");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification createNotification(String contentText) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Personal Phone Locator")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build();
    }

    @Override
    public void onDestroy() {
        isHandlingRequest = false;
        handler.removeCallbacks(locationTimeoutRunnable);
        handler.removeCallbacks(smsAckTimeoutRunnable);
        removeLocationUpdates();
        unregisterSmsSentReceiver();
        releaseWakeLock();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
