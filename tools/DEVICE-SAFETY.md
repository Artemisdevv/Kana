# Guarded Android qualification

Run from the project root with PowerShell 7.2+ on Windows. Use trusted tools on PATH (`adb.exe`, `java.exe`, Android SDK `apkanalyzer.bat`). The guard invokes the analyzer's Java entry point directly and passes native arguments through ProcessStartInfo.ArgumentList. Use trusted builds only. Package names and hashes identify an artifact but do not attest its code.

## Host validation

```powershell
pwsh -NoProfile -File .\tools\Test-DeviceGuard.ps1
```

The test harness imports policy functions without the process adapter or public entry point. Its simulated device, SDK responses, APK fixture and logs are isolated under ignored `docs/internal/guard-tests/`. It requires no connected phone.

## Future authorized runs

These are examples for a future authorized session. Install and Instrument modify the device. Connect only the Moto G96 5G with user 0 active. An absent production package is acceptable. Use one operation per invocation and stop on any error. In a calling PowerShell script use terminating errors and invoke the guard directly. When spawning pwsh check its exit code immediately.

```powershell
$ErrorActionPreference = 'Stop'
$g = '.\tools\DeviceGuard.ps1'
$s = 'ZD222X4HPL'
& $g -Serial $s -Operation Status
& $g -Serial $s -Operation Install -Package com.artemis.ebookreader.debug -Apk .\app\build\outputs\apk\debug\app-debug.apk
& $g -Serial $s -Operation Install -Package com.artemis.ebookreader.debug.test -Apk .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
& $g -Serial $s -Operation Instrument -Package com.artemis.ebookreader.debug.test -Class com.artemis.ebookreader.MobiWorkflowTest
```

- Status reads production metadata. The guard requires one online device, the pinned serial (including the device property), model and active user.
- Install requires an explicit expected ID and a regular APK. A read-sharing handle stays open from hashing through install. The guard parses the manifest, checks every runner and target, rejects shared UIDs and supplies only `install -r -t`. Replacement preserves package data by Android install semantics. Tests and installed code can still change their own data.
- Instrument accepts a single fully qualified Kana test class ending in Test. The installed component and target must match exactly. No arbitrary extras, method selectors or shell commands.
- RestoreStage is reserved for RestoreDeath.ps1. The existing prepare, interrupt, optional diverge, recover, verify and SQLite safety stages use the Debug QualificationRunner. Only interrupt can signal a process. It checks the case marker, boundary, Debug UID, process UID, exact command line and unique live PID before signaling as Debug via run-as. There is no caller-supplied PID. The check and signal are separate OS operations. UID confinement limits the PID reuse risk. Do not use historical copies of this script.
- All other operations and options are denied, including package removal, clearing, downgrade, launch, force-stop, unrestricted shell, direct process termination and arbitrary install flags. Destructive maintenance is exclusively a separate human operation.

| Profile | Allowed exact package | Instrumentation target |
| --- | --- | --- |
| Debug (default) | com.artemis.ebookreader.debug | No runner |
| Debug | com.artemis.ebookreader.debug.test | com.artemis.ebookreader.debug |
| Debug | com.artemis.ebookreader.pdf.test | com.artemis.ebookreader.pdf.test |
| Explicit -Profile Q4i | com.artemis.ebookreader.q4i | No runner |
| Explicit -Profile Q4i | com.artemis.ebookreader.q4i.test | com.artemis.ebookreader.q4i |
| Explicit -Profile Performance | com.artemis.ebookreader.performance | No runner |

## Evidence and stop conditions

Ignored `docs/internal/device-guard/` contains per-request UTC JSONL events and an exclusive pending file. Exit is null when no mutation ran or an exit code was unavailable. Before mutation, the guard validates production inventories and records presence, UID, version, installation/update times and APK paths where present. It repeats the check even after command failure. The interrupt signal has its own nested audit. Missing or ambiguous information fails closed.

Stop and report any rejection, unexplained change, interrupted command or failed verification immediately. Preserve the full log and pending file. A nonempty pending file names the unresolved audit and blocks further guarded runs in this checkout. A human must investigate independently, verify the phone and preserve evidence before manually archiving the pending file to release the hold. There is no automated override. Do not reinstall a missing app. Unchanged metadata cannot establish that private files, preferences, grants or databases are intact.

## Enforcement boundary

This is a cooperative host guard. It does not intercept raw ADB, an IDE, Gradle, another checkout, a different agent or code running inside a trusted test. The local Codex CLI can evaluate forbidden prefix rules with execpolicy check. A rule for an executable spelling does not demonstrate interception of indirect process creation, the ADB server protocol or other agents. Repository instructions are guidance. No global restrictions were installed.

For strong isolation, keep the physical USB device, ADB authorization keys and server exclusively on a dedicated operator-controlled machine or isolated account. Deny agents USB and network access to that server. Permit only a reviewed, non-agent-writable broker running the guard with approved artifacts, fixed tools and protected logs. Prefer an emulator or dedicated test phone with no personal data. Additional command-deny rules are defense in depth.
