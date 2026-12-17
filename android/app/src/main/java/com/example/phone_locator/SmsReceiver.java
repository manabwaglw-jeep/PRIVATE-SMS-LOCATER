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
 * Runs even when the Flutter app is closed or the phone is locked.
 * When an SMS arrives:
 * 1. Verifies that the locator is enabled.
 * 2. Checks if sender matches the authorized phone number (>= 7 digits).
 * 3. Checks if the message content matches the secret command.
 * 4. Enforces a 15-second cooldown to avoid duplicate replies.
 * 5. Starts LocationReplyService (foreground service) to acquire GPS & reply.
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

        SmsMessage[] messages = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (messages == null || messages.length == 0) {
            return;
        }

        String sender = messages[0].getDisplayOriginatingAddress();
        if (sender == null || sender.isEmpty()) {
            return;
        }

        StringBuilder bodyBuilder = new StringBuilder();
        for (SmsMessage part : messages) {
            if (part != null && part.getMessageBody() != null) {
                bodyBuilder.append(part.getMessageBody());
            }
        }
        String body = bodyBuilder.toString().trim();

        Log.d(TAG, "SMS received from: " + sender);

        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String authorizedPhone = prefs.getString("flutter.authorized_phone", "");
        String secretCommand = prefs.getString("flutter.secret_command", "FIND");
        boolean locatorEnabled = prefs.getBoolean("flutter.locator_enabled", false);

        authorizedPhone = authorizedPhone != null ? authorizedPhone.trim() : "";
        secretCommand = secretCommand != null ? secretCommand.trim() : "FIND";

        // Check 1: Is locator enabled and configured?
        if (!locatorEnabled || authorizedPhone.isEmpty() || secretCommand.isEmpty()) {
            Log.d(TAG, "Locator disabled or settings incomplete. Ignoring SMS.");
            return;
        }

        // Check 2: Sender verification
        if (!isPhoneMatch(sender, authorizedPhone)) {
            Log.d(TAG, "Sender " + sender + " not authorized. Ignoring.");
            return;
        }

        // Check 3: Command verification
        if (!body.equalsIgnoreCase(secretCommand)) {
            Log.d(TAG, "Message does not match secret command. Ignoring.");
            return;
        }

        // Check 4: Cooldown to prevent duplicate carrier deliveries / spam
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

    private boolean isPhoneMatch(String incoming, String authorized) {
        String incomingDigits = incoming.replaceAll("[^0-9]", "");
        String authorizedDigits = authorized.replaceAll("[^0-9]", "");

        if (incomingDigits.length() < MIN_PHONE_DIGITS || authorizedDigits.length() < MIN_PHONE_DIGITS) {
            return false;
        }

        int compareLen = Math.min(10, Math.min(incomingDigits.length(), authorizedDigits.length()));
        String incomingSuffix = incomingDigits.substring(incomingDigits.length() - compareLen);
        String authorizedSuffix = authorizedDigits.substring(authorizedDigits.length() - compareLen);

        return incomingSuffix.equals(authorizedSuffix);
    }
}
