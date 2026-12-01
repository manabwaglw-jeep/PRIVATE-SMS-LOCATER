package com.example.phone_locator

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * MainActivity — The entry point for the Flutter app on Android.
 *
 * Sets up a MethodChannel so the Flutter UI (Dart) can:
 * - Read the last SMS event logged by SmsReceiver/LocationReplyService
 * - Check and request Battery Optimization exemption (Unrestricted mode on Samsung)
 */
class MainActivity : FlutterActivity() {

    companion object {
        private const val CHANNEL = "com.example.phone_locator/sms"
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getLastSmsEvent" -> {
                        val prefs = getSharedPreferences(
                            "FlutterSharedPreferences",
                            MODE_PRIVATE
                        )
                        val sender = prefs.getString("flutter.last_sms_sender", null)
                        val time = prefs.getLong("flutter.last_sms_time", 0)
                        val status = prefs.getString("flutter.last_sms_status", null)

                        if (sender != null && time > 0) {
                            result.success(mapOf(
                                "sender" to sender,
                                "time" to time,
                                "status" to status
                            ))
                        } else {
                            result.success(null)
                        }
                    }

                    "isIgnoringBatteryOptimizations" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val pm = getSystemService(POWER_SERVICE) as PowerManager
                            result.success(pm.isIgnoringBatteryOptimizations(packageName))
                        } else {
                            result.success(true)
                        }
                    }

                    "requestIgnoreBatteryOptimizations" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            try {
                                val intent = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:$packageName")
                                )
                                startActivity(intent)
                                result.success(true)
                            } catch (e: Exception) {
                                val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                startActivity(fallback)
                                result.success(true)
                            }
                        } else {
                            result.success(true)
                        }
                    }

                    else -> result.notImplemented()
                }
            }
    }
}
