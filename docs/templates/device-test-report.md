# Device test report

Copy this file for each run of the [device testing protocol](../device-testing-protocol.md). Do not paste screenshots or captured text into it.

## Run

| | |
|---|---|
| Study or release | |
| Level | Core / Focused (groups: ) / Soak |
| Build | commit ``, versionName ``, DATA_SCHEMA_VERSION `` |
| Settings | SCREENSHOTS_ENABLED ``, ACTIVE_PRESET ``, UPLOAD_WORKER_INTERVAL_HOURS ``, UPLOAD_OVER_WIFI_ONLY ``, UPLOAD_OVER_POWER_ONLY `` |
| Test environment | AWS account or bucket name (test only) |
| Testers | |
| Dates | start: end: |

## Devices

| Device | Model | Android version | Maker skin and version | Battery setting for SMART | Test account |
|---|---|---|---|---|---|
| D1 | | | | | |
| D2 | | | | | |

## Results

One row per scenario run. Result is PASS, FAIL, NO VERDICT or N/A. For Observe scenarios, write what happened in Evidence.

| Scenario | Device | Result | Evidence (what you checked, event log rows, bucket times) | Issue |
|---|---|---|---|---|
| C1 | D1 | | | |
| C2 | D1 | | | |
| C3 | D1 | | | |
| C4 | D1 | | | |
| C5 | D1 | | | |
| C6 | D1 | | | |

## Daily log (Soak level)

| Date | Device | Stats count | Last upload in bucket | Battery % | Free storage | Notes (notices seen, restarts, anything odd) |
|---|---|---|---|---|---|---|
| | D1 | | | | | |

## Issues

| Issue | Scenario | Device | When | What happened | Event log rows |
|---|---|---|---|---|---|
| | | | | | |

## Summary

Paste this block where your team keeps release or deployment records (at Princeton, the release PR).

```
Device test: PASS | FAIL | NO VERDICT
Level: Core | Focused (groups) | Soak (N days)
Build: commit <sha>, versionName X.Y.Z, schema N
Devices: <model, Android version>; <model, Android version>
Scenarios: C1 pass, C2 pass, ... (note any not run and why)
Observed: <one line per Observe finding worth telling participants>
Issues: <issue links>
Tester: <name>   Dates: <start> to <end>
```

The run is **PASS** only when every required scenario for the level was run and passed on every device: all of Core, plus every Focused group the build's changes call for (protocol section 5), and P1 when `DATA_SCHEMA_VERSION` changed. Observe scenarios count when recorded, and N/A counts only where the protocol allows it. It is **FAIL** when any scenario failed, and **NO VERDICT** when any required scenario was not run or its evidence could not be read. An incomplete run is never a PASS.
