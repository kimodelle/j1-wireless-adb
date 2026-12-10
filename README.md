# Wireless ADB for the Snapmaker J1

A small Android app that turns adb over Wi-Fi on and off from the printer screen.
The stock image has no such option: adbd only listens on TCP when the property
`service.adb.tcp.port` is set before the daemon starts.

**This application requires root.** Root is used to write `/data/misc/adb/adb_keys`,
so the printer can trust a computer without the "Allow USB debugging?" window, which this
image never shows. Without root the port still opens, but every computer is refused.

## How it works

- `On` sets `service.adb.tcp.port=5555`, restarts adbd and then connects to port 5555 to
  prove that it answers.
- `Off` clears the property and stops the daemon.
- `Check` re-reads the state and asks su again.
- `Diagnose` only reads: flags, the adbd binary, the init line, the crash buffer, the main
  log and the kernel log. It never stops adbd, so the session that runs it stays up.
- `Trust PC` listens once on port 8765 for `~/.android/adbkey.pub`, shows the key
  fingerprint and the sender address, then writes the key as root.

## Install

The manifest declares `sharedUserId="android.uid.shell"`, so the APK must be signed with the
platform key of the image and installed as a system-adjacent app (any platform signer will
do). A debug-signed APK is refused.

```
adb install -r j1wirelessadb-<version>.apk
adb shell am start -n com.snapmaker.j1wirelessadb/.MainActivity
```

## Build

Needs JDK 8 and Android SDK 28 with build-tools 28.0.3.

```
JAVA_HOME=/path/to/jdk8 ANDROID_HOME=/path/to/android-sdk ./gradlew :wirelessadb:assembleDebug
```

Then sign the debug APK with your platform key (`apksigner sign --key platform.pk8
--cert platform.x509.pem`). Keep v2 signing only: a v1 signature re-packs the zip and can
break the alignment.

## Screens

Left pane: state, address, connect command, root state, SELinux mode, adbd state, the port
property, the number of trusted keys. Right pane: every command the app ran, with its real
result, and it follows the newest line.

## License

MIT. You may use, change and share this app, also commercially, if you keep the copyright
notice. The license covers this app's code only. It does not give you the Snapmaker platform
key, and it does not change the printer's firmware license.
