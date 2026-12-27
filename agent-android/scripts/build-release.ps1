param(
    [ValidateRange(1, 99)]
    [int]$BuildNumber,
    [string]$OutputDirectory = 'C:\MDM\agent-releases',
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidSdk = 'C:\MDM\android-sdk',
    [string]$Keystore = 'C:\MDM\keys\mdmesh-release.jks',
    [string]$KeyAlias = 'mdmesh-agent',
    [string]$BaseVersion
)
$ErrorActionPreference = 'Stop'

function Read-Secret([string]$Prompt) {
    $secret = Read-Host $Prompt -AsSecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr); $secret.Dispose() }
}

if (-not (Test-Path -LiteralPath "$JavaHome\bin\java.exe" -PathType Leaf)) { throw "JDK not found: $JavaHome" }
if (-not (Test-Path -LiteralPath "$AndroidSdk\platforms\android-37.0\android.jar" -PathType Leaf)) {
    throw "Android SDK platform 37.0 not found: $AndroidSdk"
}
if (-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) { throw "Signing keystore not found: $Keystore" }

$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
. (Join-Path $PSScriptRoot 'release-version.ps1')
if (-not (Test-Path -LiteralPath $OutputDirectory)) { New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null }
$outputPath = (Resolve-Path -LiteralPath $OutputDirectory).Path
# Keep a persistent lock file; deleting it would allow a second process to lock a different file.
try {
    $buildLock = [System.IO.File]::Open((Join-Path $outputPath '.mdmesh-build.lock'),
        [System.IO.FileMode]::OpenOrCreate, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
} catch { throw "Another build may be using ${outputPath}: $($_.Exception.Message)" }
try {
    $gradleState = Join-Path $repo 'agent-android\.gradle'
    if (-not (Test-Path -LiteralPath $gradleState)) { New-Item -ItemType Directory -Path $gradleState -Force | Out-Null }
    try {
        $projectLock = [System.IO.File]::Open((Join-Path $gradleState 'mdmesh-release-build.lock'),
            [System.IO.FileMode]::OpenOrCreate, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    } catch { throw "Another release build may be using this checkout: $($_.Exception.Message)" }
    try {
$versionArguments = @{ ApkNames = @(Get-ChildItem -LiteralPath $outputPath -File -Name -Filter '*.apk') }
if ($PSBoundParameters.ContainsKey('BaseVersion')) {
    $versionArguments.BaseVersion = $BaseVersion
} else {
    $checkoutVersion = (Get-Content -LiteralPath (Join-Path $repo 'VERSION') -Raw).Trim()
    if ($checkoutVersion -notmatch '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$') {
        throw 'VERSION must contain MAJOR.MINOR.PATCH with MINOR and PATCH at most 99.'
    }
    $versionArguments.CheckoutBaseVersion = [version]$checkoutVersion
}
if ($PSBoundParameters.ContainsKey('BuildNumber')) { $versionArguments.BuildNumber = $BuildNumber }
$releaseVersion = Get-NextAgentReleaseVersion @versionArguments
$versionCode = $releaseVersion.VersionCode
$versionName = $releaseVersion.VersionName
$targetApk = Join-Path $outputPath "agent-$versionName.apk"
if (Test-Path -LiteralPath $targetApk) { throw "Release APK already exists: $targetApk" }
$commit = & git -C $repo rev-parse --short HEAD
if ($LASTEXITCODE -ne 0) { throw 'Cannot read the current Git commit.' }
$changes = & git -C $repo status --porcelain
if ($LASTEXITCODE -ne 0) { throw 'Cannot read the Git working tree status.' }
Write-Host "Checkout commit: $commit; version: $versionName; versionCode: $versionCode"
if ($changes) { Write-Warning 'Working tree has uncommitted changes. Record them before distributing this build.' }
Write-Warning 'Ensure versionCode is greater than every previously deployed build signed with this key.'

$buildTools = Join-Path $AndroidSdk 'build-tools\37.0.0'
$apkSigner = Join-Path $buildTools 'apksigner.bat'
$aapt = Join-Path $buildTools 'aapt.exe'
if (-not (Test-Path -LiteralPath $apkSigner -PathType Leaf) -or
    -not (Test-Path -LiteralPath $aapt -PathType Leaf)) {
    throw 'Android SDK Build Tools 37.0.0 (apksigner and aapt) are required.'
}

$envNames = @('JAVA_HOME', 'ANDROID_HOME', 'ANDROID_SDK_ROOT', 'MDM_RELEASE_STORE_FILE',
    'MDM_RELEASE_KEY_ALIAS', 'MDM_RELEASE_STORE_PASSWORD', 'MDM_RELEASE_KEY_PASSWORD')
$previousEnv = @{}
foreach ($name in $envNames) { $previousEnv[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    $env:JAVA_HOME = $JavaHome
    $env:ANDROID_HOME = $AndroidSdk
    $env:ANDROID_SDK_ROOT = $AndroidSdk
    $env:MDM_RELEASE_STORE_FILE = (Resolve-Path -LiteralPath $Keystore).Path
    $env:MDM_RELEASE_KEY_ALIAS = $KeyAlias
    $env:MDM_RELEASE_STORE_PASSWORD = Read-Secret 'Keystore password'
    if ([string]::IsNullOrEmpty($env:MDM_RELEASE_STORE_PASSWORD)) { throw 'Keystore password cannot be empty.' }
    $keyPassword = Read-Secret 'Key password (press Enter to use the keystore password)'
    $env:MDM_RELEASE_KEY_PASSWORD = if ([string]::IsNullOrEmpty($keyPassword)) {
        $env:MDM_RELEASE_STORE_PASSWORD
    } else { $keyPassword }
    $keyPassword = $null
    Push-Location (Join-Path $PSScriptRoot '..')
    try {
        & .\gradlew.bat :app:assembleRelease "-PversionName=$versionName" "-PversionCode=$versionCode"
        if ($LASTEXITCODE -ne 0) { throw "Release build failed (exit $LASTEXITCODE)" }
        $apk = Join-Path (Get-Location).Path 'app\build\outputs\apk\release\app-release.apk'
        if (-not (Test-Path -LiteralPath $apk -PathType Leaf)) { throw 'Signed release APK was not produced.' }
        & $apkSigner verify --verbose --print-certs $apk
        if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
        $badging = & $aapt dump badging $apk
        if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect APK metadata.' }
        $package = $badging | Select-Object -First 1
        if ($package -notmatch "^package: name='com\.mdmesh\.agent' versionCode='$versionCode' versionName='$([regex]::Escape($versionName))'") {
            throw "Unexpected APK package or version: $package"
        }
        Write-Host $package
        # Publish only after the copy has completed; a cut-off copy must not reserve a build number.
        $tempApk = Join-Path $outputPath ('.mdmesh-' + [guid]::NewGuid().ToString('N') + '.tmp')
        try {
            [System.IO.File]::Copy($apk, $tempApk, $false)
            [System.IO.File]::Move($tempApk, $targetApk)
        } finally {
            if (Test-Path -LiteralPath $tempApk) { Remove-Item -LiteralPath $tempApk -Force }
        }
        Write-Host "Release APK: $targetApk"
    } finally { Pop-Location }
} finally {
    $keyPassword = $null
    foreach ($name in $envNames) { [Environment]::SetEnvironmentVariable($name, $previousEnv[$name], 'Process') }
}
    } finally { $projectLock.Dispose() }
} finally { $buildLock.Dispose() }
