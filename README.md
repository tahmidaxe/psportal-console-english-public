# PS Portal Console

Portal Console is an Android launcher and process manager for PlayStation Portal devices running Sony’s customized Android 13 firmware. The app (`cn.axi.psportal`) opens over the stock interface and stores its preferences in `/data`. It leaves the default launcher and system partition in place.

Download the [signed English release](https://github.com/tahmidaxe/psportal-console-english-public/releases/tag/v1.0.0-english) and verify it against the [SHA-256 checksum](docs/SHA256SUMS.txt). The [Android 13 verification report](docs/VERIFICATION.md) includes screenshots and records which features the emulator exercised.

![Portal Console on an Android 13 emulator with Moonlight installed](docs/screenshot-home.png)

## Using the console

Press **Volume Up and Volume Down together** to open the console from another app. The accessibility service waits 110 ms before treating a single held button as a volume adjustment. Press Back twice within two seconds to return to PS Portal Home.

The header shows free storage, battery level, time and the ADB address when available. Use touch, the D-pad or the analog sticks to navigate the four-column app grid.

| Action | Control |
| --- | --- |
| Open an app | Tap its card or press ✕ |
| Stop a running app | Select **Stop** or press □ in **Running** |
| Stop background apps | Select **Stop all** or press △ |
| Review an uninstall | Hold a card in **All apps** or press □ there. The confirmation dialog identifies the package and warns about local data. |
| Refresh the lists | Select **Refresh** or press L1 or R1 |
| Change screen timeout | Select **Timeout** to cycle through 1, 5, 10 and 30 minutes |
| Turn off the display | Select **Screen off** with the accessibility service connected |

The running list, stop controls and uninstaller use a Java ADB client connected to `127.0.0.1` over TLS. When Android changes the debugging port, the console uses mDNS to find it again. The **Ready** badge indicates that local ADB has been authorized. Disabling wireless ADB also disables its automatic restart.

### Sleep and restart

A short press of the power button puts the Portal to sleep. The upstream developer reports that Sony firmware prevents unsigned third-party apps from starting after a cold boot until the device’s existing bootstrap procedure runs again. Once the console opens, it restores the selected timeout, checks its accessibility binding and reapplies the wireless ADB preference. The service preserves Sony’s `KeyDispatchService` when rebinding.

### Wi-Fi checks

The **Wi-Fi check** control switches between the Android default and a profile for networks in mainland China. That profile uses `connect.rom.miui.com` and `connectivitycheck.platform.hicloud.com` and disables the HTTPS requirement for connectivity probes (`captive_portal_use_https=0`). It also supports the upstream ESP32 hotspot check. Reconnect Wi-Fi or restart for the change to take effect. The setting persists across restarts. Select **Wi-Fi check: China** again to restore the default before uninstalling.

## Build and signing

Use Android SDK 34, a compatible JDK and the included Gradle wrapper. In PowerShell, run the following commands from this folder.

```powershell
.\gradlew.bat assembleDebug assembleRelease lintDebug
```

Without custom signing, Android signs `app/build/outputs/apk/debug/app-debug.apk` with the local debug key and produces an unsigned release APK. For a signed release, put the following properties in the untracked `local.properties` file. In this project a relative keystore path is resolved from `app/`.

```properties
sdk.dir=C:/Android/Sdk
signing.storeFile=your.keystore
signing.storePassword=your_store_password
signing.keyAlias=your_key_alias
signing.keyPassword=your_key_password
```

Alternatively, set `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD`. Keep signing files and passwords out of version control. An installed version signed by someone else requires its original key for an in-place upgrade.

## First installation

Download the signed release and open PowerShell in its download folder. Use an existing authorized ADB connection to your Portal. Set the device serial to the value shown by `adb devices`.

```powershell
$device = "YOUR_PORTAL_ADB_SERIAL"
adb -s $device install -r .\Portal-Console-English-Release.apk
adb -s $device shell pm grant cn.axi.psportal android.permission.WRITE_SECURE_SETTINGS
adb -s $device shell appops set cn.axi.psportal GET_USAGE_STATS allow
adb -s $device shell appops set cn.axi.psportal WRITE_SETTINGS allow
adb -s $device shell am start -n cn.axi.psportal/.PortalLauncherActivity
```

An in-place update requires the same signing key as the installed copy. Android will reject a same-package update from a different signer. Preserve any existing data before replacing a copy signed by someone else.

Grant these permissions only to a build you trust. The secure settings permission lets the app manage wireless debugging, accessibility services and connectivity checks. The app registers its accessibility service alongside Sony’s service when it opens. Check the device’s wireless debugging prompt before approving a network.

If your Portal uses the upstream TCP bootstrap, the console can request registration of its own local ADB key. Run the following command using your existing authorized session and confirm the device prompt if one appears.

```powershell
adb -s $device shell am start -n cn.axi.psportal/.PortalLauncherActivity --ez trigger_tcp_pair true
```

The public key is logged under `PortalConsole` as `PORTAL_ADB_PUBKEY`. On devices that replace the authorized key list at each cold boot, use the existing Portal bootstrap procedure to preserve that key. Check for **Ready** and test **Refresh** after setup.

## Removal

Restore the default Wi-Fi check, choose your preferred screen timeout and turn off wireless debugging if you enabled it only for the console. Keep your authorized installation connection available for removal. Uninstalling the package also removes its accessibility service. Leave Sony’s accessibility service enabled.

```powershell
adb -s $device uninstall cn.axi.psportal
```

## Upstream source and license

The English build is based on [Axixi2233/psportal-console at commit 6481c4c](https://github.com/Axixi2233/psportal-console/commit/6481c4cbc228c5f99508041b82716d694ff22a71). The companion streaming client is available from the [Moonlight English repository](https://github.com/tahmidaxe/moonlight-android-english-public).

See the [MIT License](LICENSE).
