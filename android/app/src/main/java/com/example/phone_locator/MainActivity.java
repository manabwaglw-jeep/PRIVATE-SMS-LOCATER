package com.example.phone_locator;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import androidx.annotation.NonNull;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.MethodChannel;
import java.util.HashMap;
import java.util.Map;

/**
 * MainActivity — The entry point for the Flutter app on Android.
 *
 * Sets up a MethodChannel so the Flutter UI (Dart) can:
 * - Read the last SMS event logged by SmsReceiver/LocationReplyService
 * - Check and request Battery Optimization exemption (Unrestricted mode on Samsung)
 */
public class MainActivity extends FlutterActivity {

    private static final String CHANNEL = "com.example.phone_locator/sms";

    @Override
    public void configureFlutterEngine(@NonNull FlutterEngine flutterEngine) {
        super.configureFlutterEngine(flutterEngine);

        new MethodChannel(flutterEngine.getDartExecutor().getBinaryMessenger(), CHANNEL)
            .setMethodCallHandler((call, result) -> {
                switch (call.method) {
                    case "getLastSmsEvent": {
                        SharedPreferences prefs = getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE);
                        String sender = prefs.getString("flutter.last_sms_sender", null);
                        long time = prefs.getLong("flutter.last_sms_time", 0L);
                        String status = prefs.getString("flutter.last_sms_status", null);

                        if (sender != null && time > 0L) {
                            Map<String, Object> payload = new HashMap<>();
                            payload.put("sender", sender);
                            payload.put("time", time);
                            payload.put("status", status);
                            result.success(payload);
                        } else {
                            result.success(null);
                        }
                        break;
                    }
                    case "isIgnoringBatteryOptimizations": {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                            result.success(pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
                        } else {
                            result.success(true);
                        }
                        break;
                    }
                    case "requestIgnoreBatteryOptimizations": {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            try {
                                Intent intent = new Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + getPackageName())
                                );
                                startActivity(intent);
                                result.success(true);
                            } catch (Exception e) {
                                Intent fallback = new Intent(
                                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                );
                                startActivity(fallback);
                                result.success(true);
                            }
                        } else {
                            result.success(true);
                        }
                        break;
                    }
                    default:
                        result.notImplemented();
                        break;
                }
            });
    }
}
