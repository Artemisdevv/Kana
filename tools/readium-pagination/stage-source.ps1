param([Parameter(Mandatory = $true)][string] $ReadiumSource)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$source = (Resolve-Path $ReadiumSource).Path
if (!(Select-String -Quiet -LiteralPath (Join-Path $source 'gradle.properties') -Pattern '^pom\.version=3\.4\.0$')) {
    throw 'Use pristine Readium Kotlin Toolkit 3.4.0 sources.'
}
$navigator = Join-Path $source 'readium/navigator'
$stage = Join-Path $root '.gradle/readium-pagination-source'
if (Test-Path -LiteralPath $stage) {
    throw "Move the existing staging directory before restaging: $stage"
}
Push-Location $root
try {
    New-Item -ItemType Directory -Path (Join-Path $stage 'readium') | Out-Null
    Copy-Item -LiteralPath $navigator -Destination (Join-Path $stage 'readium/navigator') -Recurse
    foreach ($line in (Get-Content -LiteralPath tools/readium-pagination/native-snapshot.patch)) {
        if (!$line.StartsWith('+++ b/')) { continue }
        $target = Join-Path $stage $line.Substring(6)
        [IO.File]::WriteAllText($target, [IO.File]::ReadAllText($target).Replace("`r`n", "`n"))
    }
    $patch = Join-Path $stage 'native-snapshot.patch'
    $patchText = Get-Content -Raw -LiteralPath tools/readium-pagination/native-snapshot.patch
    [IO.File]::WriteAllText($patch, $patchText.Replace("`r`n", "`n"))
    git -c core.autocrlf=false apply --directory=.gradle/readium-pagination-source $patch
    if ($LASTEXITCODE) { throw 'The native snapshot patch did not apply. Use pristine Readium 3.4.0 navigator sources.' }
} finally {
    Pop-Location
}
