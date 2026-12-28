# Portal Console verification

Portal Console 1.0.0 opened in English on an Android 13 emulator set to Simplified Chinese. The [signed APK](https://github.com/tahmidaxe/psportal-console-english-public/releases/download/v1.0.0-english/Portal-Console-English-Release.apk) uses package ID `cn.axi.psportal`, version code 1 and a dedicated release certificate. Follow the [installation guide](../README.md#first-installation) for the permissions required by the console.

## Signed release on Android 13

The emulator ran API 33 and x86_64 at 1920 × 1080 in landscape. A fresh install and a subsequent in-place reinstall both accepted the signed release. SHA-256 checks confirmed that the installed APK matched the release asset at each step. The test granted the console secure settings, usage access and write settings permissions, then used the companion English Moonlight build as the process the console would manage.

![Portal Console detects the emulator's wireless debugging port and lists Moonlight](verification/signed-api33/01-running.png)

The address in the header belongs to the emulator's virtual network. The port was assigned by Android when wireless debugging started.

| Check | Observed result |
| --- | --- |
| [Wireless debugging and process list](verification/signed-api33/01-running.png) | The console discovered the emulator's wireless debugging port and listed Moonlight under **Running**. |
| [Timeout control](verification/signed-api33/02-timeout.png) | The timeout changed from five to ten minutes. The test checked all four presets against Android's value and restored the original five minutes. |
| [Refresh](verification/signed-api33/03-refresh.png) | The list reported the running Moonlight process. |
| [Stop](verification/signed-api33/04-stopped.png) | Moonlight stopped and its entry disappeared from the running list. |
| [Cancel uninstall](verification/signed-api33/05-cancel.png) | The dialog identified the correct app and package. Cancel left it installed. |
| [Relaunch](verification/signed-api33/06-restarted.png) | The console launched Moonlight from its app grid. Moonlight then reappeared under **Running**. |
| [Turn off wireless debugging](verification/signed-api33/07-wireless-off.png) | Android reported that wireless debugging was off. |

The [test result](verification/signed-api33/results.json) records all seven checks. The [final emulator state](verification/signed-api33/final-state.txt) reports zero crashes and zero application-not-responding events for the two apps.

## Earlier build and emulator tests

Clean Gradle builds completed for both [debug and release](verification/clean-portal.log). Debug and release lint each reported zero errors and 15 warnings. Two runs of the [instrumentation probe](verification/debug-api33/instrumentation.txt) each passed 53 checks on time formatting, pluralization, error strings, navigation and process parsing. The four synthetic loopback exchanges in each run used sample package names. The live emulator tests below exercised Android's own ADB daemon.

| Scenario | Observed result |
| --- | --- |
| Missing permissions | The console showed English prompts when [wireless debugging](verification/debug-api33/portal-no-adb.png), [timeout changes](verification/debug-api33/portal-no-settings.png), [screen lock](verification/debug-api33/portal-no-lock.png) or [app stopping](verification/debug-api33/portal-no-stop.png) needed authorization. |
| Display timeout and startup | The selected timeout persisted after the emulator rebooted. |
| Accessibility shortcut | Sending both emulated volume keys opened the console from Android's launcher. The [service log](verification/debug-api33/volume-shortcut.txt) records the activity launch. |
| Wi-Fi check | The [China preset](verification/debug-api33/portal-china.png) set the configured probe values. Returning to the default cleared those values. This test checked Android settings. |
| Stop all | The [bulk action](verification/debug-api33/portal-stop-all.png) stopped the only other installed test app. |
| Uninstall and reinstall | Android [removed the disposable Moonlight copy](verification/debug-api33/portal-uninstalled.png) after confirmation. Reinstalling brought it back in English. See the [live ADB log](verification/debug-api33/live-console.log). |

Sony's firmware, boot-time key persistence, hardware volume buttons and regional network connectivity require device testing. The emulator accepted its own loopback connection without a Sony-specific authorization prompt.

## APK identity and build results

The [package audit](verification/signed-api33/audit.json) verified that all 12 payload entries matched the original unsigned build and the APK was aligned, non-debuggable and signed with schemes v2 and v3. See the [Android signing tool output](verification/signed-api33/apksigner.txt), [public release certificate](verification/signed-api33/Portal-Console-public.pem), [first install](verification/signed-api33/install.txt) and [reinstall results](verification/signed-api33/reinstall.txt).

To check the download in PowerShell, run the following and compare the output with [SHA256SUMS.txt](SHA256SUMS.txt).

```powershell
Get-FileHash -Algorithm SHA256 .\Portal-Console-English-Release.apk
```

With Android Build Tools 34.0.0 on the path, verify the signature with the following command.

```powershell
apksigner verify --verbose --print-certs Portal-Console-English-Release.apk
```

See the [build commands](../README.md#build-and-signing), [debug lint report](verification/lint-results-debug.txt) and [release lint report](verification/lint-results-release.txt).
