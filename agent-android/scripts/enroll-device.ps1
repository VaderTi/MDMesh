param(
    [string]$Adb = 'C:\MDM\platform-tools\adb.exe',
    [string]$Apk,
    [string]$ApkDirectory = 'C:\MDM\agent-releases',
    [string]$AndroidSdk = 'C:\MDM\android-sdk',
    [string]$Serial,
    [switch]$Resume,
    [switch]$AdbEnrollment
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Adb -PathType Leaf)) { throw "ADB not found: $Adb" }
if ($PSBoundParameters.ContainsKey('Apk') -and $PSBoundParameters.ContainsKey('ApkDirectory')) {
    throw 'Specify either -Apk or -ApkDirectory, not both.'
}
if (-not $PSBoundParameters.ContainsKey('Apk')) {
    if (-not (Test-Path -LiteralPath $ApkDirectory -PathType Container)) {
        throw "APK directory not found: $ApkDirectory"
    }
    $apks = @(Get-ChildItem -LiteralPath $ApkDirectory -File | Where-Object { $_.Extension -ieq '.apk' } |
        Sort-Object @{ Expression = 'LastWriteTimeUtc'; Descending = $true }, @{ Expression = 'Name'; Descending = $false })
    if ($apks.Count -eq 0) { throw "No APK files found in: $ApkDirectory" }
    Write-Host "APK files in $((Resolve-Path -LiteralPath $ApkDirectory).Path) (newest modification time first):"
    for ($i = 0; $i -lt $apks.Count; $i++) {
        Write-Host ('  [{0}] {1}  ({2:yyyy-MM-dd HH:mm:ss}){3}' -f ($i + 1), $apks[$i].Name,
            $apks[$i].LastWriteTime, $(if ($i -eq 0) { ' [default]' } else { '' }))
    }
    do {
        $choice = Read-Host 'APK number (Enter selects 1)'
        if ($null -eq $choice) { throw 'APK selection cancelled.' }
        if ([string]::IsNullOrWhiteSpace($choice)) { $selected = 1; break }
        $selected = 0
        $valid = [int]::TryParse($choice.Trim(), [ref]$selected) -and $selected -ge 1 -and $selected -le $apks.Count
        if (-not $valid) { Write-Host "Enter a number from 1 to $($apks.Count), or press Enter." }
    } while (-not $valid)
    $Apk = $apks[$selected - 1].FullName
}
if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { throw "APK not found: $Apk" }
$apkPath = (Resolve-Path -LiteralPath $Apk).Path
Write-Host "Selected APK: $apkPath"
$aapt = Join-Path $AndroidSdk 'build-tools\35.0.0\aapt.exe'
$signer = Join-Path $AndroidSdk 'build-tools\35.0.0\apksigner.bat'
if (-not (Test-Path -LiteralPath $aapt -PathType Leaf) -or -not (Test-Path -LiteralPath $signer -PathType Leaf)) {
    throw 'Android SDK Build Tools 35.0.0 (aapt and apksigner) are required.'
}
& $signer verify $apkPath
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$badging = & $aapt dump badging $apkPath
if ($LASTEXITCODE -ne 0 -or ($badging | Select-Object -First 1) -notmatch "^package: name='com\.mdmesh\.agent'") {
    throw 'Expected a release APK with package com.mdmesh.agent.'
}
$argsForDevice = @()
if ($Serial) { $argsForDevice = @('-s', $Serial) }

function Run-Adb([string[]]$Arguments) {
    & $Adb @argsForDevice @Arguments
    if ($LASTEXITCODE -ne 0) { throw "ADB command failed (exit $LASTEXITCODE)." }
}

Run-Adb -Arguments @('get-state')
# Do not replace an existing installation: its signing key and ownership may be different.
$existing = & $Adb @argsForDevice shell pm list packages com.mdmesh.agent
if ($LASTEXITCODE -ne 0) { throw 'Could not inspect packages.' }
if ($Resume) {
    if ($existing -notmatch '(?m)^package:com\.mdmesh\.agent\s*$') { throw 'Agent is not installed; omit -Resume.' }
    $policy = & $Adb @argsForDevice shell dumpsys device_policy
    if ($LASTEXITCODE -ne 0 -or ($policy -join "`n") -notmatch '(?s)Device Owner:\s*\r?\n\s*admin=ComponentInfo\{com\.mdmesh\.agent/(?:com\.mdmesh\.agent)?\.admin\.AdminReceiver\}') {
        throw 'MDMesh Device Owner could not be confirmed. Inspect adb shell dumpsys device_policy before continuing.'
    }
} else {
    if ($existing -match '(?m)^package:com\.mdmesh\.agent\s*$') {
        throw 'Agent already installed. If Device Owner was set by this workflow, use -Resume after checking its signature.'
    }
    Run-Adb -Arguments @('install', $apkPath)
    $ownerResult = & $Adb @argsForDevice shell dpm set-device-owner 'com.mdmesh.agent/com.mdmesh.agent.admin.AdminReceiver' 2>&1
    $ownerResult | ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0 -or ($ownerResult -join "`n") -notmatch 'Success: Device owner set') {
        throw 'Device Owner was not confirmed. The APK remains installed; inspect device policy before retrying.'
    }
}

if ($AdbEnrollment) {
    $server = Read-Host 'HTTPS server URL (origin only)'
    $url = $null
    if (-not [Uri]::TryCreate($server, [UriKind]::Absolute, [ref]$url) -or $url.Scheme -ne 'https' -or
        $url.AbsolutePath -ne '/' -or $url.Query -or $url.Fragment -or $url.UserInfo) {
        throw 'Enter an HTTPS origin without a path, credentials, query, or fragment.'
    }
    $secure = Read-Host 'Fresh enrollment token' -AsSecureString
    $ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try {
        $token = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)
        # Shell am arguments pass through the device shell. Restrict them to the issued UUID format.
        if ($token -notmatch '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$') {
            throw 'Expected a UUID enrollment token.'
        }
        if ($server -notmatch '^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?/?$') { throw 'Unsupported server address.' }
        Run-Adb -Arguments @('shell', 'am', 'start', '-n', 'com.mdmesh.agent/.BootstrapActivity',
            '--es', 'com.mdmesh.SERVER_URL', $server, '--es', 'com.mdmesh.ENROLL_TOKEN', $token)
    } finally {
        $token = $null
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
        $secure.Dispose()
    }
} else {
    Run-Adb -Arguments @('shell', 'am', 'start', '-n', 'com.mdmesh.agent/.BootstrapActivity')
}
Write-Host 'On the phone, scan the QR if needed, check the server address and press Save and enroll.'
