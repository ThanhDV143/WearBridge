<p align="center">
  <img src="master-docs/AppleToWearOS/icon-light.png" width="120" alt="WearBridge icon" />
</p>

# WearBridge

Mirror iPhone notifications to Wear OS watches over Bluetooth Low Energy using Apple's ANCS (Apple Notification Center Service) protocol. Fully local — no cloud relay, no companion phone app required.

```
iPhone (iOS 26)                       Wear OS Watch
┌─────────────────────┐               ┌──────────────────────────┐
│                     │               │                          │
│  System ANCS        │◄──BLE bond──►│  BLE Central / GATT      │
│  (built-in)         │               │  ANCS Protocol Parser    │
│                     │               │  Notification Manager    │
│                     │               │  Foreground Service      │
│                     │               │                          │
└─────────────────────┘               └──────────────────────────┘
```

## Features

- **Real-time notification mirroring** — messages, emails, calls, calendar alerts, and more
- **75+ app icon mappings** — WhatsApp, Slack, Gmail, Instagram, Telegram, Discord, and many more show their own icons (Material Design, 25% padded for Wear OS)
- **Incoming call overlay** — offers Answer on iPhone or Decline when iOS supplies the corresponding ANCS action. VoIP alerts outside the incoming call category require call wording and an explicit Answer action.
- **Notification filtering** — skips pre-existing notifications and repeated iPhone Phone app missed-call alerts. Separate chat notifications keep their own ANCS UIDs.
- **Heads-up overlays** — PRIORITY_HIGH + IMPORTANCE_HIGH channels for reliable notification popups
- **Music control** — the iPhone's playback is mirrored over Apple Media Service (AMS) as a Media3 session, so the watch's system media controls show the track and drive play/pause, next/previous and volume. No companion app needed
- **Auto-reconnection** — advertises for the saved iPhone after no-app pairing, including best-effort recovery after reboot. Pause persists across reboot.
- **Watch notification rules** — filter by category or app, hide previews, or choose silent or vibration-only delivery
- **No cloud dependency** — everything runs over local BLE

Bluetooth call audio and SMS over Classic Bluetooth are prototypes. See the [capability matrix](docs/no-companion/CAPABILITIES.md) for device verification status.

## Upstream Hardware Reports

| Device | Role |
|--------|------|
| iPhone 17 Pro Max (iOS 26) | Notification source |
| Google Pixel Watch 2 (Wear OS 5) | Primary watch |
| Samsung Galaxy Watch (Wear OS) | Secondary — same APK |
| OnePlus Watch 2 (Wear OS 5) | Community-tested ([#1](https://github.com/k97/WearBridge/issues/1)). No Telecom on this watch, so calls use the app's own call screen |

The Galaxy Watch6 Classic LTE, iPhone 16 Pro and Galaxy S22 Ultra setup is pending device testing. [Acceptance matrix](docs/no-companion/TEST-MATRIX.md)

## How It Works

ANCS is a system-level BLE service built into iOS. Any bonded BLE accessory can subscribe to iPhone notifications without needing an iOS app. The watch acts as a BLE central device and GATT client:

1. Watch advertises for pairing and bonds to the confirmed iPhone
2. Subscribes to ANCS characteristics (Data Source, then Notification Source)
3. Receives 8-byte notification events in real-time
4. Fetches notification attributes (title, message, app ID) via Control Point
5. Reassembles fragmented responses and posts native Android notifications

## Project Structure

```
├── wearos-app/          # Wear OS app (Kotlin, Jetpack Compose)
│   └── app/src/main/java/com/wearos/ancsbridge/
│       ├── ble/         # BLE scanning, connection, GATT callbacks
│       ├── ancs/        # ANCS protocol, service, Telecom ConnectionService
│       ├── model/       # Data classes
│       ├── ui/          # Compose UI + Material Icons (main, call screen)
│       └── viewmodel/   # ViewModel
│
├── ios-app/             # iOS companion app (Swift, optional)
│   └── AncsBridge/
│       ├── BLE/         # Peripheral + Central manager, watch detection
│       ├── Views/       # Single-screen status UI, How it Works
│       └── ViewModels/  # BLE view model
│
└── master-docs/         # Research notes and ANCS spec references
```

## Build

### Prebuilt from CI

Every push to `main` and every pull request is built by [GitHub Actions](https://github.com/k97/WearBridge/actions/workflows/ci.yml). Open a green run and download from **Artifacts**:

- `WearBridge-wearos-debug-apk`: install with `adb install -r app-debug.apk`
- `WearBridge-ios-unsigned-ipa`: unsigned, so re-sign it with your own Apple ID in a sideloading tool (AltStore, SideStore, Sideloadly)

Artifacts are kept for 14 days.

### Wear OS App

Needs JDK 17 and the Android SDK (platform 35).

```bash
cd wearos-app
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

Install on watch via ADB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Legacy iOS Companion

For legacy development, build the Wear OS APK with `./gradlew assembleDebug '-Pwearbridge.legacyCompanion=true'` (`.\gradlew.bat` in PowerShell) and open `ios-app/AncsBridge.xcodeproj` in Xcode. That build enables the legacy companion scan, Shortcut Quick Reply and optional App replies.

## Setup

1. Install WearBridge on the watch. Keep its existing Android pairing.
2. Open WearBridge on the watch, grant Nearby devices and Notifications, and choose **Pair iPhone → Pair Without App**.
3. **N0 (system Settings)**. During the two-minute pairing window, choose the watch in **iPhone Settings → Bluetooth** if it appears.
4. **N1 (one-time BLE tool)**. If the watch is missing in Settings, use nRF Connect on the iPhone to scan and connect to the watch while the pairing window is open. Close the tool after pairing.
5. Confirm the incoming device on the watch, accept the iPhone pairing prompt if shown, and enable **Share System Notifications** under **iPhone Settings → Bluetooth → ⓘ** next to the watch if available.

Use **Pause** to stop WearBridge reconnects and **Resume** to enable them again. **Forget iPhone** clears WearBridge's saved iPhone and Classic selection. System Bluetooth pairings stay in place. For Classic Bluetooth experiments, confirm the iPhone separately under **iPhone features → Paired iPhone** after ANCS setup.

In **Settings**, configure categories, previews, per-app behavior, session history and the iPhone media controls. **Export diagnostics** saves profile status and counters on the watch. For Bluetooth call, phonebook or SMS experiments and the diagnostics file path, see the [profile test instructions](docs/no-companion/PROFILE-RESEARCH.md).

## Supported Apps

75+ iOS apps are mapped with custom icons, including:

WhatsApp, iMessage, Gmail, Outlook, Slack, Discord, Telegram, Signal, Instagram, Threads, Facebook Messenger, Google Maps, Apple Music, YouTube, Uber, Uber Eats, Notion, GitHub, LinkedIn, Twitter/X, Apple Calendar, Apple Reminders, Apple Wallet, and many more.

Unknown apps fall back to category-based icons (phone for calls, envelope for email, etc.).

## Roadmap

Follow the [no-companion milestone status](docs/no-companion/STATUS.md) for implementation and test results. The [release readiness record](docs/no-companion/RELEASE-READINESS.md) tracks the internal build and device acceptance gates.

## Contributing

Contributions are welcome! Feel free to open issues or submit pull requests. CI runs the Wear OS unit tests and both builds on every pull request. If you have built something in a fork, please open a PR: fork branches aren't visible here unless you do.

## License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.
