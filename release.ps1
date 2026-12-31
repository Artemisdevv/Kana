# Build and verify a Kana APK for the version declared in Gradle.
# Requires JDK 17, Android SDK Build Tools, and local permanent release signing.

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$gradleWrapper = Join-Path $root 'gradlew.bat'
$gradleText = Get-Content -LiteralPath (Join-Path $root 'app\build.gradle.kts') -Raw
$releaseOutput = Join-Path $root 'app\build\outputs\apk\release'
$expectedSigner = 'f1b2d42d83cc5f0246127bdaa03775c5419f85c7ccb4d0461f45dd6ebcfe41a7'

function Get-MetadataValue([string]$Text, [string]$Pattern, [string]$Name) {
    $match = [regex]::Match($Text, $Pattern)
    if (-not $match.Success) { throw "Cannot read $Name." }
    $match.Groups[1].Value
}

$versionName = Get-MetadataValue $gradleText '(?m)^\s*versionName\s*=\s*"(\d+\.\d+\.\d+)"' 'versionName'
$versionCode = Get-MetadataValue $gradleText '(?m)^\s*versionCode\s*=\s*(\d+)' 'versionCode'
$minSdk = Get-MetadataValue $gradleText '(?m)^\s*minSdk\s*=\s*(\d+)' 'minSdk'
$applicationId = Get-MetadataValue $gradleText '(?m)^\s*applicationId\s*=\s*"([^"]+)"' 'applicationId'
$apkName = "Kana-v$versionName-vc$versionCode-minsdk$minSdk-release.apk"
$releaseDirectory = Join-Path $root 'releases'
$finalApk = Join-Path $releaseDirectory $apkName
$checksumFile = "$finalApk.sha256"

if (Test-Path -LiteralPath $finalApk) {
    throw "A release APK already exists at $finalApk. Choose a new release version before packaging."
}
if (-not (Test-Path -LiteralPath (Join-Path $root 'keystore.properties') -PathType Leaf)) {
    throw 'Configure permanent release signing in local keystore.properties.'
}
if (-not $env:ANDROID_HOME) { throw 'Set ANDROID_HOME to the Android SDK location.' }

$buildTools = Get-ChildItem -Directory -LiteralPath (Join-Path $env:ANDROID_HOME 'build-tools') |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' -and
        (Test-Path -LiteralPath (Join-Path $_.FullName 'aapt.exe')) -and
        (Test-Path -LiteralPath (Join-Path $_.FullName 'apksigner.bat')) } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if (-not $buildTools) { throw 'Install Android Build Tools with aapt and apksigner.' }
$aapt = Join-Path $buildTools.FullName 'aapt.exe'
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'

Write-Host "Building $apkName"
& $gradleWrapper -p $root :app:testDebugUnitTest :app:assembleRelease -PreadiumSnapshot=true --no-daemon --max-workers=1
if ($LASTEXITCODE -ne 0) { throw 'Unit tests or release build failed.' }

$output = Get-Content -LiteralPath (Join-Path $releaseOutput 'output-metadata.json') -Raw | ConvertFrom-Json
$elements = @($output.elements)
if ($elements.Count -ne 1 -or $elements[0].type -ne 'SINGLE' -or $elements[0].filters.Count -ne 0) {
    throw 'Expected exactly one universal APK in the release output.'
}
$apk = Join-Path $releaseOutput $elements[0].outputFile
$signerOutput = & $apksigner verify --verbose --print-certs $apk
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$signerCount = Get-MetadataValue ($signerOutput -join [Environment]::NewLine) '(?m)^Number of signers:\s*(\d+)' 'signer count'
$certificates = @($signerOutput | ForEach-Object {
    if ($_ -match '^(?:Signer #\d+|V[\d.]+ Signer:?|V\d+ Signer:) certificate SHA-256 digest:\s*([0-9A-Fa-f]{64})\s*$') {
        $Matches[1].ToLowerInvariant()
    }
} | Select-Object -Unique)
if ($signerCount -ne '1' -or $certificates.Count -ne 1 -or $certificates[0] -ne $expectedSigner) {
    throw 'APK certificate does not match the permanent Kana release certificate.'
}

$badgingOutput = & $aapt dump badging $apk
if ($LASTEXITCODE -ne 0) { throw 'Cannot read APK metadata.' }
$badging = $badgingOutput -join [Environment]::NewLine
if ((Get-MetadataValue $badging "package: name='([^']+)'" 'APK application ID') -cne $applicationId -or
    (Get-MetadataValue $badging "versionCode='(\d+)'" 'APK version code') -ne $versionCode -or
    (Get-MetadataValue $badging "versionName='([^']+)'" 'APK version name') -cne $versionName -or
    (Get-MetadataValue $badging "sdkVersion:'(\d+)'" 'APK minimum SDK') -ne $minSdk -or
    $badging -match '(?m)^application-debuggable') {
    throw 'APK metadata does not match the production configuration.'
}

$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
New-Item -ItemType Directory -Path $releaseDirectory -Force | Out-Null
[IO.File]::Copy($apk, $finalApk)
Set-Content -LiteralPath $checksumFile -Value "$hash  $apkName" -Encoding Ascii
Write-Host "Verified APK: $finalApk"
Write-Host "SHA-256 checksum: $checksumFile"
