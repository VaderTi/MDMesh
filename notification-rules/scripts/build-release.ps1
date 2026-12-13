param(
    [ValidateRange(2, 2100000000)]
    [int]$BuildNumber,
    [string]$OutputDirectory = 'C:\MDM\notification-rules-releases',
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidSdk = 'C:\MDM\android-sdk',
    [string]$Keystore = 'C:\MDM\keys\mdmesh-release.jks',
    [string]$KeyAlias = 'mdmesh-agent'
)
$ErrorActionPreference = 'Stop'

function Read-Secret([string]$Prompt) {
    $secret = Read-Host $Prompt -AsSecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr); $secret.Dispose() }
}

$project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
if ([string]::IsNullOrWhiteSpace($JavaHome) -or -not (Test-Path -LiteralPath (Join-Path $JavaHome 'bin\java.exe') -PathType Leaf)) { throw "JDK not found: $JavaHome" }
if (-not (Test-Path -LiteralPath (Join-Path $AndroidSdk 'platforms\android-35\android.jar') -PathType Leaf)) { throw "Android SDK platform 35 not found: $AndroidSdk" }
if (-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) { throw "Signing keystore not found: $Keystore" }
$apkSigner = Join-Path $AndroidSdk 'build-tools\35.0.0\apksigner.bat'
$aapt = Join-Path $AndroidSdk 'build-tools\35.0.0\aapt.exe'
if (-not (Test-Path -LiteralPath $apkSigner -PathType Leaf) -or -not (Test-Path -LiteralPath $aapt -PathType Leaf)) { throw 'Android SDK Build Tools 35.0.0 are required.' }
if (-not (Test-Path -LiteralPath $OutputDirectory)) { New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null }
$outputPath = (Resolve-Path -LiteralPath $OutputDirectory).Path
$statePath = Join-Path $project '.gradle'
if (-not (Test-Path -LiteralPath $statePath)) { New-Item -ItemType Directory -Path $statePath -Force | Out-Null }
try {
    $projectLock = [IO.File]::Open((Join-Path $statePath 'notification-release.lock'), [IO.FileMode]::OpenOrCreate, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
} catch { throw "Another build may be using this project: $($_.Exception.Message)" }
try {
    try {
        $outputLock = [IO.File]::Open((Join-Path $outputPath '.notification-build.lock'), [IO.FileMode]::OpenOrCreate, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
    } catch { throw "Another build may be using this output directory: $($_.Exception.Message)" }
    try {
        $numbers = @(Get-ChildItem -LiteralPath $outputPath -File | ForEach-Object {
            if ($_.Name -match '^notification-rules-(?:(?:[0-9]{4}\.[0-9]{2})|(?:[0-9]{4}\.[0-9]{2}\.[0-9]{2})|1\.0)\.([1-9][0-9]*)\.apk$') {
                $parsed = 0
                if ([int]::TryParse($Matches[1], [ref]$parsed)) { $parsed }
            }
        })
        $max = if ($numbers.Count -eq 0) { 1 } else { ($numbers | Measure-Object -Maximum).Maximum }
        if (-not $PSBoundParameters.ContainsKey('BuildNumber')) {
            if ($max -ge 2100000000) { throw 'No Android versionCode values remain.' }
            $BuildNumber = $max + 1
        } elseif ($BuildNumber -le $max) { throw "BuildNumber must exceed $max, the greatest existing build number." }
        $versionMonth = Get-Date -Format 'yyyy.MM'
        $versionName = "$versionMonth.$BuildNumber"
        $target = Join-Path $outputPath "notification-rules-$versionName.apk"
        if (Test-Path -LiteralPath $target) { throw "Release APK already exists: $target" }
        Write-Host "Building $versionName (versionCode $BuildNumber) from $project"
        Write-Warning 'Confirm this versionCode exceeds every version already deployed. Keep the same signing key for updates.'
        $envNames = @('JAVA_HOME', 'ANDROID_HOME', 'ANDROID_SDK_ROOT', 'NOTIFICATION_RELEASE_STORE_FILE', 'NOTIFICATION_RELEASE_KEY_ALIAS', 'NOTIFICATION_RELEASE_STORE_PASSWORD', 'NOTIFICATION_RELEASE_KEY_PASSWORD')
        $previous = @{}
        foreach ($name in $envNames) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
        try {
            $env:JAVA_HOME = $JavaHome
            $env:ANDROID_HOME = $AndroidSdk
            $env:ANDROID_SDK_ROOT = $AndroidSdk
            $env:NOTIFICATION_RELEASE_STORE_FILE = (Resolve-Path -LiteralPath $Keystore).Path
            $env:NOTIFICATION_RELEASE_KEY_ALIAS = $KeyAlias
            $env:NOTIFICATION_RELEASE_STORE_PASSWORD = Read-Secret 'Keystore password'
            if ([string]::IsNullOrEmpty($env:NOTIFICATION_RELEASE_STORE_PASSWORD)) { throw 'Keystore password cannot be empty.' }
            $keyPassword = Read-Secret 'Key password (press Enter to use the keystore password)'
            $env:NOTIFICATION_RELEASE_KEY_PASSWORD = if ([string]::IsNullOrEmpty($keyPassword)) { $env:NOTIFICATION_RELEASE_STORE_PASSWORD } else { $keyPassword }
            $keyPassword = $null
            Push-Location $project
            try {
                & .\gradlew.bat :app:assembleRelease "-PversionName=$versionName" "-PversionCode=$BuildNumber"
                if ($LASTEXITCODE -ne 0) { throw "Release build failed (exit $LASTEXITCODE)." }
                $apk = Join-Path $project 'app\build\outputs\apk\release\app-release.apk'
                if (-not (Test-Path -LiteralPath $apk -PathType Leaf)) { throw 'Signed release APK was not produced.' }
                & $apkSigner verify --verbose --print-certs $apk
                if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
                $badging = & $aapt dump badging $apk
                if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect APK metadata.' }
                $package = $badging | Select-Object -First 1
                if ($package -notmatch "^package: name='com\.mdmesh\.notificationrules' versionCode='$BuildNumber' versionName='$([regex]::Escape($versionName))'") { throw "Unexpected APK package or version: $package" }
                $temporary = Join-Path $outputPath ('.notification-' + [guid]::NewGuid().ToString('N') + '.tmp')
                try { [IO.File]::Copy($apk, $temporary, $false); [IO.File]::Move($temporary, $target) }
                finally { if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force } }
                Write-Host "Release APK: $target"
            } finally { Pop-Location }
        } finally {
            $keyPassword = $null
            foreach ($name in $envNames) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
        }
    } finally { $outputLock.Dispose() }
} finally { $projectLock.Dispose() }
