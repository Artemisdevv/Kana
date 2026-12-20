# Device qualification

- Production `com.artemis.ebookreader` is permanently protected. Never modify, install, remove, clear, launch, stop or signal it. Absence is valid. Never attempt automatic recovery.
- Use only `tools/DeviceGuard.ps1` or its guarded caller `tools/RestoreDeath.ps1` for device mutations. Require the explicit authorized serial. No raw ADB mutations, connected Gradle tests, IDE deployment, alternate clients, historical scripts or bypasses.
- Never automate package removal, data clearing or downgrade, even for Debug. Destructive maintenance is human-only.
- Stop immediately on a rejection, unexpected result, safety hold or production discrepancy. Report the command, evidence path and impact. Preserve logs and the hold. Never continue or silently retry.
- Use host mocks first. Physical qualification requires explicit authorization. See `tools/DEVICE-SAFETY.md`.
