#requires -Version 7.2
# Host only. Import definitions, excluding the native process adapter and entry point.
Set-StrictMode -Version Latest
$ErrorActionPreference='Stop'
$errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile("$PSScriptRoot/DeviceGuard.ps1",[ref]$null,[ref]$errors)
if ($errors) { throw $errors[0] }
foreach ($statement in $ast.EndBlock.Statements) {
    if ($statement -is [Management.Automation.Language.FunctionDefinitionAst] -and
        $statement.Name -notin 'Start-Tool','Finish-Tool','Get-AnalyzerHome') {
        . ([scriptblock]::Create($statement.Extent.Text))
    } elseif ($statement -is [Management.Automation.Language.AssignmentStatementAst] -and $statement.Left.Extent.Text -ne '$logRoot') {
        . ([scriptblock]::Create($statement.Extent.Text))
    }
}
function Get-AnalyzerHome { 'mock-sdk' }
function Start-Tool($File,[string[]]$Tokens) {
    if ($File -eq 'java.exe') { return @{Code=[int]($mode -eq 'inspection');Text=$fixture;Error=''} }
    if ($File -ne 'adb.exe') { throw 'Unexpected tool' }
    $line=$Tokens -join ' '
    $mock.calls.Add($line)
    $out=@{Code=0;Text='';Error=''}
    if ($line -eq 'devices') {
        $out.Text="List of devices attached`nZD222X4HPL device"
        if ($mode -eq 'missing') { $out.Text='List of devices attached' }
        if ($mode -eq 'ambiguous') { $out.Text+="`nother device" }
        return $out
    }
    if (!$line.StartsWith('-s ZD222X4HPL ')) { throw 'Unscoped ADB' }
    $cmd=$Tokens[2..($Tokens.Length-1)] -join ' '
    switch -Regex ($cmd) {
        '^shell getprop ro.serialno$' { $out.Text=if ($mode -eq 'serial') {'wrong'} else {'ZD222X4HPL'} }
        '^shell getprop ro.product.model$' { $out.Text='moto g96 5G' }
        '^shell am get-current-user$' { $out.Text='0' }
        '^shell pm list packages -u -U --user 0$' {
            $out.Text='package:android uid:1000'
            if ($mode -ne 'absent') { $out.Text+="`npackage:$base uid:10422" }
            if ($mode -eq 'blank') { $out.Text='' }
        }
        '^shell pm list packages --user 0$' {
            $out.Text="package:android`npackage:$debug"
            if ($mode -notin 'absent','conflict') { $out.Text+="`npackage:$base" }
        }
        '^shell dumpsys package ' {
            $version=if ($mode -eq 'changed' -and $mock.writes.Count) {11} else {10}
            $out.Text="Package [$base] (abcd):`nversionCode=$version minSdk=24`nversionName=1.3.1`nlastUpdateTime=2026-12-01 21:00:00`nUser 0: installed=true`nfirstInstallTime=2026-12-01 20:00:00"
            if ($mode -eq 'incomplete') { $out.Text='Error' }
        }
        '^shell pm path ' { $out.Text='package:/data/app/base.apk' }
        '^shell pm list instrumentation$' {
            $dest=if ($mode -eq 'runner') {$base} else {$debug}
            $out.Text="instrumentation:$debug.test/$androidRunner (target=$dest)`ninstrumentation:$debug.test/$restoreRunner (target=$dest)"
        }
        '^install ' {
            $mock.writes.Add($line)
            $out.Text='Success'
            if ($mode -eq 'adb') { $out.Code=1 }
        }
        '^shell am instrument ' {
            $mock.writes.Add($line)
            $out.Text="OK (2 tests)`nINSTRUMENTATION_CODE: -1"
            $out.Process=[IO.MemoryStream]::new()
            $out.Process | Add-Member NoteProperty HasExited $false
            $out.Process | Add-Member ScriptMethod Kill {}
            if ($cmd -match 'stage interrupt') { $out.Text="Process crashed`nINSTRUMENTATION_CODE: 0" }
        }
        ' cat files/.+/reached$' { $out.Text="$caseId FIRST_RENAME 4567" }
        ' id -u$' { $out.Text=if ($mode -eq 'wrong-uid') {'10422'} else {'11123'} }
        ' cat /proc/4567/status$' { $out.Text='Uid: 11123 11123 11123 11123' }
        ' cat /proc/4567/cmdline$' { $out.Text=if ($mode -eq 'foreign') {$base} else {$debug} }
        '^shell pidof ' { if ($mock.writes.Count -lt 2) { $out.Text=if ($mode -eq 'wrong-pid') {'9876'} else {'4567'} } else { $out.Code=1 } }
        ' kill -9 ' { $mock.writes.Add($line) }
        ' cat files/.+/interrupt.txt$' { $out.Text='mock evidence' }
        '^logcat ' { $out.Text='mock log' }
        default { throw "Unknown mock command $cmd" }
    }
    $out
}
function Finish-Tool($Job,$Seconds) { $Job }
function New-Fixture($Id,$Dest='') {
    $node=if ($Dest) { "<instrumentation android:name='$androidRunner' android:targetPackage='$Dest'/>" }
    "<manifest xmlns:android='http://schemas.android.com/apk/res/android' package='$Id'>$node</manifest>"
}
$root=Join-Path $PSScriptRoot "../docs/internal/guard-tests/$([guid]::NewGuid())"
[void][IO.Directory]::CreateDirectory($root)
$apk=Join-Path $root 'app-debug.apk'
[IO.File]::WriteAllText($apk,'host mock')
$apk=(Get-Item $apk).FullName
$passed=0
function Test-Case($Name,$Options,$Reason='', $Mode='', $Fixture=(New-Fixture $debug),$Writes=0) {
    $logRoot=Join-Path $root $Name
    $mock=@{writes=[Collections.Generic.List[string]]::new();calls=[Collections.Generic.List[string]]::new()}
    $failure=''
    try { $null=Invoke-Guard @Options } catch { $failure=$_.Exception.Message }
    if (($Reason -and $failure -notmatch $Reason) -or (!$Reason -and $failure) -or $mock.writes.Count -ne $Writes) {
        throw "$Name expected '$Reason' and $Writes mutations, got $($mock.writes.Count): $failure"
    }
    $entry=Get-Content (Get-ChildItem $logRoot -Filter '*.jsonl').FullName -Tail 1 | ConvertFrom-Json
    if (!$entry.utc -or ($Reason -and !$entry.reason) -or (!$Reason -and $entry.status -ne 'completed')) { throw "$Name audit" }
    if ($Writes -and (!$entry.before -or !$entry.after)) { throw "$Name missing snapshots" }
    if ($Name -eq 'valid-install' -and ($mock.writes[0] -cne "-s ZD222X4HPL install -r -t $apk" -or
        $entry.sha256 -ne (Get-FileHash $apk).Hash -or $entry.apkId -cne $debug -or $entry.before.uid -ne '10422')) { throw 'Install vector or audit' }
    if ($Name -eq 'valid-test' -and $mock.writes[0] -cne "-s ZD222X4HPL shell am instrument -w -r -e class $base.MobiWorkflowTest $debug.test/$androidRunner") { throw 'Test vector' }
    if ($Name -eq 'absent' -and ($entry.before.present -or $entry.after.present)) { throw 'Absence' }
    if ($Name -eq 'changed') {
        try { $null=Invoke-Guard @Options; throw 'Missing hold' } catch { if ($_.Exception.Message -notmatch 'Safety hold') { throw } }
        if ($mock.writes.Count -ne 1) { throw 'Continued after discrepancy' }
    }
    if ($Name -eq 'authorized' -and $mock.writes[1] -cne "-s ZD222X4HPL shell run-as $debug kill -9 4567") { throw 'Signal scope' }
    $script:passed++
    Write-Host "PASS $Name"
}
$common=@('-Serial','ZD222X4HPL','-Operation')
$install=$common+@('Install','-Apk',$apk,'-Package')
$good=$install+$debug
$instrument=$common+@('Instrument','-Package',"$debug.test",'-Class')
$run=$instrument+"$base.MobiWorkflowTest"
$interrupt=$common+@('RestoreStage','-Stage','interrupt','-Scenario','FIRST_RENAME','-CaseId',('a'*32))
foreach ($op in 'Uninstall','Clear','Shell','ForceStop','Launch','Kill') { Test-Case $op ($common+$op) 'Unsupported operation' }
foreach ($id in $base,"$debug.evil","evil.$debug","$base.q4i","$base.performance","$base.Debug") {
    Test-Case "id-$id" ($install+$id) 'Package not authorized'
}
Test-Case renamed $good 'Unexpected APK' '' (New-Fixture $base)
Test-Case unexpected $good 'Unexpected APK' '' (New-Fixture 'example.app')
Test-Case target ($install+"$debug.test") 'Wrong APK' '' (New-Fixture "$debug.test" $base)
Test-Case runner $run 'Wrong installed' runner
Test-Case wrong-serial @('-Serial','BAD','-Operation','Status') 'serial required'
Test-Case no-serial @('-Operation','Status') 'serial required'
Test-Case missing $good 'Missing, ambiguous' missing
Test-Case ambiguous $good 'Missing, ambiguous' ambiguous
Test-Case serial $good 'Wrong serial' serial
Test-Case flag ($good+'-d') 'Invalid argument'
Test-Case extra ($good+@('-Flags','downgrade')) 'Forbidden option'
Test-Case duplicate ($good+@('-Package',$base)) 'Invalid argument'
Test-Case injection ($instrument+'x;id') 'Invalid argument'
Test-Case substitution ($instrument+'$(id)') 'Invalid test class'
Test-Case nested ($instrument+'x -e class OtherTest') 'Invalid test class'
Test-Case inspection $good 'inspection failed' inspection
Test-Case blank $good 'package inventory' blank
Test-Case incomplete $good 'metadata' incomplete
Test-Case changed $good 'METADATA CHANGED' changed -Writes 1
Test-Case adb $good 'ADB failed' adb -Writes 1
Test-Case foreign $interrupt 'Unauthorized process' foreign -Writes 1
Test-Case wrong-uid $interrupt 'Unauthorized process' wrong-uid -Writes 1
Test-Case wrong-pid $interrupt 'Unauthorized process' wrong-pid -Writes 1
Test-Case conflict $good 'Conflicting installed' conflict
Test-Case no-apk ($common+@('Install','-Package',$debug)) 'Explicit APK'
Test-Case pdf-apk ($install+"$base.pdf.test") -Fixture (New-Fixture "$base.pdf.test" "$base.pdf.test") -Writes 1
Test-Case extra-target ($install+"$debug.test") 'Wrong APK' -Fixture ((New-Fixture "$debug.test" $debug).Replace('</manifest>',"<instrumentation android:name='$restoreRunner' android:targetPackage='$base'/></manifest>"))
Test-Case authorized $interrupt -Writes 2
Test-Case absent $good -Mode absent -Writes 1
Test-Case valid-install $good -Writes 1
Test-Case valid-test $run -Writes 1
Test-Case valid-test-apk ($install+"$debug.test") -Fixture (New-Fixture "$debug.test" $debug) -Writes 1
Test-Case explicit-q4i ($install+@("$base.q4i",'-Profile','Q4i')) -Fixture (New-Fixture "$base.q4i") -Writes 1
Write-Host "$passed host-only cases passed"
