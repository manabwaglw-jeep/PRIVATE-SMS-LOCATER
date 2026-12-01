package com.example.phone_locator

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.util.Log

/**
 * SmsReceiver — Listens for incoming SMS at the Android OS level.
 *
 * Runs even when the Flutter app is closed or the phone is locked.
 * When an SMS arrives:
 * 1. Verifies that the locator is enabled.
 * 2. Checks if sender matches the authorized iPhone number (>= 7 digits).
 * 3. Checks if the message content matches the secret command.
 * 4. Enforces a 15-second cooldown to avoid duplicate replies.
 * 5. Starts LocationReplyService (foreground service) to acquire GPS & reply.
 */
class SmsReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "PhoneLocator"
        private const val PREFS_NAME = "FlutterSharedPreferences"
        private const val COOLDOWN_MS = 15_000L
        private const val MIN_PHONE_DIGITS = 7
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val sender = messages[0].displayOriginatingAddress ?: return
        val body = messages.joinToString("") { it.messageBody ?: "" }.trim()

        Log.d(TAG, "SMS received from: $sender")

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val authorizedPhone = (prefs.getString("flutter.authorized_phone", "") ?: "").trim()
        val secretCommand = (prefs.getString("flutter.secret_command", "FIND") ?: "FIND").trim()
        val locatorEnabled = prefs.getBoolean("flutter.locator_enabled", false)

        // Check 1: Is locator enabled and configured?
        if (!locatorEnabled || authorizedPhone.isEmpty() || secretCommand.isEmpty()) {
            Log.d(TAG, "Locator disabled or settings incomplete. Ignoring SMS.")
            return
        }

        // Check 2: Sender verification
        if (!isPhoneMatch(sender, authorizedPhone)) {
            Log.d(TAG, "Sender $sender not authorized. Ignoring.")
            return
        }

        // Check 3: Command verification
        if (!body.equals(secretCommand, ignoreCase = true)) {
            Log.d(TAG, "Message does not match secret command. Ignoring.")
            return
        }

        // Check 4: Cooldown to prevent duplicate carrier deliveries / spam
        val now = System.currentTimeMillis()
        val lastTrigger = prefs.getLong("flutter.last_reply_trigger_time", 0L)
        if (now - lastTrigger < COOLDOWN_MS) {
            Log.d(TAG, "Cooldown active (${(now - lastTrigger) / 1000}s). Ignoring duplicate request.")
            return
        }

        Log.d(TAG, "Authorized request verified from $sender. Starting LocationReplyService...")

        prefs.edit()
            .putString("flutter.last_sms_sender", sender)
            .putLong("flutter.last_sms_time", now)
            .putLong("flutter.last_reply_trigger_time", now)
            .putString("flutter.last_sms_status", "Authorized request received. Acquiring GPS...")
            .apply()

        val serviceIntent = Intent(context, LocationReplyService::class.java).apply {
            putExtra(LocationReplyService.EXTRA_RECIPIENT, sender)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }

    private fun isPhoneMatch(incoming: String, authorized: String): Boolean {
        val incomingDigits = incoming.replace(Regex("[^0-9]"), "")
        val authorizedDigits = authorized.replace(Regex("[^0-9]"), "")

        if (incomingDigits.length < MIN_PHONE_DIGITS || authorizedDigits.length < MIN_PHONE_DIGITS) {
            return false
        }

        val compareLen = minOf(10, incomingDigits.length, authorizedDigits.length)
        return incomingDigits.takeLast(compareLen) == authorizedDigits.takeLast(compareLen)
    }
}
