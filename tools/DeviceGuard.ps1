#requires -Version 7.2
# The public entry point accepts only named, scalar option/value pairs.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$base = 'com.artemis.ebookreader'
$debug = "$base.debug"
$androidRunner = 'androidx.test.runner.AndroidJUnitRunner'
$restoreRunner = "$base.QualificationRunner"
$expectedSerial = 'ZD222X4HPL'
$logRoot = Join-Path $PSScriptRoot '../docs/internal/device-guard'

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

function Write-Audit($Event) {
    $Event.utc = [DateTime]::UtcNow.ToString('o')
    $line = ConvertTo-Json -InputObject $Event -Depth 9 -Compress
    [IO.File]::AppendAllText($auditPath, $line + [Environment]::NewLine)
}
function Read-Device([string[]]$Tokens, [int[]]$Codes = @(0)) {
    $r = Finish-Tool (Start-Tool adb.exe ($selector + $Tokens)) 15
    if ($r.Code -notin $Codes -or $r.Error) {
        $record.failedRead = @{ args=$Tokens; exit=$r.Code }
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
function Get-Production {
    Assert-Device
    $packages = Read-Device shell,pm,list,packages,-u,-U,--user,0
    $uids = @{}
    foreach ($line in $packages -split '\r?\n') {
        if ($line -cnotmatch '^package:([A-Za-z0-9_.]+) uid:(\d+)\z' -or $uids.ContainsKey($Matches[1])) {
            throw 'Malformed or ambiguous package inventory'
        }
        $uids[$Matches[1]] = $Matches[2]
    }
    if ($uids['android'] -ne '1000') { throw 'Incomplete package inventory' }
    $state = [ordered]@{present=$false; uid=$null; versionName=$null; versionCode=$null
        firstInstallTime=$null; lastUpdateTime=$null; paths=@()}
    # Cross-check the uninstalled-inclusive inventory against installed packages.
    # A retained-only package or disagreement needs human investigation.
    $installed = Read-Device shell,pm,list,packages,--user,0
    $names = @($installed -split '\r?\n')
    if ('package:android' -cnotin $names -or ($names -cnotmatch '^package:[A-Za-z0-9_.]+\z').Count -or
        (("package:$base" -cin $names) -ne $uids.ContainsKey($base))) { throw 'Conflicting installed package inventory' }
    if (!$uids.ContainsKey($base)) { return $state }
    $dump = Read-Device shell,dumpsys,package,$base
    $null = Get-One $dump '^\s*Package \[(com\.artemis\.ebookreader)\] \('
    $null = Get-One $dump '^\s*User 0: .*\b(installed=true)\b'
    $state.present = $true
    $state.uid = $uids[$base]
    $state.versionCode = Get-One $dump '^\s*versionCode=(\d+)\b'
    foreach ($field in 'versionName','firstInstallTime','lastUpdateTime') {
        $state[$field] = Get-One $dump "^\s*$field=(\S[^\r\n]*)"
    }
    $paths = Read-Device shell,pm,path,--user,0,$base
    $state.paths = @($paths -split '\r?\n' | Sort-Object | ForEach-Object {
        if ($_ -cnotmatch '^package:(/.+\.apk)\z') { throw 'Invalid production APK path' }
        $Matches[1]
    })
    $state
}
function Assert-Unchanged($Before, $After) {
    if (($Before | ConvertTo-Json -Compress) -cne ($After | ConvertTo-Json -Compress)) {
        throw "PRODUCTION METADATA CHANGED. Stop and report immediately. See $auditPath"
    }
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
    $record.apkId = $root.GetAttribute('package')
    if ($root.Name -cne 'manifest' -or $root.HasAttribute('sharedUserId',$ns) -or
        !$package.Equals($record.apkId,[StringComparison]::Ordinal)) { throw 'Unexpected APK identity or shared UID' }
    $nodes = $root.SelectNodes('//instrumentation')
    if (!$target -and $nodes.Count) { throw 'Unexpected instrumentation' }
    if ($target -and !$nodes.Count) { throw 'Missing instrumentation' }
    $names = @()
    foreach ($node in $nodes) {
        $actual = $node.GetAttribute('targetPackage',$ns)
        $name = $node.GetAttribute('name',$ns)
        $record.manifestTargets += $actual
        if ($actual -cne $target -or $name -cnotin $runners -or $name -cin $names) { throw 'Wrong APK runner or target' }
        $names += $name
    }
}
function Assert-Runner([string]$Runner) {
    $list = Read-Device shell,pm,list,instrumentation
    $component = "$package/$Runner"
    $pattern = '^instrumentation:' + [regex]::Escape($component) + ' \(target=([A-Za-z0-9_.]+)\)\r?$'
    $record.installedTarget = Get-One $list $pattern
    if ($record.installedTarget -cne $target) { throw 'Wrong installed instrumentation target' }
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
            $signal = @{operation='InterruptDebug'; serial=$expectedSerial; pid=$number; marker=$probe.Text
                before=Get-Production; after=$null; exit=$null; status='pending'}
            $record.signal = $signal
            Assert-Unchanged $record.before $signal.before
            $uid = Read-Device shell,run-as,$debug,id,-u
            $status = Read-Device shell,run-as,$debug,cat,"/proc/$number/status"
            $cmdline = Read-Device shell,run-as,$debug,cat,"/proc/$number/cmdline"
            if ($uid -cnotmatch '^[1-9][0-9]{4,}\z' -or $uid -eq $signal.before.uid -or
                $status -cnotmatch "(?m)^Uid:\s+$uid\s+$uid\s+$uid\s+$uid\s*$" -or
                ($cmdline.Split([char]0)[0]) -cne $debug -or
                (Read-Device shell,pidof,$debug) -cne "$number" -or $Job.Process.HasExited) {
                throw 'Unauthorized process: Debug PID, UID or command line mismatch'
            }
            Write-Audit $signal
            try {
                $kill = Finish-Tool (Start-Tool adb.exe ($selector + @('shell','run-as',$debug,'kill','-9',"$number"))) 10
                $signal.exit = $kill.Code
                if ($kill.Code -ne 0 -or $kill.Error -or $kill.Text) { throw 'Debug signal failed' }
            } finally {
                $signal.after = Get-Production
                Assert-Unchanged $signal.before $signal.after
            }
            $signal.status = 'completed'
            Write-Audit $signal
            return
        }
        if ($probe.Code -eq 0 -and $probe.Error) { throw 'Unexpected marker diagnostic' }
        if ($probe.Code -ne 0 -and "$($probe.Text) $($probe.Error)" -notmatch 'No such file') { throw 'Marker read failed' }
        [void]$Job.Process.WaitForExit(150)
    }
    throw 'Boundary not reached'
}

function Invoke-Guard {
    $record = [ordered]@{operation=$null; serial=$null; request=@($args); status='rejected'; exit=$null
        apkId=$null; sha256=$null; manifestTargets=@(); target=$null; before=$null; after=$null; reason=$null}
    [void][IO.Directory]::CreateDirectory($logRoot)
    $auditPath = Join-Path $logRoot ("{0:yyyyMMdd-HHmmss}-{1}.jsonl" -f [datetime]::UtcNow,[guid]::NewGuid())
    $lock = $null
    $held = $null
    try {
        $opts = @{}
        for ($i=0; $i -lt $args.Count; $i+=2) {
            $key = [string]$args[$i]
            if ($key -cnotmatch '^-[A-Za-z]+\z' -or $opts.ContainsKey($key) -or $i+1 -ge $args.Count -or
                $args[$i+1] -isnot [string] -or $args[$i+1] -match '^[\-]|[\x00-\x1f;&|<>]') { throw 'Invalid argument pair' }
            $opts[$key] = $args[$i+1]
        }
        $record.operation = $op = $opts['-Operation']
        $record.serial = $serial = $opts['-Serial']
        if (![string]::Equals($serial,$expectedSerial,[StringComparison]::Ordinal)) { throw 'Explicit authorized serial required' }
        $selector = @('-s',$serial)
        $allowed = @('-Serial','-Operation')
        switch -CaseSensitive ($op) {
            'Status' {}
            'Install' { $allowed += '-Package','-Apk','-Profile' }
            'Instrument' { $allowed += '-Package','-Class','-Profile' }
            'RestoreStage' { $allowed += '-Stage','-Scenario','-CaseId' }
            default { throw 'Unsupported operation' }
        }
        foreach ($key in $opts.Keys) { if ($key -notin $allowed) { throw "Forbidden option $key" } }
        $lock = [IO.File]::Open((Join-Path $logRoot 'pending'), 'OpenOrCreate','ReadWrite','None')
        if ($lock.Length) { throw 'Safety hold: previous mutation unresolved. Human review required.' }
        if ($op -eq 'Status') {
            $record.before = Get-Production
            $record.status = 'verified'
            return $record.before
        }
        $package = $opts['-Package']
        $profile = $opts['-Profile'] ?? 'Debug'
        $target = $null
        $runners = @($androidRunner)
        switch -CaseSensitive ($profile) {
            'Debug' {
                $ids = @($debug,"$debug.test","$base.pdf.test")
                if ($package -ceq "$debug.test") { $target=$debug; $runners += $restoreRunner }
                if ($package -ceq "$base.pdf.test") { $target=$package }
            }
            'Q4i' {
                $ids = @("$base.q4i","$base.q4i.test")
                if ($package -ceq "$base.q4i.test") { $target="$base.q4i"; $runners=@("$base.QRunner") }
            }
            'Performance' { $ids = @("$base.performance") }
            default { throw 'Unknown profile' }
        }
        $stage = $opts['-Stage']
        if ($op -eq 'RestoreStage') {
            $package = "$debug.test"
            $target = $debug
            $scenario = $opts['-Scenario']
            $caseId = $opts['-CaseId']
            if ($stage -cnotin @('safety','prepare','interrupt','diverge','recover','verify')) { throw 'Unknown restore stage' }
            if ($stage -cne 'safety') {
                if ($caseId -cnotmatch '^[a-f0-9]{32}\z' -or $scenario -cnotmatch '^(BEFORE_DECISION|AFTER_DECISION|FIRST_RENAME|FINAL_RENAME|DIRECTORY_SYNC|SQLITE_COMMIT|DURABILITY_BARRIER|APPLIED_MARKER|BETWEEN_PREFERENCES|DECISION_DELETED|RECLAIMING|UNEXPECTED_REVISION)\z') {
                    throw 'Invalid restore case'
                }
                $private = "files/phase4f-$caseId"
            } elseif ($caseId -or $scenario) { throw 'Unexpected safety options' }
        }
        if ($package -cnotmatch '^[a-z0-9.]+\z' -or $package -cnotin $ids) { throw 'Package not authorized' }
        $record.target = $target
        if ($op -eq 'Install') {
            if (!$opts['-Apk']) { throw 'Explicit APK path required' }
            $file = Get-Item -LiteralPath $opts['-Apk']
            if ($file -isnot [IO.FileInfo] -or $file.Extension -ine '.apk' -or $file.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) { throw 'Expected a regular APK' }
            # Keep a Windows read-sharing-only handle through inspection and installation.
            $held = [IO.File]::Open($file.FullName,'Open','Read','Read')
            $record.sha256 = (Get-FileHash -InputStream $held -Algorithm SHA256).Hash
            Assert-Apk (Get-Manifest $file.FullName)
            $tokens = @('install','-r','-t',$file.FullName)
        } else {
            if (!$target) { throw 'Instrumentation package required' }
            Assert-Device
            $tokens = @('shell','am','instrument','-w','-r','-e','class')
            if ($op -eq 'Instrument') {
                $class = $opts['-Class']
                if ($class -cnotmatch '^com\.artemis\.ebookreader\.(?:[a-zA-Z0-9_]+\.)*[A-Za-z0-9_]+Test\z' -or
                    $class -ceq "$base.ProcessDeathRestoreTest") { throw 'Invalid test class' }
                $tokens += $class
                $tokens += Assert-Runner $runners[0]
            } else {
                if ($stage -ceq 'safety') { $tokens += "$base.RestoreSafetyDeviceTest" }
                else { $tokens += @("$base.ProcessDeathRestoreTest",'-e','scenario',$scenario,'-e','caseId',$caseId,'-e','stage',$stage) }
                $tokens += Assert-Runner $restoreRunner
            }
        }
        $record.command = $selector + $tokens
        $record.before = Get-Production
        $record.status = 'pending'
        Write-Audit $record
        $lock.Write([Text.Encoding]::UTF8.GetBytes($auditPath))
        $lock.Flush($true)
        try {
            $job = Start-Tool adb.exe $record.command
            if ($stage -ceq 'interrupt') {
                try { Stop-AtBoundary $job }
                catch {
                    if (!$job.Process.HasExited) { $job.Process.Kill() }
                    $job.Process.Dispose()
                    throw
                }
            }
            $result = Finish-Tool $job 180
            $record.exit = $result.Code
        } finally {
            $record.after = Get-Production
            Assert-Unchanged $record.before $record.after
        }
        $raw = $result.Text
        if ($result.Code -ne 0 -or $result.Error) { throw "ADB failed ($($result.Code)): $($result.Error) $raw" }
        if ($op -eq 'Install') {
            if ($raw -cnotmatch '(?m)^Success\r?$' -or $raw -match 'Failure|Error') { throw "Install failed: $raw" }
        } elseif ($stage -ceq 'interrupt') {
            $alive = Read-Device @('shell','pidof',$debug) @(0,1)
            if ($alive -or $raw -notmatch 'INSTRUMENTATION_CODE: 0' -or $raw -notmatch 'Process crashed|Process died' -or $raw -match 'AssertionError|FAILURES!!!|INSTRUMENTATION_FAILED') { throw "Unexpected interruption: $raw" }
        } elseif ($raw -notmatch 'OK \([1-9]\d* tests?\)' -or $raw -notmatch 'INSTRUMENTATION_CODE: -1' -or $raw -match 'FAILURES!!!|INSTRUMENTATION_FAILED|STATUS_CODE: -[234]') {
            throw "Instrumentation failed: $raw"
        }
        if ($stage -eq 'safety' -and $raw -notmatch 'OK \(2 tests\)') { throw 'Incomplete SQLite qualification' }
        $record.status = 'completed'
        if ($stage) {
            $report = if ($stage -ne 'safety') { Read-Device shell,run-as,$debug,cat,"$private/$stage.txt" }
            $logs = Read-Device @('logcat','-d','-t','5000','-v','threadtime','KanaRestore:I','TestRunner:I','AndroidRuntime:E','*:S')
            return @{ Raw=$raw; Report=$report; Signal=$record['signal']; Logcat=$logs; Audit=$auditPath }
        }
        return $raw
    } catch {
        $record.reason = $_.Exception.Message
        if ($record.status -ne 'rejected') { $record.status = 'failed' }
        throw
    } finally {
        try {
            Write-Audit $record
            if ($record.status -eq 'completed') { $lock.SetLength(0); $lock.Flush($true) }
        } finally {
            if ($held) { $held.Dispose() }
            if ($lock) { $lock.Dispose() }
        }
    }
}
Invoke-Guard @args
