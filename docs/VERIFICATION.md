# Portal Console 1.1.0 verification

This English release incorporates seven upstream commits after the previous 1.0.0 baseline. The main 1.1.0 change added the redesigned launcher, Quick Menu, sorting, and LAN APK installer. A follow-up moved the section headings outside their scroll containers and revised the action bar. The English build includes both changes. [Upstream comparison](https://github.com/Axixi2233/psportal-console/compare/6481c4cbc228c5f99508041b82716d694ff22a71...db292103d4e2570d065e3c62ef8aefb87246ac03)

## Build and signed upgrade

| Check | Result |
| --- | --- |
| Application ID and version | `cn.axi.psportal`, 1.1.0, version code 2 |
| Build and lint | `:app:assembleRelease` passed. Release lint reported zero errors and 31 warnings. |
| APK verification | ZIP alignment and Android APK signature schemes v2 and v3 passed. The certificate SHA-256 matches English 1.0.0. |
| Package contents | All 18 non-signature entries matched the unsigned release. The application is a release build. |
| In-place upgrade | Android 13 accepted the APK over 1.0.0. The first-install timestamp and saved 10-minute timeout were retained. The installed APK hash matched the release asset. |

The baseline lint run found missing version information around the Android 13 shader and an Android 10 usage-check API called on older Android versions. The release annotates the shader class, which is constructed only on Android 13 or later, and restores the compatible usage-check path on Android 8 and 9.

## Android 13 emulator retest

The signed APK was tested on a landscape Android 13 emulator with its system language set to Simplified Chinese. The app rendered in English. The LAN installer checks used a local test APK without permissions or networking. Installation data, private session links, and QR codes are excluded from the published evidence.

The installer in this edition requires the current session link and approval on the Portal. The approval card displays the uploaded file and the Android package name before handing the file to Android. The listener closes when the panel closes or the activity leaves the foreground. Use this plain-HTTP workflow on a trusted LAN.

| Tested behavior | What the emulator confirmed |
| --- | --- |
| Quick Menu | The top-right gesture opened it over Moonlight, and dismissing it kept Moonlight in the foreground. All four timeout settings were applied. [Screenshot](verification/v1.1.0/07-quick-menu-over-moonlight.png) |
| Launcher | The section headings sat outside the scroll containers. All three sort orders cycled, and the chosen order survived a restart. [Screenshot](verification/v1.1.0/04-name-sort.png) |
| Process controls | Wireless ADB discovered the emulator port. Refresh, Stop, Stop all, uninstall cancellation, and relaunch worked with the two test apps. [Running list](verification/v1.1.0/05-running.png) · [Uninstall confirmation](verification/v1.1.0/06-uninstall-confirmation.png) |
| Wi-Fi installer | The server rejected a request without the session link and rejected an invalid file. Declining a valid upload left the test app uninstalled. Approving it installed the app. Closing the panel stopped the listener, and reopening rejected the old session. [Installed test app](verification/v1.1.0/03-after-upload.png) |
| Stability | The emulator logged no crashes or unresponsive-app events for Portal Console or Moonlight. |

[Full checklist](verification/v1.1.0/results.json)

![English Quick Menu open on the Android 13 emulator](verification/v1.1.0/02-quick-menu.png)

[APK audit](verification/v1.1.0/audit.json) · [Signature report](verification/v1.1.0/apksigner.txt)

## Platform limits

Sony firmware behavior, native sidebar handoff, physical DualSense input, and the Portal’s own cold-start behavior require a physical test. No Sony firmware or installed physical device was changed.

The [SHA-256 manifest](SHA256SUMS.txt) identifies the asset released with this report.
