# Device testing protocol

This protocol is for any team that deploys SMART to participants: Princeton, or an institution running its own fork (see [institution-branding.md](institution-branding.md)). Run it on a few test devices **before participants install a new build**, so that problems on particular devices, or problems that only show up after hours or days, are found by you and not by your participants.

It has a short **core** that every team can run, and **optional** scenario groups you pick based on your team's size and what changed in the build. Record results with the [device test report template](templates/device-test-report.md).

Expected outcomes below describe SMART 1.55.0. If your fork changes recording, upload or sign-in code, check them against your code.

## 1. Choose your level

| Level | Hands-on time | Elapsed time | Devices | Run it when |
|---|---|---|---|---|
| **Core** (required) | About 1 hour | 1 day (includes one night) | 1 or more | Before every deployment, and on every new build participants will get |
| **Focused** (recommended) | Core plus 1 to 3 hours | 2 to 3 days | 1 or more | The build changes recording, upload, sign-in, permissions, the data schema, or your `ResearchConfig` settings. Add the groups in section 5 |
| **Soak** (optional) | About 10 minutes a day | 7 days minimum, 14 recommended | 2 or more | Before a new study, a new participant population, or a new device type, when your team has capacity |

Long tests are mostly waiting. A test device left on a desk over a weekend covers the long idle scenarios (L1) for about 15 minutes of hands-on time. If your team is small, do that rather than skip long-duration testing entirely.

## 2. Before you start

- **The build.** Use the exact build participants will get (same commit, same `ResearchConfig`, same signing). Note the commit, `versionName` and `DATA_SCHEMA_VERSION`.
- **Your settings.** Note `SCREENSHOTS_ENABLED`, `ACTIVE_PRESET`, `UPLOAD_WORKER_INTERVAL_HOURS`, `UPLOAD_OVER_WIFI_ONLY` and `UPLOAD_OVER_POWER_ONLY` from `ResearchConfig.kt`. Several expected outcomes depend on them.
- **A test environment.** Test accounts and invite codes in your **test** AWS (Cognito and S3), never a real participant's account. You need read access to the test S3 bucket to check uploads.
- **Test devices.** Set each up with a separate user profile and a test Google account, with the apps your study cares about installed. Leave battery settings as your participants will have them. If your participant instructions tell people to turn off battery optimization, do the same; if not, leave the default.
- **Evidence you can read.** The app's Stats screen (screenshot counts, upload button). Two places in the test bucket (each may sit under a `test/` prefix for test builds):
  - **Event log:** UUID-named CSVs under `academia/log_events_v2/<emailHash>/<version>/` (or `log_events_v2/<emailHash>/<version>/` for accounts without image upload). On the phone these are `log_data_*.csv`. Event names are listed in [upload-auth-recovery.md](upload-auth-recovery.md#event-log-entries) and in the scenarios below.
  - **Data zips:** under `academia/tenant/<tenant>/panel/<panelId>/<version>/panelist/<emailHash>/` (or `tenant/<tenant>/<version>/<emailHash>/`). The CSV zip (`csv_zip_*.zip`) holds `manifest_*.csv` and `session_data_csv_*.csv`, whose `stop_reason` column says why each recording session ended.
- **Adb.** For the scenarios marked *adb*, a computer with `adb` and USB debugging on.
- **Privacy.** Test devices capture whatever is on screen. Do not sign in to personal accounts on them, and do not put screenshots of captured content in reports.

## 3. Devices

Use what you have, but if you can, cover:

1. The newest Android version you expect participants to have (a Pixel is the closest to stock Android).
2. A Samsung phone. One UI has its own battery management.
3. A phone from a maker known for closing background apps (Xiaomi, OnePlus, Oppo, Vivo, Huawei, Honor), if your participants are likely to use one.
4. The oldest Android version you will support (SMART's minimum is `minSdk` in `app/build.gradle.kts`, Android 9 in 1.55.0).

With one device, use the one most like your participants' phones. Record model, Android version, maker's skin version and battery setting for each device in the report.

## 4. Scenarios

Each scenario has a stable ID so reports and issues can refer to it. Record one result per scenario per device:

- **PASS**: the expected outcome happened, on evidence you read.
- **FAIL**: something else happened. Open an issue (section 6).
- **NO VERDICT**: you could not read the evidence (no bucket access, build missing, device unavailable). Never counted as a pass.
- **N/A**: does not apply to your settings (for example screen-sharing scenarios in an accessibility-only build).

Scenarios marked **Observe** have no single right answer because they depend on the device. Record what happened; that tells you what to say in participant instructions. They pass when the behavior is recorded.

**Notices you will see.** When Android closes the app, a **"Study Recording Stopped"** notification appears within about 15 minutes. When screen sharing ends without the participant pressing Stop in the app, **"Study Recording Paused"** appears. Tapping either opens the app. With screenshots on, Android then asks for screen-sharing permission again: **the app cannot restart screen capture by itself**, because Android needs fresh consent each time.

### Core (required)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| C1 | Install and sign in | Install the build. Sign in with a test account, enter the invite or panel code, grant every permission asked for, start recording | The app reaches its main screen with no crash. The recording notification is showing |
| C2 | Record while using the phone | Use two or three apps for 10 minutes. Lock and unlock the phone twice | The Stats screen count goes up. Recording continues after each unlock, or "Study Recording Paused" appears and recording resumes after you tap it and allow screen sharing. A stop with no notice is a FAIL |
| C3 | Manual upload | On the Stats screen, tap Upload and wait until it stops reading "Uploading..." | A new zip for this account is in the test bucket. The event log has no `UPLOAD_HTTP_FAIL`, `UPLOAD_CREDENTIAL_FAILURE` or `UPLOAD_AUTH_FAILURE_CONFIRMED` |
| C4 | Data matches the build | Download the CSV zip from C3 (`csv_zip_*.zip`) and open `manifest_*.csv` | App version equals `versionName`. Schema version equals `DATA_SCHEMA_VERSION`. The CSVs open and have rows for the time you recorded |
| C5 | Overnight | Leave the phone idle overnight (note whether it was charging). In the morning, unlock it and use it for 5 minutes. Do not open the app | The data recorded the evening before reached the bucket overnight, while upload conditions (Wi-Fi, power) were met. Screenshots are not taken while the phone is locked, so once that backlog is sent, later overnight runs may upload only event-log CSVs; that is expected. Event-log CSVs kept arriving overnight. Recording resumed after unlock, or a notice from the "Notices" paragraph appeared |
| C6 | Restart the phone | Restart the phone while recording. Unlock it and wait up to 15 minutes | "Study Recording Stopped" appears. Tapping it and allowing screen sharing resumes recording. The event log has `PHONE_POWER_STATE` with `POWER_OFF` and `POWER_ON`. *Confirm on first run: the notice appears without opening the app* |

### R: Recording interruptions (focused)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| R1 | Swiped away | Open recent apps and swipe SMART away | Recording continues. If this device closes it anyway, "Study Recording Stopped" appears within 15 minutes (record which one happened) |
| R2 | Closed by Android | *adb*: `adb shell am crash <applicationId>` (your `applicationId` from `brand.properties`) | "Study Recording Stopped" within 15 minutes. Event log has `RECORDING_INTERRUPTED`, and on Android 11 and later a `PROCESS_EXIT` row with the reason |
| R3 | Force stop | Settings > Apps > SMART > Force stop. Wait 30 minutes, then open the app | **Known limitation:** after a force stop nothing in the app runs, so there is no notice and no data until the app is opened. On opening, it asks to resume recording. Passes when the app resumes on opening and the gap matches the time it was stopped |
| R4 | Stopped from the system | Stop screen sharing from the status bar or the screen-sharing chip, not from the app | "Study Recording Paused" appears. The session CSV has a session with `stop_reason` `MEDIA_PROJECTION_REVOKED`. Tapping the notice and allowing screen sharing resumes recording |
| R5 | Screen off for a while | Lock the phone for 30 minutes while recording, then unlock and use it | As in C2. The session CSV may show `stop_reason` `SCREEN_OFF_MEDIA_PROJECTION_REVOKED`; that is expected if a notice was shown |
| R6 | Battery saver and Doze | *adb*: `adb shell dumpsys deviceidle force-idle`, wait 2 minutes, `adb shell dumpsys deviceidle unforce`, unlock and use the phone | As in C2 |

### U: Uploads and sign-in (focused)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| U1 | Uploads without opening the app | Use the phone normally for a day without opening SMART | Zips arrive about every `UPLOAD_WORKER_INTERVAL_HOURS` while upload conditions are met. An "Uploading study data" notification shows while each run uploads, or, if Android refuses it, the event log has `UPLOAD_FOREGROUND_UNAVAILABLE` and the upload still completes in the background. Both pass |
| U2 | Backlog | Keep the phone offline (airplane mode) for a day while using it, then reconnect | Recording continues offline. After reconnecting, every hour of the offline day reaches the bucket (check zip and CSV timestamps for gaps). Event log may show `UPLOAD_AWS_TRANSIENT_FAILURE` while offline; that is expected |
| U3 | Connection lost during upload | Note the time window you recorded (start and end, to the minute), then build a backlog offline. Tap Upload, turn on airplane mode while it uploads, and reconnect after 10 minutes | The upload is retried later. Every zip in the bucket opens. The screenshot and session CSVs cover the whole time window you noted, with no gap. Do not use the Stats count for this: it drops when data is zipped, before the upload succeeds |
| U4 | Sign out and back in | Settings > Logout > "Sign out and keep data". Sign in again with the same account. Try a wrong password once | Wrong password is rejected. The same account resumes with its invite code and panel, and an upload starts |
| U5 | Sign-in recovery | Developer-assisted. In the test Cognito pool, disable the test user. Wait for 6 upload runs (`UPLOAD_WORKER_INTERVAL_HOURS` x 6). Re-enable the user and sign in when asked | "Sign in to resume uploads" appears and recording stops. Event log has `UPLOAD_AUTH_FAILURE_CONFIRMED` or `UPLOAD_CREDENTIAL_FAILURE`, then `AUTH_RECOVERY_NOTIFICATION_SHOWN`. After signing in, the same account resumes and the kept data uploads. See [upload-auth-recovery.md](upload-auth-recovery.md) |

### N: Network (focused)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| N1 | Wi-Fi only | Only if `UPLOAD_OVER_WIFI_ONLY` is true. Turn Wi-Fi off and use mobile data for at least two upload intervals, then turn Wi-Fi back on | No uploads while on mobile data. Uploads resume on Wi-Fi |
| N2 | Charging only | Only if `UPLOAD_OVER_POWER_ONLY` is true. Use the phone unplugged for two upload intervals, then plug it in | No uploads while unplugged. Uploads resume when charging |
| N3 | Wi-Fi with no internet | Join a Wi-Fi network with no internet (a phone hotspot with mobile data off, or a sign-in portal) for two upload intervals | Uploads fail and are retried later. No data is lost and the app does not ask the participant to sign in again |

### P: Permissions and updates (focused)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| P1 | Update over the top | Install the previous build, sign in, record, leave data on the phone. Install the new build over it without uninstalling | Opens already signed in, no crash, old data still uploads. **Required when `DATA_SCHEMA_VERSION` changed** |
| P2 | Accessibility turned off | Settings > Accessibility > SMART > off. Use the phone for 10 minutes, then open SMART | **Observe.** Record what the app shows and whether data collection continued. *Expected behavior to be confirmed and written here after the first run* |
| P3 | Notifications blocked | Block SMART's notifications in Settings, then repeat R2 | **Observe.** The interruption notice cannot show. Record whether the participant would notice that recording stopped (the app's main screen when opened) |
| P4 | Battery restrictions | Set SMART's battery use to the most restricted option the device offers ("Restricted", "Deep sleeping apps", or the maker's equivalent). Run C5 again | **Observe.** Record whether recording and uploads survived the night. If they did not, your participant instructions should tell people to keep SMART unrestricted |
| P5 | Unused-app permission removal | Settings > Apps > SMART: find "Pause app activity if unused" or "Remove permissions if app is unused" | **Observe.** Record the default. Android turns this on for apps that are not opened for months; if your study is long, tell participants to turn it off |

### L: Long duration (soak)

| ID | Scenario | Steps | Expected outcome |
|---|---|---|---|
| L1 | Idle for 2 to 3 days | Start recording, then leave the phone unplugged and untouched for 48 to 72 hours (a weekend). Then unlock and use it | Uploads continued while battery and conditions allowed. Recording resumed on unlock, or a notice appeared. No crash in Crashlytics |
| L2 | Daily use for 7 to 14 days | Use the phone normally. Once a day, fill in the daily log in the report (Stats count, last upload time, battery %, anything odd) | Data in the bucket for every day the phone was used. Any gap is explained by a notice, an event-log entry (`RECORDING_INTERRUPTED`, `PROCESS_EXIT`, `PHONE_POWER_STATE`) or a session `stop_reason` (`MEDIA_PROJECTION_REVOKED`, `SCREEN_OFF_MEDIA_PROJECTION_REVOKED`) |
| L3 | Battery | Note battery % at the same time each day, with and (on a second device or for a day before) without SMART recording | **Observe.** Record drain per day. Your team decides what is acceptable for participants |
| L4 | Storage | Note free storage at the start and end, and the size of the app's data | **Observe.** Data on the phone stays small when uploads are working. Growth across days means uploads are falling behind |

### Accessibility-only builds

If `SCREENSHOTS_ENABLED` is false, the app never asks for screen-sharing permission. Mark R4 and R5 as N/A, and in other scenarios skip the "allow screen sharing" step: tapping a notice restarts data collection. Notices say "data collection" instead of "screen recording". In C4, the screenshot CSV has one row per interval with state `ScreenshotsDisabled` and no images.

## 5. Choosing focused scenarios

Run Core every time. Add groups by what the build changes:

| The build changes | Add |
|---|---|
| Screen capture, recording service, lock screen or notifications | R, P2, P3 |
| Uploads, workers, sign-in or AWS settings | U, N |
| `DATA_SCHEMA_VERSION` or the database | P1 (required), U2 |
| `ResearchConfig` (capture rate, upload interval, Wi-Fi or power rules) | The group for that setting (R or U and N), L1 |
| Target or minimum Android version, or a new device type for your study | R, P4, P5, L1 |
| Branding or text only | Core only |

A new study, or a study on a population whose phones you have not tested, is a good time for the Soak level.

## 6. Recording results and issues

Copy [templates/device-test-report.md](templates/device-test-report.md) and fill it in during the run. Keep it with your study or release records.

For each FAIL, write down the scenario ID, device, Android version, the time it happened, and the matching event-log rows and session `stop_reason` values (where to find them: section 2, "Evidence you can read"). Leave out screenshots and any captured text. If the problem is in SMART itself rather than your configuration, open an issue on [researchaccelerator-hub/princeton-smart](https://github.com/researchaccelerator-hub/princeton-smart/issues) with that information.

At Princeton, the report summary goes in the release PR (the `release/X.Y.Z` into `main` PR) as a comment, and failures are filed as Jira tickets in the AC project.
