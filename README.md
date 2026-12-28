# PS Portal Console English

Portal Console is a lightweight launcher and process manager for PlayStation Portal devices set up to run Android apps. The English 1.1.0 release follows [Axixi’s December 28 update](https://github.com/Axixi2233/psportal-console/commit/db292103d4e2570d065e3c62ef8aefb87246ac03). It adds a Quick Menu, app sorting, a redesigned launcher and icon, and a temporary LAN installer.

- [Download the signed English APK](https://github.com/tahmidaxe/psportal-console-english-public/releases/tag/v1.1.0-english)
- [Read the Android 13 verification report](docs/VERIFICATION.md)
- [Install Moonlight (Axixi) English](https://github.com/tahmidaxe/moonlight-android-english-public/releases)

![Portal Console 1.1.0 on the Android 13 test emulator](docs/verification/v1.1.0/01-home.png)

## First installation

Use an existing authorized ADB connection to the intended Portal. Install the signed APK and grant the permissions needed for its controls. The secure settings grant lets Portal Console manage its accessibility service and wireless debugging. Usage access supports the running-app list, and write settings access supports display settings.

```powershell
$portal = 'YOUR_PORTAL_ADB_SERIAL'
adb -s $portal install -r .\Portal-Console-English-Release.apk
adb -s $portal shell pm grant cn.axi.psportal android.permission.WRITE_SECURE_SETTINGS
adb -s $portal shell appops set cn.axi.psportal GET_USAGE_STATS allow
adb -s $portal shell appops set cn.axi.psportal WRITE_SETTINGS allow
adb -s $portal shell am start -n cn.axi.psportal/.PortalLauncherActivity
```

The previous English release uses the same signing key and package ID. An in-place update from that release preserves its data. If Android reports a signature conflict with a build from another publisher, keep that installation until you have backed up the data you need. [Android Debug Bridge installation reference](https://developer.android.com/tools/adb#move)

Sony-specific startup and authorization behavior depends on the device firmware. This build was verified on an Android 13 emulator. Use a Portal that already permits authorized app installation.

## Launcher and Quick Menu

The **Running** and **All apps** headings stay in view as you scroll. Tap an app to launch it. Use **Stop** to end an individual process, or **Stop all** for the running list. Long-press an app in **All apps** to review an uninstall. Use the sorting button to cycle through recent use, install date, and name. Portal Console remembers the selected order.

Open **Quick Menu** from the launcher or swipe left from the top-right edge in a supported foreground app. It provides brightness and volume, timeout settings, wireless debugging, screen lock, and system navigation. The overlay yields to the Sony interface on matching screen packages. Press both volume buttons together to open the console. The app’s emulator tests cover the parts that run on standard Android. Sony interface behavior and physical controls require a Portal test.

## Install an APK over the local network

Connect the Portal and a browser device to the same trusted LAN. Enable and authorize the console’s loopback wireless ADB connection. Select **Install app** to open **Install apps over Wi-Fi**. Scan the session QR code or enter the displayed address, then choose an APK from a publisher you trust. Check the file and Android package name on the Portal. Select **Approve install** to continue or **Decline** to discard the upload. Close the install screen when finished.

The installer serves a fresh session link each time it opens and uses plain HTTP on the LAN. Keep the QR code and browser address private. Closing the panel or leaving the app ends the upload session. Android may finish an installation it has already accepted. Android’s package signature rules apply to updates. Leave the upstream Wi-Fi validation setting at **Default** unless you specifically need the alternative. That option changes the connectivity check endpoints and disables HTTPS for those checks.

## Build and sign

Use JDK 21, Android SDK Platform 34, and the included Gradle wrapper.

```powershell
.\gradlew.bat :app:assembleRelease :app:lintRelease
```

Without signing configuration this produces an unsigned release APK. Use your private release keystore through local Gradle properties or the `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD` environment variables. An in-place update requires the same signing certificate as the installed package.

## Source and license

This English build is based on [Axixi2233/psportal-console](https://github.com/Axixi2233/psportal-console) and distributed under the [MIT License](LICENSE). The source history includes the upstream 1.1.0 release and its follow-up UI fixes. The permissions and software installed on a physical device remain under its owner's control.
