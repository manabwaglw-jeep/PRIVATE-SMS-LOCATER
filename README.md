# Personal Phone Locator

A private Flutter + Android application for locating your own Android phone via an authorized SMS command.

## Internal System Architecture

![Internal System Architecture](docs/system_architecture.jpg)

## How It Works

1. Configure your **Authorized Phone Number** and **Secret SMS Command** in the app and toggle **Locator Active** on.
2. When an incoming SMS arrives, `SmsReceiver` (`BroadcastReceiver`) wakes up at the Android OS level—even if the app is closed—and verifies:
   - The locator is enabled.
   - The sender matches the authorized phone number.
   - The message matches the secret command.
   - A 15-second cooldown prevents duplicate replies.
3. `LocationReplyService` (a foreground `location` service) shows a transparent notification, acquires GPS/network coordinates, and replies with a Google Maps link:
   `My Phone Location (~15m): https://maps.google.com/?q=<lat>,<lon>`
4. The service stops itself and releases its WakeLock immediately after sending to minimize battery usage.

## Key Android 13+ Requirements

- `RECEIVE_SMS` & `SEND_SMS`
- `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, & `ACCESS_BACKGROUND_LOCATION` (**Allow all the time**)
- `POST_NOTIFICATIONS`
- `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_LOCATION`
- Battery optimization set to **Unrestricted**

## Development

```bash
flutter pub get
flutter test
flutter run
```
