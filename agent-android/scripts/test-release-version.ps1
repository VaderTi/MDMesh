$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'release-version.ps1')

function Assert-Equal($Expected, $Actual, [string]$Message) {
    if ($Expected -ne $Actual) { throw "$Message Expected '$Expected', got '$Actual'." }
}

function Assert-Throws([scriptblock]$Action, [string]$Pattern) {
    try { & $Action | Out-Null }
    catch {
        if ($_.Exception.Message -like $Pattern) { return }
        throw
    }
    throw "Expected an error matching '$Pattern'."
}

$apks = @('agent-0.6.3-custom.99.apk', 'agent-0.6.4-custom.9.apk', 'agent-0.6.4-custom.31.apk',
    'agent-0.6.4-custom.20.apk', 'agent-0.6.4-custom.32.apk.tmp', 'notification-rules-2026.12.50.apk')
$version = Get-NextAgentReleaseVersion -ApkNames $apks
Assert-Equal '0.6.4-custom.32' $version.VersionName 'Latest APK selection failed.'
Assert-Equal 60432 $version.VersionCode 'Version code calculation failed.'
Assert-Equal '0.6.4-custom.40' (Get-NextAgentReleaseVersion -ApkNames $apks -BuildNumber 40).VersionName 'Explicit number failed.'
Assert-Equal '0.6.10-custom.1' (Get-NextAgentReleaseVersion -ApkNames $apks -BaseVersion '0.6.10').VersionName 'New base failed.'
Assert-Equal '0.6.10-custom.4' (Get-NextAgentReleaseVersion -ApkNames ($apks + 'agent-0.6.10-custom.3.apk')).VersionName 'Version sorting must be numeric.'
Assert-Equal '0.6.4-custom.1' (Get-NextAgentReleaseVersion -BaseVersion '0.6.4').VersionName 'First build failed.'
Assert-Throws { Get-NextAgentReleaseVersion } '*No agent release APKs found*'
Assert-Throws { Get-NextAgentReleaseVersion -ApkNames $apks -BuildNumber 31 } '*must exceed 31*'
Assert-Throws { Get-NextAgentReleaseVersion -ApkNames $apks -BaseVersion '0.6.3' -BuildNumber 99 } '*at least 0.6.4*'
Assert-Throws { Get-NextAgentReleaseVersion -ApkNames 'agent-0.6.4-custom.99.apk' } '*exhausted*'
Assert-Throws { Get-NextAgentReleaseVersion -BaseVersion '0.6.100' } '*MAJOR.MINOR.PATCH*'
Assert-Throws { Get-NextAgentReleaseVersion -BaseVersion '2100.0.0' } '*Android limit*'
Write-Host 'Release version tests passed.'