package com.example.phone_locator;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.util.Log;

/**
 * SmsReceiver — Listens for incoming SMS at the Android OS level.
 *
 * Optimized for low overhead on the broadcast thread:
 * 1. Returns immediately if locator is disabled or unconfigured before parsing SMS bodies.
 * 2. Matches sender digits without compiling regex patterns.
 * 3. Verifies secret command and 15-second anti-spam cooldown.
 * 4. Starts LocationReplyService (foreground service) to acquire GPS & reply.
 */
public class SmsReceiver extends BroadcastReceiver {

    private static final String TAG = "PhoneLocator";
    private static final String PREFS_NAME = "FlutterSharedPreferences";
    private static final long COOLDOWN_MS = 15_000L;
    private static final int MIN_PHONE_DIGITS = 7;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) {
            return;
        }

        // Fast early-exit before extracting/joining SMS PDUs
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!prefs.getBoolean("flutter.locator_enabled", false)) {
            return;
        }

        String authorizedPhone = prefs.getString("flutter.authorized_phone", "");
        String secretCommand = prefs.getString("flutter.secret_command", "FIND");
        authorizedPhone = authorizedPhone != null ? authorizedPhone.trim() : "";
        secretCommand = secretCommand != null ? secretCommand.trim() : "FIND";

        if (authorizedPhone.isEmpty() || secretCommand.isEmpty()) {
            Log.d(TAG, "Settings incomplete. Ignoring SMS.");
            return;
        }

        SmsMessage[] messages = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (messages == null || messages.length == 0) {
            return;
        }

        String sender = messages[0].getDisplayOriginatingAddress();
        if (sender == null || sender.isEmpty()) {
            return;
        }

        // Check sender before concatenating multi-part SMS text
        if (!isPhoneMatch(sender, authorizedPhone)) {
            return;
        }

        StringBuilder bodyBuilder = new StringBuilder();
        for (SmsMessage part : messages) {
            if (part != null && part.getMessageBody() != null) {
                bodyBuilder.append(part.getMessageBody());
            }
        }
        String body = bodyBuilder.toString().trim();

        if (!body.equalsIgnoreCase(secretCommand)) {
            Log.d(TAG, "Message does not match secret command. Ignoring.");
            return;
        }

        long now = System.currentTimeMillis();
        long lastTrigger = prefs.getLong("flutter.last_reply_trigger_time", 0L);
        if (now - lastTrigger < COOLDOWN_MS) {
            Log.d(TAG, "Cooldown active (" + ((now - lastTrigger) / 1000) + "s). Ignoring duplicate request.");
            return;
        }

        Log.d(TAG, "Authorized request verified from " + sender + ". Starting LocationReplyService...");

        prefs.edit()
            .putString("flutter.last_sms_sender", sender)
            .putLong("flutter.last_sms_time", now)
            .putLong("flutter.last_reply_trigger_time", now)
            .putString("flutter.last_sms_status", "Authorized request received. Acquiring GPS...")
            .apply();

        Intent serviceIntent = new Intent(context, LocationReplyService.class);
        serviceIntent.putExtra(LocationReplyService.EXTRA_RECIPIENT, sender);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent);
        } else {
            context.startService(serviceIntent);
        }
    }

    private static String extractDigits(String input) {
        StringBuilder digits = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        return digits.toString();
    }

    private boolean isPhoneMatch(String incoming, String authorized) {
        String incomingDigits = extractDigits(incoming);
        String authorizedDigits = extractDigits(authorized);

        if (incomingDigits.length() < MIN_PHONE_DIGITS || authorizedDigits.length() < MIN_PHONE_DIGITS) {
            return false;
        }

        int compareLen = Math.min(10, Math.min(incomingDigits.length(), authorizedDigits.length()));
        return incomingDigits.regionMatches(
            incomingDigits.length() - compareLen,
            authorizedDigits,
            authorizedDigits.length() - compareLen,
            compareLen
        );
    }
}
