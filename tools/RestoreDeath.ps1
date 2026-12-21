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

$expectedSerial = 'ZD222X4HPL'
if ($Serial -cne $expectedSerial) { throw 'Wrong serial' }
$selector = @('-s',$Serial)
$debug = $pkg
$restoreRunner = "$ns.QualificationRunner"
$runners = @($restoreRunner,'androidx.test.runner.AndroidJUnitRunner')
$details = @{}

function Start-Tool([string]$File, [string[]]$Tokens) {
    $p = [Diagnostics.Process]::new()
    $p.StartInfo.FileName = (Get-Command $File -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
    $p.StartInfo.UseShellExecute = $false
    $p.StartInfo.CreateNoWindow = $true
    $p.StartInfo.RedirectStandardOutput = $true
    $p.StartInfo.RedirectStandardError = $true
    foreach ($token in $Tokens) { $p.StartInfo.ArgumentList.Add($token) }
    if (!$p.Start()) { throw "Cannot start $File" }
    @{ Process=$p; Out=$p.StandardOutput.ReadToEndAsync(); Err=$p.StandardError.ReadToEndAsync() }
}
function Finish-Tool($Job, $Seconds) {
    $p = $Job.Process
    try {
        if (!$p.WaitForExit($Seconds * 1000)) {
            $p.Kill()
            throw 'Host command timed out; device outcome uncertain'
        }
        @{ Code=$p.ExitCode; Text=$Job.Out.Result.Trim(); Error=$Job.Err.Result.Trim() }
    } finally { $p.Dispose() }
}

function Read-Device([string[]]$Tokens, [int[]]$Codes = @(0)) {
    $r = Finish-Tool (Start-Tool adb.exe ($selector + $Tokens)) 15
    if ($r.Code -notin $Codes -or $r.Error) {
        $details.failedRead = @{ args=$Tokens; exit=$r.Code }
        throw "Read failed ($($r.Code)): $Tokens $($r.Error) $($r.Text)"
    }
    $r.Text
}
function Assert-Device {
    $listing = Finish-Tool (Start-Tool adb.exe @('devices')) 15
    $lines = @($listing.Text -split '\r?\n' | Where-Object { $_.Trim() })
    if ($listing.Code -ne 0 -or $listing.Error -or $lines.Count -ne 2 -or
        $lines[0] -cne 'List of devices attached' -or $lines[1] -cnotmatch '^ZD222X4HPL\s+device\z') {
        throw "Missing, ambiguous or unauthorized device (exit $($listing.Code))"
    }
    if ((Read-Device shell,getprop,ro.serialno) -cne $expectedSerial -or
        (Read-Device shell,getprop,ro.product.model) -cne 'moto g96 5G' -or
        (Read-Device shell,am,get-current-user) -cne '0') { throw 'Wrong serial, model or active user' }
}
function Get-One([string]$Text, [string]$Pattern) {
    $found = [regex]::Matches($Text, $Pattern, 'Multiline')
    if ($found.Count -ne 1) { throw "Missing or ambiguous metadata: $Pattern" }
    $found[0].Groups[1].Value.Trim()
}
function Get-AnalyzerHome {
    Split-Path (Split-Path (Get-Command apkanalyzer.bat -CommandType Application | Select-Object -First 1).Source)
}
function Get-Manifest([string]$Path) {
    $sdk = Get-AnalyzerHome
    $tokens = @("-Dcom.android.sdklib.toolsdir=$sdk",'-classpath',"$sdk\lib\apkanalyzer-classpath.jar",
        'com.android.tools.apk.analyzer.ApkAnalyzerCli','manifest','print',$Path)
    $result = Finish-Tool (Start-Tool java.exe $tokens) 60
    if ($result.Code -ne 0 -or $result.Error -or !$result.Text) { throw "APK inspection failed ($($result.Code))" }
    $result.Text
}
function Assert-Apk([string]$Xml) {
    if ($Xml -match '<!DOCTYPE') { throw 'Invalid manifest' }
    $root = ([xml]$Xml).DocumentElement
    $ns = 'http://schemas.android.com/apk/res/android'
    $details.apkId = $root.GetAttribute('package')
    if ($root.Name -cne 'manifest' -or $root.HasAttribute('sharedUserId',$ns) -or
        !$package.Equals($details.apkId,[StringComparison]::Ordinal)) { throw 'Unexpected APK identity or shared UID' }
    $nodes = $root.SelectNodes('//instrumentation')
    if (!$target -and $nodes.Count) { throw 'Unexpected instrumentation' }
    if ($target -and !$nodes.Count) { throw 'Missing instrumentation' }
    $names = @()
    foreach ($node in $nodes) {
        $actual = $node.GetAttribute('targetPackage',$ns)
        $name = $node.GetAttribute('name',$ns)
        $details.manifestTargets += $actual
        if ($actual -cne $target -or $name -cnotin $runners -or $name -cin $names) { throw 'Wrong APK runner or target' }
        $names += $name
    }
}
function Assert-Runner([string]$Runner) {
    $list = Read-Device shell,pm,list,instrumentation
    $component = "$package/$Runner"
    $pattern = '^instrumentation:' + [regex]::Escape($component) + ' \(target=([A-Za-z0-9_.]+)\)\r?$'
    $details.installedTarget = Get-One $list $pattern
    if ($details.installedTarget -cne $target) { throw 'Wrong installed instrumentation target' }
    $component
}

# Only the interrupt stage may signal a process. The PID is read from the test's
# own marker, never from the caller. run-as additionally confines the signal to Debug's UID.
function Stop-AtBoundary($Job) {
    $point = if ($scenario -ceq 'UNEXPECTED_REVISION') { 'AFTER_DECISION' } else { $scenario }
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while (!$Job.Process.HasExited -and $timer.Elapsed.TotalSeconds -lt 60) {
        $probe = Finish-Tool (Start-Tool adb.exe ($selector + @('shell','run-as',$debug,'cat',"$private/reached"))) 5
        if ($probe.Code -eq 0 -and !$probe.Error -and $probe.Text -cmatch "^$caseId $point ([1-9][0-9]*)\z") {
            $number = [int]$Matches[1]
            if ($number -le 1) { throw 'Unsafe PID' }
            $uid = Read-Device shell,run-as,$debug,id,-u
            $status = Read-Device shell,run-as,$debug,cat,"/proc/$number/status"
            $cmdline = Read-Device shell,run-as,$debug,cat,"/proc/$number/cmdline"
            if ($uid -cnotmatch '^[1-9][0-9]{4,}\z' -or
                $status -cnotmatch "(?m)^Uid:\s+$uid\s+$uid\s+$uid\s+$uid\s*$" -or
                ($cmdline.Split([char]0)[0]) -cne $debug -or
                (Read-Device shell,pidof,$debug) -cne "$number" -or $Job.Process.HasExited) {
                throw 'Unauthorized process: Debug PID, UID or command line mismatch'
            }
            Read-Device shell,run-as,$debug,kill,-9,"$number" | Out-Null
            return $number
        }
        if ($probe.Code -eq 0 -and $probe.Error) { throw 'Unexpected marker diagnostic' }
        if ($probe.Code -ne 0 -and "$($probe.Text) $($probe.Error)" -notmatch 'No such file') { throw 'Marker read failed' }
        [void]$Job.Process.WaitForExit(150)
    }
    throw 'Boundary not reached'
}

function Invoke-Stage([string]$stage) {
    $path = "$dir\$stage"
    $ok = $false
    try {
        Assert-Device
        $package = "$pkg.test"
        $target = $pkg
        $component = Assert-Runner $restoreRunner
        $tokens = @('shell','am','instrument','-w','-r','-e','class')
        if ($stage -eq 'safety') { $tokens += "$ns.RestoreSafetyDeviceTest" }
        else {
            $private = "files/phase4f-$caseId"
            $tokens += @("$ns.ProcessDeathRestoreTest",'-e','scenario',$scenario,'-e','caseId',$caseId,'-e','stage',$stage)
        }
        $tokens += $component
        ($tokens -join ' ') | Add-Content "$run\commands.txt"
        $job = Start-Tool adb.exe ($selector + $tokens)
        if ($stage -eq 'interrupt') {
            $target = Stop-AtBoundary $job
            $target | Set-Content "$path.kill"
        }
        $result = Finish-Tool $job 180
        $raw = $result.Text
        $raw | Set-Content "$path.instrumentation"
        Read-Device @('logcat','-d','-t','5000','-v','threadtime','KanaRestore:I','TestRunner:I','AndroidRuntime:E','*:S') | Set-Content "$path.logcat"
        if ($result.Code -or $result.Error -or $raw -match 'AssertionError|FAILURES!!!|INSTRUMENTATION_FAILED|STATUS_CODE: -[234]') { throw "Instrumentation failed $raw" }
        if ($stage -eq 'interrupt') {
            if ((Read-Device @('shell','pidof',$pkg) @(0,1)) -or $raw -notmatch 'INSTRUMENTATION_CODE: 0' -or $raw -notmatch 'Process crashed|Process died') { throw 'Unexpected interruption' }
        } elseif ($raw -notmatch 'OK \([1-9]\d* tests?\)' -or $raw -notmatch 'INSTRUMENTATION_CODE: -1') { throw 'Incomplete run' }
        if ($stage -eq 'safety' -and $raw -notmatch 'OK \(2 tests\)') { throw "Incomplete SQLite qualification" }
        if ($stage -ne 'safety') {
            $report = Read-Device shell,run-as,$pkg,cat,"$private/$stage.txt"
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

Assert-Device
$Serial | Set-Content "$run\device.txt"
foreach ($apk in @('debug\app-debug.apk','androidTest\debug\app-debug-androidTest.apk')) {
    $file = (Resolve-Path "$PSScriptRoot\..\app\build\outputs\apk\$apk").Path
    (Get-FileHash $file).Hash + " $file" | Add-Content "$run\apks.txt"
    if ($Install) {
        $id = if ($apk.StartsWith('androidTest\')) { "$pkg.test" } else { $pkg }
        $package = $id
        $target = if ($id -eq "$pkg.test") { $pkg }
        $held = [IO.File]::Open($file,'Open','Read','Read')
        try {
            Assert-Apk (Get-Manifest $file)
            Assert-Device
            $output = Finish-Tool (Start-Tool adb.exe ($selector + @('install','-r','-t',$file))) 180
            $output.Text | Add-Content "$run\install.txt"
            if ($output.Code -or $output.Error -or $output.Text -notmatch '(?m)^Success\r?$') { throw 'Install failed' }
        } finally { $held.Dispose() }
    }
}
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
