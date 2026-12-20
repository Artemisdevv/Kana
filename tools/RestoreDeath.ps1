#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[\w.:-]+$')][string]$Serial,
    [switch]$Smoke,
    [switch]$Install,
    [switch]$SafetyOnly,
    [string]$EvidenceRoot
)
$ErrorActionPreference = 'Stop'
if (!$EvidenceRoot) { $EvidenceRoot = Join-Path (Split-Path $PSScriptRoot) 'docs\internal\phase4f' }
$guard = Join-Path $PSScriptRoot DeviceGuard.ps1
$pkg = 'com.artemis.ebookreader.debug'
$ns = 'com.artemis.ebookreader'

$matrix = @(
    'BEFORE_DECISION',
    'AFTER_DECISION',
    'FIRST_RENAME',
    'FINAL_RENAME',
    'DIRECTORY_SYNC',
    'SQLITE_COMMIT',
    'DURABILITY_BARRIER',
    'APPLIED_MARKER',
    'BETWEEN_PREFERENCES',
    'DECISION_DELETED',
    'RECLAIMING',
    'UNEXPECTED_REVISION'
)
if ($Smoke -and $SafetyOnly) { throw 'Choose one scope' }
if ($SafetyOnly) { $matrix = @() }
if ($Smoke) { $matrix = $matrix[0..1] }
$run = Join-Path $EvidenceRoot ((Get-Date -Format yyyyMMdd-HHmmss) + '-' + [guid]::NewGuid().ToString('N'))
$dir = (New-Item -ItemType Directory -Path $run).FullName
$run = $dir
Write-Host "Evidence $run"
$matrix | Set-Content "$run\inventory.txt"
if (!$Smoke) {
    Add-Content "$run\inventory.txt" "$ns.RestoreSafetyDeviceTest#onDiskWriterModesAndActiveReaders"
    Add-Content "$run\inventory.txt" "$ns.RestoreSafetyDeviceTest#pinnedWalReaderPreventsCompleteCheckpoint"
}
$repro = "pwsh -NoProfile -File .\tools\RestoreDeath.ps1 -Serial $Serial"
if ($Install) { $repro += ' -Install' }
if ($Smoke) { $repro += ' -Smoke' }
if ($SafetyOnly) { $repro += ' -SafetyOnly' }
$repro | Set-Content "$run\invocation.txt"
Copy-Item -LiteralPath $PSCommandPath -Destination $run

function Invoke-Stage([string]$stage) {
    $path = "$dir\$stage"
    $options = @('-Serial',$Serial,'-Operation','RestoreStage','-Stage',$stage)
    if ($stage -ne 'safety') { $options += @('-Scenario',$scenario,'-CaseId',$caseId) }
    $ok = $false
    try {
        $result = & $guard @options
        $result.Audit | Add-Content "$run\commands.txt"
        $result.Raw | Set-Content "$path.instrumentation"
        $result.Logcat | Set-Content "$path.logcat"
        if ($stage -eq 'interrupt') {
            $result.Signal | ConvertTo-Json -Depth 6 | Set-Content "$path.kill"
            $target = $result.Signal.pid
        }
        if ($stage -eq 'safety' -and $result.Raw -notmatch 'OK \(2 tests\)') { throw "Incomplete SQLite qualification" }
        if ($stage -ne 'safety') {
            $report = $result.Report
            $report | Set-Content "$path.txt"
            if ($report -notmatch "^case=$caseId scenario=$scenario stage=$stage pid=(\d+)") { throw "Wrong stage" }
            $stagePid = [int]$Matches[1]
            if (!$seen.Add($stagePid)) { throw "Reused PID $stagePid" }
            if ($stage -eq 'interrupt') {
                if ($stagePid -ne $target -or !$report.Contains("reached=$point ")) { throw "Wrong kill" }
            } elseif (!$report.EndsWith('PASS')) { throw "Missing PASS" }
            Write-Host "$scenario $stage PID $stagePid"
        }
        $ok = $true
    } catch {
        $_.Exception.Message | Set-Content "$path.failure"
        throw
    } finally {
        $err = if ($ok) { '' } else { '<failure message="See instrumentation and logs"/>' }
        "<testsuite tests='1' failures='$([int](!$ok))'><testcase classname='$scenario' name='$stage'>$err</testcase></testsuite>" | Set-Content "$path.xml"
    }
}

& $guard -Serial $Serial -Operation Status | ConvertTo-Json | Set-Content "$run\device.txt"
foreach ($apk in @('debug\app-debug.apk','androidTest\debug\app-debug-androidTest.apk')) {
    $file = (Resolve-Path "$PSScriptRoot\..\app\build\outputs\apk\$apk").Path
    (Get-FileHash $file).Hash + " $file" | Add-Content "$run\apks.txt"
    if ($Install) {
        $id = if ($apk.StartsWith('androidTest\')) { "$pkg.test" } else { $pkg }
        & $guard -Serial $Serial -Operation Install -Package $id -Apk $file | Add-Content "$run\install.txt"
    }
}
# DeviceGuard verifies the exact installed component and target before each stage.
if (!$Smoke) {
    $scenario = 'SQLite'
    $dir = (New-Item -ItemType Directory "$run\$scenario").FullName
    Invoke-Stage safety
}
foreach ($scenario in $matrix) {
    $point = if ($scenario -eq 'UNEXPECTED_REVISION') { 'AFTER_DECISION' } else { $scenario }
    $caseId = [guid]::NewGuid().ToString('N')

    $dir = (New-Item -ItemType Directory "$run\$scenario").FullName
    $seen = New-Object 'System.Collections.Generic.HashSet[int]'
    Invoke-Stage prepare
    Invoke-Stage interrupt
    if ($scenario -eq 'UNEXPECTED_REVISION') { Invoke-Stage diverge }
    Invoke-Stage recover
    Invoke-Stage verify
}
'PASS' | Set-Content "$run\result.txt"
