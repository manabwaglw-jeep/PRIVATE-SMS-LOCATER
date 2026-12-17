# Personal Phone Locator

A private Flutter + Android application for locating your own Android phone via an authorized SMS command.

## Download for Android

> **Note:** Open download links in **Google Chrome** (avoid WhatsApp/Messenger in-app browsers, which often block `.apk` downloads). When Chrome prompts *"File might be harmful"*, tap **Download anyway**.

- **Most Android phones (Recommended, smaller ~18 MB download):**  
  [Download `phone-locator-arm64.apk`](https://github.com/manabwaglw-jeep/PRIVATE-SMS-LOCATER/releases/latest/download/phone-locator-arm64.apk)
- **Universal APK (works on all Android CPUs):**  
  [Download `phone-locator-universal.apk`](https://github.com/manabwaglw-jeep/PRIVATE-SMS-LOCATER/releases/latest/download/phone-locator-universal.apk)
- **All releases:**  
  https://github.com/manabwaglw-jeep/PRIVATE-SMS-LOCATER/releases/latest

### Android 13+ Install Steps
1. Open the downloaded `.apk` file and allow **Install unknown apps** if prompted (tap **More details → Install anyway** if Google Play Protect asks).
2. If **SMS** permissions are greyed out on Android 13+, open **Settings → Apps → Phone Locator → `⋮` (top-right) → Allow restricted settings**, then return to the app.
3. Tap **Grant All Permissions**, tap **Allow Unrestricted Battery**, enter your trusted sender phone number and secret command, tap **Save Settings**, and switch **Locator Active** ON.

## Internal System Architecture

![Internal System Architecture](docs/system_architecture.jpg)

## How It Works

1. Configure your **Authorized Phone Number** and **Secret SMS Command** in the app and toggle **Locator Active** on.
2. When an incoming SMS arrives, `SmsReceiver` (`BroadcastReceiver`) wakes up at the Android OS level—even if the app is closed—and verifies:
   - The locator is enabled.
   - The sender matches the authorized phone number.
   - The message matches the secret command.
   - A 15-second cooldown prevents duplicate replies.
3. `LocationReplyService` (`LocationReplyService.java`, a foreground `location` service) shows a transparent notification, acquires GPS/network coordinates + battery %, and replies with a Google Maps link:
   `My Phone Location (~15m, Battery 62%): https://maps.google.com/?q=<lat>,<lon>`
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
